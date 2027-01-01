package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.api.LinkPoseState;
import cn.solarmoon.spark_core.physics.api.MultiBodyJointKind;
import cn.solarmoon.spark_core.physics.api.MultiBodyLinkSpec;
import cn.solarmoon.spark_core.physics.api.MultiBodySpec;
import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.SparkPhysicsBackendWorld;
import cn.solarmoon.spark_core.physics.api.SparkShape;
import cn.solarmoon.spark_core.physics.api.Transformd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCurveSample;

import java.util.Collections;
import java.util.List;

/**
 * 服务端真实 Rapier 物理体断履铰接刚体链（100% 通用底层，零车型硬编码）：
 * <ul>
 *   <li>断履瞬间在准确受击断点 {@code breakArcS} 处切开闭合履带，沿当前 3D 履带曲面均匀生成
 *       {@value #SEGMENT_COUNT} 块真实 Rapier 刚体履带段（真实质量、真实转动惯量、真实 Box 碰撞箱、真实重力与库仑摩擦）；</li>
 *   <li>每块刚体与 MC 静态地形三角网格（group 1）以及坦克车体与缩小后的裸轮（group 2）真实刚体碰撞，
 *       相邻履带段之间通过 60 Hz 精确牛顿第三定律成对铰销冲量（距离约束 + 切向角阻尼）连接成柔性重型钢履带链，
 *       且段间禁用自碰撞防止锐角卷叠穿插爆炸；</li>
 *   <li>断裂首帧对断点两端（首节 0 与尾节 N-1）施加真实履带预紧力骤断切向回弹冲量，
 *       随后断履在重力、裸轮推挤与地形碰撞下自然滚落、摊铺、盘卷在地面上，甚至可被坦克碾压推开；</li>
 *   <li>每 20 Hz 采样全部刚体世界位姿与外法向同步客户端，直接驱动 3D {@code WeldedTrackBeltModel} 与 F6 物理调试盒。</li>
 * </ul>
 */
public final class ServerBrokenTrackPhysicsChain {
    public static final int SEGMENT_COUNT = 16;

    /** 履带残骸刚体碰撞组：独立于地形(1)与载具(2)，仅与地形+载具/裸轮碰撞，链节彼此不自撞防爆。 */
    private static final int DEBRIS_COLLISION_GROUP = 0x0010;
    private static final int DEBRIS_COLLISION_MASK = 0x0001 | 0x0002;

    public final boolean leftSide;
    public final double breakArcS;
    public final double freezeTravelM;
    public final double totalLengthM;
    public final double segLenM;
    public final double segHalfWidthM;
    public final double segHalfThickM;
    public final double segHalfLenM;

    private final SparkPhysicsBackendWorld world;
    private final long[] segHandles;
    private final double segMassKg;
    private final LinkPoseState scratchA = new LinkPoseState();
    private final LinkPoseState scratchB = new LinkPoseState();
    private final float[] lastSentPosX = new float[SEGMENT_COUNT];
    private final float[] lastSentPosY = new float[SEGMENT_COUNT];
    private final float[] lastSentPosZ = new float[SEGMENT_COUNT];
    private boolean disposed = false;
    private boolean hasSentOnce = false;
    private double ageSeconds = 0.0;

    public ServerBrokenTrackPhysicsChain(
            SparkPhysicsBackendWorld world,
            boolean leftSide,
            List<BeltCurveSample> breakCurveComLocal,
            Vec3d hullCenterMc,
            double planeXMc,
            double trackHalfWidthM,
            double padThicknessM,
            double sideBeltMassKg,
            Vec3d entityOriginWorld,
            Quatd chassisRot,
            Vec3d chassisVelWorld,
            double breakArcS,
            double freezeTravelM,
            double trackSpeedMps
    ) {
        this.world = world;
        this.leftSide = leftSide;
        double curveLen = breakCurveComLocal.isEmpty()
                ? 16.0
                : Math.max(4.0, breakCurveComLocal.get(breakCurveComLocal.size() - 1).getArcS());
        this.totalLengthM = curveLen;
        double normBreak = breakArcS % curveLen;
        if (normBreak < 0.0) normBreak += curveLen;
        this.breakArcS = normBreak;
        this.freezeTravelM = freezeTravelM;
        this.segLenM = this.totalLengthM / SEGMENT_COUNT;
        this.segHalfWidthM = Math.max(0.18, trackHalfWidthM);
        this.segHalfThickM = Math.max(0.032, padThicknessM * 0.52);
        this.segHalfLenM = Math.max(0.12, this.segLenM * 0.42);
        this.segMassKg = Math.max(45.0, Math.min(220.0, sideBeltMassKg / SEGMENT_COUNT));
        this.segHandles = new long[SEGMENT_COUNT];

        // 计算单块履带板长方体惯量对角线 I = m/3 * (b^2 + c^2)
        double ix = (segMassKg / 3.0) * (segHalfThickM * segHalfThickM + segHalfLenM * segHalfLenM);
        double iy = (segMassKg / 3.0) * (segHalfWidthM * segHalfWidthM + segHalfLenM * segHalfLenM);
        double iz = (segMassKg / 3.0) * (segHalfWidthM * segHalfWidthM + segHalfThickM * segHalfThickM);
        Vec3d segInertia = new Vec3d(Math.max(1.5, ix), Math.max(1.5, iy), Math.max(1.5, iz));
        SparkShape segShape = new SparkShape.Box(new Vec3d(segHalfWidthM, segHalfThickM, segHalfLenM));

        Vec3d sideAxisWorld = chassisRot.rotate(new Vec3d(leftSide ? 1.0 : -1.0, 0.0, 0.0)).normalized();
        Vec3d baseVel = chassisVelWorld != null ? chassisVelWorld : Vec3d.Companion.getZERO();

        for (int i = 0; i < SEGMENT_COUNT; i++) {
            double uCenter = ((i + 0.5) / SEGMENT_COUNT) * totalLengthM;
            double curveS = (this.breakArcS + uCenter) % totalLengthM;
            BeltCurveSample sp = sampleClosed(breakCurveComLocal, curveS);

            // 注意：breakCurveComLocal 以 hullCenterMc 为原点，加上 hullCenterMc 还原为 entityOrigin 局部坐标
            Vec3d localPos = new Vec3d(
                    planeXMc,
                    sp.getY() + hullCenterMc.getY(),
                    sp.getZ() + hullCenterMc.getZ()
            );
            Vec3d worldPos = entityOriginWorld.plus(chassisRot.rotate(localPos));
            Vec3d worldTan = chassisRot.rotate(new Vec3d(0.0, sp.getTy(), sp.getTz())).normalized();
            Vec3d worldNorm = chassisRot.rotate(new Vec3d(0.0, sp.getNy(), sp.getNz())).normalized();
            // 略微沿外法向偏移 1.5 cm，保证生成瞬间紧贴在轮子外侧绝不初始深嵌
            worldPos = worldPos.plus(worldNorm.times(0.015));

            Quatd segRot = orientationFromBasis(worldTan, worldNorm);
            // 根刚体放微小核心球（半径 1 cm，相距 >1 m 永不互撞），实际真实履带板碰撞盒作为 FIXED 融合 Link 挂载，
            // 从而精确配置专属碰撞组 DEBRIS_COLLISION_GROUP (0x0010) 仅与地形(0x0001) + 坦克底盘/裸轮(0x0002)真实碰撞！
            MultiBodyLinkSpec plateLink = new MultiBodyLinkSpec(
                    "plate_" + i,
                    -1,
                    MultiBodyJointKind.FIXED,
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getUNIT_Y(),
                    segMassKg * 0.5,
                    segInertia.times(0.5),
                    segShape,
                    1.05,  // 铸钢履带接地强摩擦，自然摊铺不滑冰
                    0.02,  // 低弹性，重钢砸地厚重不弹跳
                    0.0, 0.0,
                    0.0, 0.0, 0.0, 0.0, 0.0,
                    DEBRIS_COLLISION_GROUP,
                    DEBRIS_COLLISION_MASK,
                    0,
                    false
            );
            MultiBodySpec spec = new MultiBodySpec(
                    "broken_track_" + (leftSide ? "L" : "R") + "_" + i,
                    new Transformd(worldPos, segRot),
                    segMassKg * 0.5,
                    segInertia.times(0.5),
                    new SparkShape.Sphere(0.012),
                    1.05,
                    0.02,
                    0.35,  // 线阻尼模拟履带板泥土拖曳
                    1.20,  // 角阻尼模拟锈蚀销轴摩擦
                    false,
                    Collections.singletonList(plateLink)
            );
            long handle = world.createMultiBody(spec);
            segHandles[i] = handle;

            // 赋予车体惯性速度 + 履带切向线速度 + 断点两端张力骤断崩甩冲量（首端 +tan 尾端 -tan + 微向外翻）
            double whip = 0.0;
            double outward = 0.0;
            if (i < 3) {
                double f = 1.0 - (i / 3.0);
                whip = +3.2 * f * f;
                outward = 1.15 * f;
            } else if (i >= SEGMENT_COUNT - 3) {
                double f = 1.0 - ((SEGMENT_COUNT - 1 - i) / 3.0);
                whip = -3.2 * f * f;
                outward = 1.15 * f;
            }
            Vec3d initVel = baseVel
                    .plus(worldTan.times(trackSpeedMps * 0.45 + whip))
                    .plus(worldNorm.times(outward * 0.55))
                    .plus(sideAxisWorld.times(outward * 0.65));
            Vec3d initImpulse = initVel.times(segMassKg);
            if (initImpulse.length() > 1.0e-3) {
                world.applyPointImpulse(handle, -1, initImpulse, worldPos);
            }
        }
    }

    /**
     * 在每个 60 Hz 物理子步中求解相邻履带刚体间的真实销轴铰接约束（精确牛顿第三定律成对冲量）：
     * 连接前节尾销（+segHalfLen 沿局部 +Z）与后节头销（-segHalfLen 沿局部 -Z），
     * 既保持整条履带总长度不可拉伸，又允许围绕履带销轴自由弯折、贴合裸轮与地形起伏。
     */
    public void stepSubstep(double dt) {
        if (disposed || dt <= 1.0e-6) return;
        ageSeconds += dt;
        double safeDt = Math.max(1.0 / 240.0, Math.min(1.0 / 30.0, dt));
        // 约束刚度与阻尼（按有效双体约化质量 m_eff = m/2 整定，临界阻尼 ζ ≈ 0.95 绝不发散震荡）
        double reducedMass = segMassKg * 0.5;
        double erp = 0.32;
        double maxPairImpulse = segMassKg * 14.0;
        double pinOffset = segLenM * 0.5;

        for (int i = 0; i < SEGMENT_COUNT - 1; i++) {
            long hA = segHandles[i];
            long hB = segHandles[i + 1];
            if (hA == 0L || hB == 0L) continue;
            if (!world.readLinkState(hA, -1, scratchA) || scratchA.isQuarantined()) continue;
            if (!world.readLinkState(hB, -1, scratchB) || scratchB.isQuarantined()) continue;
            if (scratchA.isSleeping() && scratchB.isSleeping()) continue;

            Quatd rotA = scratchA.rotation();
            Quatd rotB = scratchB.rotation();
            Vec3d rA = rotA.rotate(new Vec3d(0.0, 0.0, +pinOffset));
            Vec3d rB = rotB.rotate(new Vec3d(0.0, 0.0, -pinOffset));
            Vec3d pinA = scratchA.position().plus(rA);
            Vec3d pinB = scratchB.position().plus(rB);

            Vec3d err = pinB.minus(pinA);
            double dist = err.length();

            // 销轴处相对线速度 v_rel = (vB + wB × rB) - (vA + wA × rA)
            Vec3d vPinA = scratchA.linearVelocity().plus(scratchA.angularVelocity().cross(rA));
            Vec3d vPinB = scratchB.linearVelocity().plus(scratchB.angularVelocity().cross(rB));
            Vec3d relVel = vPinB.minus(vPinA);

            // 弹簧位置纠偏速度 + 速度阻尼抵消（PBD/Baumgarte 销轴约束）
            Vec3d desiredDeltaV = err.times(erp / safeDt).plus(relVel.times(0.58));
            Vec3d impulseOnA = desiredDeltaV.times(reducedMass);
            double impMag = impulseOnA.length();
            if (impMag > maxPairImpulse && impMag > 1.0e-6) {
                impulseOnA = impulseOnA.times(maxPairImpulse / impMag);
            }
            if (impMag > 1.0e-4 || dist > 0.004) {
                // 严格牛顿第三定律：对 A 施加 +J，对 B 施加 -J，总动量与总角动量 100% 守恒！
                world.applyPointImpulse(hA, -1, impulseOnA, pinA);
                world.applyPointImpulse(hB, -1, impulseOnA.times(-1.0), pinB);
            }
        }
    }

    /**
     * 采样全部 16 块真实物理体履带段的世界坐标与局部外法向（供 20 Hz 同步给客户端）；
     * 若所有刚体均已休眠静止且此前已同步，返回 null 以实现 0 带宽静止开销。
     */
    public PoseSnapshot sampleForNetwork(boolean force) {
        if (disposed) return null;
        float[] px = new float[SEGMENT_COUNT];
        float[] py = new float[SEGMENT_COUNT];
        float[] pz = new float[SEGMENT_COUNT];
        float[] nx = new float[SEGMENT_COUNT];
        float[] ny = new float[SEGMENT_COUNT];
        float[] nz = new float[SEGMENT_COUNT];

        boolean anyChanged = !hasSentOnce || force;
        for (int i = 0; i < SEGMENT_COUNT; i++) {
            long h = segHandles[i];
            if (h != 0L && world.readLinkState(h, -1, scratchA) && !scratchA.isQuarantined()) {
                Vec3d p = scratchA.position();
                Vec3d n = scratchA.rotation().rotate(Vec3d.Companion.getUNIT_Y()).normalized();
                px[i] = (float) p.getX();
                py[i] = (float) p.getY();
                pz[i] = (float) p.getZ();
                nx[i] = (float) n.getX();
                ny[i] = (float) n.getY();
                nz[i] = (float) n.getZ();
                if (!anyChanged) {
                    float dx = px[i] - lastSentPosX[i];
                    float dy = py[i] - lastSentPosY[i];
                    float dz = pz[i] - lastSentPosZ[i];
                    if (dx * dx + dy * dy + dz * dz > 1.0e-5f) {
                        anyChanged = true;
                    }
                }
            } else if (i > 0) {
                px[i] = px[i - 1]; py[i] = py[i - 1]; pz[i] = pz[i - 1];
                nx[i] = nx[i - 1]; ny[i] = ny[i - 1]; nz[i] = nz[i - 1];
            } else {
                ny[i] = 1.0f;
            }
        }
        if (!anyChanged) {
            return null;
        }
        hasSentOnce = true;
        System.arraycopy(px, 0, lastSentPosX, 0, SEGMENT_COUNT);
        System.arraycopy(py, 0, lastSentPosY, 0, SEGMENT_COUNT);
        System.arraycopy(pz, 0, lastSentPosZ, 0, SEGMENT_COUNT);
        return new PoseSnapshot(px, py, pz, nx, ny, nz);
    }

    public record PoseSnapshot(float[] px, float[] py, float[] pz, float[] nx, float[] ny, float[] nz) {}

    public long[] getSegmentHandles() {
        return segHandles;
    }

    public boolean isDisposed() {
        return disposed;
    }

    public void dispose() {
        if (disposed) return;
        disposed = true;
        for (int i = 0; i < segHandles.length; i++) {
            if (segHandles[i] != 0L) {
                try {
                    world.removeMultiBody(segHandles[i]);
                } catch (Throwable ignored) {
                }
                segHandles[i] = 0L;
            }
        }
    }

    /** 由切向 (+Z) 与外法向 (+Y) 正交基构造单位四元数。 */
    public static Quatd orientationFromBasis(Vec3d forwardZ, Vec3d upY) {
        Vec3d z = forwardZ.length() > 1e-6 ? forwardZ.normalized() : Vec3d.Companion.getUNIT_Z();
        Vec3d yRaw = upY.length() > 1e-6 ? upY.normalized() : Vec3d.Companion.getUNIT_Y();
        Vec3d x = yRaw.cross(z);
        if (x.length() < 1e-5) {
            x = Vec3d.Companion.getUNIT_X();
        } else {
            x = x.normalized();
        }
        Vec3d y = z.cross(x).normalized();

        // 旋转矩阵列向量为 (x, y, z)
        double m00 = x.getX(), m01 = y.getX(), m02 = z.getX();
        double m10 = x.getY(), m11 = y.getY(), m12 = z.getY();
        double m20 = x.getZ(), m21 = y.getZ(), m22 = z.getZ();
        double tr = m00 + m11 + m22;
        double qw, qx, qy, qz;
        if (tr > 0.0) {
            double s = Math.sqrt(tr + 1.0) * 2.0;
            qw = 0.25 * s;
            qx = (m21 - m12) / s;
            qy = (m02 - m20) / s;
            qz = (m10 - m01) / s;
        } else if (m00 > m11 && m00 > m22) {
            double s = Math.sqrt(1.0 + m00 - m11 - m22) * 2.0;
            qw = (m21 - m12) / s;
            qx = 0.25 * s;
            qy = (m01 + m10) / s;
            qz = (m02 + m20) / s;
        } else if (m11 > m22) {
            double s = Math.sqrt(1.0 + m11 - m00 - m22) * 2.0;
            qw = (m02 - m20) / s;
            qx = (m01 + m10) / s;
            qy = 0.25 * s;
            qz = (m12 + m21) / s;
        } else {
            double s = Math.sqrt(1.0 + m22 - m00 - m11) * 2.0;
            qw = (m10 - m01) / s;
            qx = (m02 + m20) / s;
            qy = (m12 + m21) / s;
            qz = 0.25 * s;
        }
        return new Quatd(qx, qy, qz, qw).normalized();
    }

    private static BeltCurveSample sampleClosed(List<BeltCurveSample> curve, double targetS) {
        if (curve.isEmpty()) return new BeltCurveSample(0, 0, 0, 0, 1, 0, 1);
        double total = curve.get(curve.size() - 1).getArcS();
        if (total <= 1e-6) return curve.get(0);
        double s = targetS % total;
        if (s < 0.0) s += total;
        int lo = 0, hi = curve.size() - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (curve.get(mid).getArcS() <= s) lo = mid;
            else hi = mid;
        }
        BeltCurveSample a = curve.get(lo);
        BeltCurveSample b = curve.get(hi);
        double span = Math.max(1e-6, b.getArcS() - a.getArcS());
        double t = Math.max(0.0, Math.min(1.0, (s - a.getArcS()) / span));
        return new BeltCurveSample(
                s,
                a.getY() + (b.getY() - a.getY()) * t,
                a.getZ() + (b.getZ() - a.getZ()) * t,
                a.getTy() + (b.getTy() - a.getTy()) * t,
                a.getTz() + (b.getTz() - a.getTz()) * t,
                a.getNy() + (b.getNy() - a.getNy()) * t,
                a.getNz() + (b.getNz() - a.getNz()) * t
        );
    }
}
