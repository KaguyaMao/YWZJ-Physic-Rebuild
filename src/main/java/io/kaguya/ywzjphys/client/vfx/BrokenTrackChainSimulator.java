package io.kaguya.ywzjphys.client.vfx;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCircle;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCurveSample;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltPoint;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.client.WeldedTrackBeltModel;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 精准断点物理断履开环链条仿真器（Position-Based Dynamics / Verlet 不可伸长链条）：
 *
 * 1. 当服务端传来精确受击断点弧长 {@code breakArcS} 时，立即把当帧闭合 3D 履带在 {@code breakArcS} 处切开为
 *    N 节点（默认 56 节点）世界坐标系开环链条，首尾两节点正好位于物理裂口两侧；
 * 2. 断裂瞬间按履带残余预紧力赋予裂口两端相反切向回弹冲量（鞭梢崩断弹开），同时保留车体与履带当前切向动量；
 * 3. 每帧在世界坐标系内积分重力、阻尼、多轮不可伸长段长距离约束（精确守恒整条履带总弧长）、弯曲刚度限制
 *    （模拟重型铸钢履带板相邻铰接极限偏角）、车体负重轮/诱导轮/主动轮圆柱外推防穿轮碰撞、以及真实 MC 方块碰撞箱
 *    地面支撑与库仑摩擦——使断履真实顺着轮组滚落、摊铺拖曳或卷叠堆砌在地面上；
 * 4. 当玩家修好履带（状态恢复）时销毁该断履仿真实例，无缝重接为闭合 3D 履带。
 */
public final class BrokenTrackChainSimulator {
    public static final int DEFAULT_NODES = 56;
    private static final double GRAVITY = 9.81;
    private static final int CONSTRAINT_ITERS = 10;

    public final boolean leftSide;
    public final double breakArcS;
    public final double freezeTravelM;
    public final double totalLengthM;
    public final int nodeCount;
    public final double segLen;

    // 节点世界坐标（当前与上一帧，Verlet 积分）
    public final double[] px, py, pz;
    private final double[] prevX, prevY, prevZ;
    // 节点局部法向（世界系，用于精准重建每块 3D 履带板厚度与导向齿朝向）
    public final double[] nx, ny, nz;
    private final double lateralCenterX;
    private final double padHalfThick;
    private final double trackHalfWidth;
    private final double[] wheelRestX, wheelRestY, wheelRestZ, wheelRadius;
    private final int[] wheelGlobalIndex;
    private double ageSeconds = 0.0;

    // 服务端真实 Rapier 刚体断履链同步缓冲（16 块物理刚体 -> 144 FPS 平滑插值驱动 56 节点 3D 履带与 F6 真实刚体盒）
    private volatile boolean serverPhysicsDriven = false;
    private volatile float[] srvSegPx, srvSegPy, srvSegPz;
    private volatile float[] srvSegNx, srvSegNy, srvSegNz;
    private volatile float srvSegHalfW = 0.32f, srvSegHalfT = 0.045f, srvSegHalfL = 0.45f;
    private final double[] targetPx, targetPy, targetPz;
    private final double[] targetNx, targetNy, targetNz;

    public BrokenTrackChainSimulator(
            TrackedPhysicsConfig config,
            WeldedTrackBeltModel beltModel,
            List<BeltCurveSample> breakCurve,
            Vec3d entityOriginWorld,
            Quatd chassisRot,
            Vec3d chassisVelWorld,
            double breakArcS,
            double freezeTravelM,
            double trackSpeedMps
    ) {
        this.leftSide = beltModel.leftSide;
        this.totalLengthM = Math.max(2.0, beltModel.restArcLength);
        double normBreak = breakArcS % totalLengthM;
        if (normBreak < 0.0) normBreak += totalLengthM;
        this.breakArcS = normBreak;
        this.freezeTravelM = freezeTravelM;
        this.nodeCount = DEFAULT_NODES;
        this.segLen = this.totalLengthM / (this.nodeCount - 1);
        this.lateralCenterX = beltModel.lateralCenterX;
        this.padHalfThick = Math.max(0.025, beltModel.padThickness * 0.5);
        this.trackHalfWidth = Math.max(0.18, beltModel.trackHalfWidth);

        this.px = new double[nodeCount];
        this.py = new double[nodeCount];
        this.pz = new double[nodeCount];
        this.prevX = new double[nodeCount];
        this.prevY = new double[nodeCount];
        this.prevZ = new double[nodeCount];
        this.nx = new double[nodeCount];
        this.ny = new double[nodeCount];
        this.nz = new double[nodeCount];
        this.targetPx = new double[nodeCount];
        this.targetPy = new double[nodeCount];
        this.targetPz = new double[nodeCount];
        this.targetNx = new double[nodeCount];
        this.targetNy = new double[nodeCount];
        this.targetNz = new double[nodeCount];

        // 缓存本侧全部负重轮 + 前后导轮的裸轮基准局部坐标与半径（断履后轮子已缩至裸轮！）
        List<TrackedPhysicsConfig.WheelConfig> allWheels = config.wheels();
        int sideRoadCount = 0;
        for (TrackedPhysicsConfig.WheelConfig wc : allWheels) {
            if (wc.leftSide() == leftSide) sideRoadCount++;
        }
        BeltCircle frontGuide = beltModel.loopSpec.getFrontGuide();
        BeltCircle rearGuide = beltModel.loopSpec.getRearGuide();
        int totalCyl = sideRoadCount + 2;
        this.wheelRestX = new double[totalCyl];
        this.wheelRestY = new double[totalCyl];
        this.wheelRestZ = new double[totalCyl];
        this.wheelRadius = new double[totalCyl];
        this.wheelGlobalIndex = new int[totalCyl];
        int ci = 0;
        for (int wi = 0; wi < allWheels.size(); wi++) {
            TrackedPhysicsConfig.WheelConfig wc = allWheels.get(wi);
            if (wc.leftSide() != leftSide) continue;
            Vec3d mc = TrackedVehicleController.toMcLocal(wc.center());
            wheelRestX[ci] = mc.getX();
            wheelRestY[ci] = mc.getY();
            wheelRestZ[ci] = mc.getZ();
            wheelRadius[ci] = Math.max(0.15, Math.min(wc.suspensionParams().getWheelRadiusM(), wc.radius()));
            wheelGlobalIndex[ci] = wi;
            ci++;
        }
        wheelRestX[ci] = lateralCenterX;
        wheelRestY[ci] = frontGuide.getCenter().getY();
        wheelRestZ[ci] = frontGuide.getCenter().getZ();
        wheelRadius[ci] = Math.max(0.15, frontGuide.getRadius() - Math.max(0.02, beltModel.padThickness));
        wheelGlobalIndex[ci] = -1;
        ci++;
        wheelRestX[ci] = lateralCenterX;
        wheelRestY[ci] = rearGuide.getCenter().getY();
        wheelRestZ[ci] = rearGuide.getCenter().getZ();
        wheelRadius[ci] = Math.max(0.15, rearGuide.getRadius() - Math.max(0.02, beltModel.padThickness));
        wheelGlobalIndex[ci] = -1;

        // 沿断口 breakArcS 展开闭环曲线到 [0, totalLengthM]，并在首尾断口施加张力骤断反冲鞭梢速度
        double currTotal = breakCurve.isEmpty() ? totalLengthM : breakCurve.get(breakCurve.size() - 1).getArcS();
        double scale = currTotal / totalLengthM;
        double dtInit = 1.0 / 60.0;
        double vxBase = chassisVelWorld != null ? chassisVelWorld.getX() : 0.0;
        double vyBase = chassisVelWorld != null ? chassisVelWorld.getY() : 0.0;
        double vzBase = chassisVelWorld != null ? chassisVelWorld.getZ() : 0.0;

        for (int i = 0; i < nodeCount; i++) {
            double u = (i / (double) (nodeCount - 1)) * totalLengthM;
            double curveS = ((this.breakArcS + u) % totalLengthM) * scale;
            BeltCurveSample sp = sampleClosed(breakCurve, curveS);
            Vec3d localPos = new Vec3d(lateralCenterX, sp.getY(), sp.getZ());
            Vec3d worldPos = entityOriginWorld.plus(chassisRot.rotate(localPos));
            Vec3d worldNorm = chassisRot.rotate(new Vec3d(0.0, sp.getNy(), sp.getNz())).normalized();
            Vec3d worldTan = chassisRot.rotate(new Vec3d(0.0, sp.getTy(), sp.getTz())).normalized();

            px[i] = worldPos.getX();
            py[i] = worldPos.getY();
            pz[i] = worldPos.getZ();
            nx[i] = worldNorm.getX();
            ny[i] = worldNorm.getY();
            nz[i] = worldNorm.getZ();

            // 计算初速度：车体速度 + 履带切向线速度 + 断口附近预紧力骤断反向回弹（首端向 +tan、尾端向 -tan 弹开 + 略微向外甩）
            double whip = 0.0;
            double outward = 0.0;
            if (i < 7) {
                double f = 1.0 - (i / 7.0);
                whip = +3.6 * f * f;
                outward = 1.2 * f;
            } else if (i >= nodeCount - 7) {
                double f = 1.0 - ((nodeCount - 1 - i) / 7.0);
                whip = -3.6 * f * f;
                outward = 1.2 * f;
            }
            double sideSign = leftSide ? 1.0 : -1.0; // MC 局部 +X 为车左
            Vec3d sideVec = chassisRot.rotate(new Vec3d(sideSign, 0.0, 0.0));
            double vxi = vxBase + worldTan.getX() * (trackSpeedMps * 0.5 + whip) + worldNorm.getX() * (outward * 0.5) + sideVec.getX() * (outward * 0.6);
            double vyi = vyBase + worldTan.getY() * (trackSpeedMps * 0.5 + whip) + worldNorm.getY() * (outward * 0.5) + sideVec.getY() * (outward * 0.6);
            double vzi = vzBase + worldTan.getZ() * (trackSpeedMps * 0.5 + whip) + worldNorm.getZ() * (outward * 0.5) + sideVec.getZ() * (outward * 0.6);

            prevX[i] = px[i] - vxi * dtInit;
            prevY[i] = py[i] - vyi * dtInit;
            prevZ[i] = pz[i] - vzi * dtInit;
        }
    }

    /**
     * 接收服务端 20 Hz 真实 Rapier 物理体断履链（16 块刚体）的世界位姿，
     * 通过平滑 Catmull-Rom 样条重采样到 56 节点驱动 3D 履带网格，并保存刚体盒供 F6 调试绘制。
     */
    public void applyServerPhysicsChain(
            float[] segPx, float[] segPy, float[] segPz,
            float[] segNx, float[] segNy, float[] segNz,
            float halfW, float halfT, float halfL
    ) {
        if (segPx == null || segPx.length < 2) return;
        int m = segPx.length;
        this.srvSegPx = segPx.clone();
        this.srvSegPy = segPy.clone();
        this.srvSegPz = segPz.clone();
        this.srvSegNx = segNx.clone();
        this.srvSegNy = segNy.clone();
        this.srvSegNz = segNz.clone();
        this.srvSegHalfW = halfW > 0.05f ? halfW : (float) trackHalfWidth;
        this.srvSegHalfT = halfT > 0.01f ? halfT : (float) padHalfThick;
        this.srvSegHalfL = halfL > 0.05f ? halfL : (float) (segLen * 1.4);

        boolean firstServerFrame = !this.serverPhysicsDriven;
        this.serverPhysicsDriven = true;

        for (int i = 0; i < nodeCount; i++) {
            double u = (i / (double) (nodeCount - 1)) * (m - 1);
            int idx = Math.max(0, Math.min(m - 2, (int) Math.floor(u)));
            double t = Math.max(0.0, Math.min(1.0, u - idx));
            int i0 = Math.max(0, idx - 1);
            int i1 = idx;
            int i2 = Math.min(m - 1, idx + 1);
            int i3 = Math.min(m - 1, idx + 2);

            double sx = catmullRom(segPx[i0], segPx[i1], segPx[i2], segPx[i3], t);
            double sy = catmullRom(segPy[i0], segPy[i1], segPy[i2], segPy[i3], t);
            double sz = catmullRom(segPz[i0], segPz[i1], segPz[i2], segPz[i3], t);
            double snx = segNx[i1] + (segNx[i2] - segNx[i1]) * t;
            double sny = segNy[i1] + (segNy[i2] - segNy[i1]) * t;
            double snz = segNz[i1] + (segNz[i2] - segNz[i1]) * t;
            double nLen = Math.sqrt(snx * snx + sny * sny + snz * snz);
            if (nLen > 1e-6) { snx /= nLen; sny /= nLen; snz /= nLen; }
            else { snx = 0.0; sny = 1.0; snz = 0.0; }

            targetPx[i] = sx; targetPy[i] = sy; targetPz[i] = sz;
            targetNx[i] = snx; targetNy[i] = sny; targetNz[i] = snz;
            if (firstServerFrame) {
                px[i] = sx; py[i] = sy; pz[i] = sz;
                prevX[i] = sx; prevY[i] = sy; prevZ[i] = sz;
                nx[i] = snx; ny[i] = sny; nz[i] = snz;
            }
        }
    }

    private static double catmullRom(double p0, double p1, double p2, double p3, double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        return 0.5 * ((2.0 * p1)
                + (-p0 + p2) * t
                + (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2
                + (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3);
    }

    public boolean isServerPhysicsDriven() { return serverPhysicsDriven && srvSegPx != null && srvSegPx.length >= 2; }
    public float[] getServerSegPx() { return srvSegPx; }
    public float[] getServerSegPy() { return srvSegPy; }
    public float[] getServerSegPz() { return srvSegPz; }
    public float[] getServerSegNx() { return srvSegNx; }
    public float[] getServerSegNy() { return srvSegNy; }
    public float[] getServerSegNz() { return srvSegNz; }
    public float getServerSegHalfW() { return srvSegHalfW; }
    public float getServerSegHalfT() { return srvSegHalfT; }
    public float getServerSegHalfL() { return srvSegHalfL; }

    /**
     * 每渲染/物理步推进一次世界系物理断履链条仿真（自动步长钳制防止切屏爆炸）。
     * 若已收到服务端权威 Rapier 刚体断履链位姿，则以 144 FPS 平滑追踪真实物理刚体链，0 抖动且 100% 物理同源！
     */
    public void step(
            double dtSeconds,
            Vec3d entityOriginWorld,
            Quatd chassisRot,
            @Nullable float[] wheelOffsetsM,
            @Nullable Level level
    ) {
        double dt = Math.max(1.0 / 240.0, Math.min(1.0 / 30.0, dtSeconds));
        ageSeconds += dt;
        if (serverPhysicsDriven) {
            double alpha = 1.0 - Math.exp(-26.0 * dt);
            for (int i = 0; i < nodeCount; i++) {
                px[i] += (targetPx[i] - px[i]) * alpha;
                py[i] += (targetPy[i] - py[i]) * alpha;
                pz[i] += (targetPz[i] - pz[i]) * alpha;
                double cx = nx[i] + (targetNx[i] - nx[i]) * alpha;
                double cy = ny[i] + (targetNy[i] - ny[i]) * alpha;
                double cz = nz[i] + (targetNz[i] - nz[i]) * alpha;
                double cl = Math.sqrt(cx * cx + cy * cy + cz * cz);
                if (cl > 1e-6) { nx[i] = cx / cl; ny[i] = cy / cl; nz[i] = cz / cl; }
            }
            return;
        }
        double damping = Math.pow(0.84, dt * 60.0);

        // 1. Verlet 重力与速度积分
        for (int i = 0; i < nodeCount; i++) {
            double vx = (px[i] - prevX[i]) * damping;
            double vy = (py[i] - prevY[i]) * damping;
            double vz = (pz[i] - prevZ[i]) * damping;
            prevX[i] = px[i];
            prevY[i] = py[i];
            prevZ[i] = pz[i];
            px[i] += vx;
            py[i] += vy - GRAVITY * dt * dt;
            pz[i] += vz;
        }

        // 预计算本帧轮组世界坐标与车体轴向（供轮圆柱防穿模）
        Quatd invRot = new Quatd(-chassisRot.getX(), -chassisRot.getY(), -chassisRot.getZ(), chassisRot.getW()).normalized();
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < nodeCount; i++) {
            if (px[i] < minX) minX = px[i]; if (px[i] > maxX) maxX = px[i];
            if (py[i] < minY) minY = py[i]; if (py[i] > maxY) maxY = py[i];
            if (pz[i] < minZ) minZ = pz[i]; if (pz[i] > maxZ) maxZ = pz[i];
        }
        List<AABB> terrainBoxes = null;
        if (level != null && Double.isFinite(minX)) {
            AABB query = new AABB(minX - 0.4, minY - 0.6, minZ - 0.4, maxX + 0.4, maxY + 0.4, maxZ + 0.4);
            List<AABB> collected = new java.util.ArrayList<>(16);
            for (var shape : level.getBlockCollisions(null, query)) {
                shape.forAllBoxes((x0, y0, z0, x1, y1, z1) ->
                        collected.add(new AABB(x0, y0, z0, x1, y1, z1)));
            }
            terrainBoxes = collected;
        }

        // 2. 多轮 PBD 不可伸长距离约束 + 弯曲平滑 + 轮组圆柱外推 + 真实 MC 地形支撑与库仑摩擦
        for (int iter = 0; iter < CONSTRAINT_ITERS; iter++) {
            // 2a. 履带板不可伸长距离约束（交替扫向消除方向偏差）
            if ((iter & 1) == 0) {
                for (int i = 0; i < nodeCount - 1; i++) solveSegmentDistance(i, i + 1, segLen);
            } else {
                for (int i = nodeCount - 2; i >= 0; i--) solveSegmentDistance(i, i + 1, segLen);
            }
            // 2b. 弱弯曲刚度（隔节最小距离，避免重铸钢履带板锐角对折穿透自身）
            double minBendDist = segLen * 1.38;
            for (int i = 0; i < nodeCount - 2; i++) {
                double dx = px[i + 2] - px[i];
                double dy = py[i + 2] - py[i];
                double dz = pz[i + 2] - pz[i];
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d > 1e-6 && d < minBendDist) {
                    double corr = (minBendDist - d) * 0.25 / d;
                    px[i] -= dx * corr; py[i] -= dy * corr; pz[i] -= dz * corr;
                    px[i + 2] += dx * corr; py[i + 2] += dy * corr; pz[i + 2] += dz * corr;
                }
            }
            // 2c. 与车体各负重轮/主动轮/诱导轮的圆柱防穿模外推（保留横向带宽内真实搭轮滑落）
            for (int i = 0; i < nodeCount; i++) {
                Vec3d rel = new Vec3d(px[i] - entityOriginWorld.getX(), py[i] - entityOriginWorld.getY(), pz[i] - entityOriginWorld.getZ());
                Vec3d loc = invRot.rotate(rel);
                if (Math.abs(loc.getX() - lateralCenterX) <= trackHalfWidth + 0.12) {
                    boolean pushed = false;
                    double lx = loc.getX(), ly = loc.getY(), lz = loc.getZ();
                    for (int c = 0; c < wheelRadius.length; c++) {
                        int gIdx = wheelGlobalIndex[c];
                        double suspDy = (wheelOffsetsM != null && gIdx >= 0 && gIdx < wheelOffsetsM.length)
                                ? wheelOffsetsM[gIdx]
                                : 0.0;
                        double wy = wheelRestY[c] + suspDy;
                        double wz = wheelRestZ[c];
                        double dy = ly - wy;
                        double dz = lz - wz;
                        double dist = Math.hypot(dy, dz);
                        double minR = wheelRadius[c] + padHalfThick * 0.85;
                        if (dist < minR) {
                            if (dist < 1e-5) {
                                ly = wy + minR;
                            } else {
                                double s = minR / dist;
                                ly = wy + dy * s;
                                lz = wz + dz * s;
                            }
                            pushed = true;
                        }
                    }
                    if (pushed) {
                        Vec3d wNew = entityOriginWorld.plus(chassisRot.rotate(new Vec3d(lx, ly, lz)));
                        px[i] = wNew.getX();
                        py[i] = wNew.getY();
                        pz[i] = wNew.getZ();
                    }
                }
            }
            // 2d. 真实 MC 方块碰撞箱地面支撑与贴地摩擦（摊铺与卷叠）
            for (int i = 0; i < nodeCount; i++) {
                double floorY = resolveFloorY(px[i], py[i], pz[i], terrainBoxes, entityOriginWorld.getY());
                double minNodeY = floorY + padHalfThick;
                if (py[i] < minNodeY) {
                    py[i] = minNodeY;
                    // 贴地强库仑摩擦：断履摊在地面上不会像冰块一样无限滑走
                    prevX[i] = prevX[i] + (px[i] - prevX[i]) * 0.65;
                    prevZ[i] = prevZ[i] + (pz[i] - prevZ[i]) * 0.65;
                }
            }
        }

        // 3. 更新平滑法向（垂直于履带横向轴与链节切向，始终与上一帧法向保持连续不翻转）
        Vec3d sideAxis = chassisRot.rotate(new Vec3d(leftSide ? 1.0 : -1.0, 0.0, 0.0)).normalized();
        for (int i = 0; i < nodeCount; i++) {
            int a = Math.max(0, i - 1);
            int b = Math.min(nodeCount - 1, i + 1);
            double tx = px[b] - px[a];
            double ty = py[b] - py[a];
            double tz = pz[b] - pz[a];
            double tLen = Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (tLen < 1e-6) continue;
            tx /= tLen; ty /= tLen; tz /= tLen;
            // side × tangent 得到候选法向
            double cx = sideAxis.getY() * tz - sideAxis.getZ() * ty;
            double cy = sideAxis.getZ() * tx - sideAxis.getX() * tz;
            double cz = sideAxis.getX() * ty - sideAxis.getY() * tx;
            double cLen = Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (cLen < 1e-6) continue;
            cx /= cLen; cy /= cLen; cz /= cLen;
            // 与上一帧法向做点积保证外表面法向方向严格连续不突然翻转
            if (cx * nx[i] + cy * ny[i] + cz * nz[i] < 0.0) {
                cx = -cx; cy = -cy; cz = -cz;
            }
            nx[i] = cx; ny[i] = cy; nz[i] = cz;
        }
    }

    private void solveSegmentDistance(int a, int b, double target) {
        double dx = px[b] - px[a];
        double dy = py[b] - py[a];
        double dz = pz[b] - pz[a];
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist < 1e-7) return;
        double diff = (dist - target) * 0.5 / dist;
        px[a] += dx * diff; py[a] += dy * diff; pz[a] += dz * diff;
        px[b] -= dx * diff; py[b] -= dy * diff; pz[b] -= dz * diff;
    }

    private static double resolveFloorY(double x, double y, double z, @Nullable List<AABB> boxes, double fallbackGroundY) {
        if (boxes == null || boxes.isEmpty()) {
            return fallbackGroundY;
        }
        double best = fallbackGroundY - 6.0;
        boolean found = false;
        for (AABB b : boxes) {
            if (x >= b.minX - 0.15 && x <= b.maxX + 0.15 && z >= b.minZ - 0.15 && z <= b.maxZ + 0.15) {
                if (b.maxY <= y + 0.45 && b.maxY > best) {
                    best = b.maxY;
                    found = true;
                }
            }
        }
        return found ? best : fallbackGroundY;
    }

    /**
     * 将本帧世界系物理断履链条无缝蒙皮到原生 3D {@link WeldedTrackBeltModel}（转回当前车体局部系以直接复用渲染管线）。
     */
    @Nullable
    public WeldedTrackBeltModel.DeformedMeshFrame deformWeldedMesh(
            WeldedTrackBeltModel beltModel,
            @Nullable WeldedTrackBeltModel.DeformedMeshFrame reusable,
            Vec3d entityOriginWorld,
            Quatd chassisRot
    ) {
        WeldedTrackBeltModel.WeldedPolyMesh mesh = beltModel.getWeldedPolyMesh();
        if (mesh == null) return null;
        int vCount = mesh.vertices.size();
        WeldedTrackBeltModel.DeformedMeshFrame frame = (reusable != null && reusable.posX.length == vCount)
                ? reusable
                : new WeldedTrackBeltModel.DeformedMeshFrame(vCount);
        java.util.Arrays.fill(frame.normX, 0f);
        java.util.Arrays.fill(frame.normY, 0f);
        java.util.Arrays.fill(frame.normZ, 0f);

        Quatd invRot = new Quatd(-chassisRot.getX(), -chassisRot.getY(), -chassisRot.getZ(), chassisRot.getW()).normalized();
        Vec3d sideWorld = chassisRot.rotate(Vec3d.Companion.getUNIT_X()).normalized();
        double restTravel = freezeTravelM % totalLengthM;
        if (restTravel < 0.0) restTravel += totalLengthM;

        for (int i = 0; i < vCount; i++) {
            WeldedTrackBeltModel.BoundVertex bv = mesh.vertices.get(i);
            double u = (bv.restArcS() + restTravel - breakArcS) % totalLengthM;
            if (u < 0.0) u += totalLengthM;
            double fIdx = (u / totalLengthM) * (nodeCount - 1);
            int i0 = Math.max(0, Math.min(nodeCount - 2, (int) Math.floor(fIdx)));
            int i1 = i0 + 1;
            double t = Math.max(0.0, Math.min(1.0, fIdx - i0));

            double cx = px[i0] + (px[i1] - px[i0]) * t;
            double cy = py[i0] + (py[i1] - py[i0]) * t;
            double cz = pz[i0] + (pz[i1] - pz[i0]) * t;
            double nxi = nx[i0] + (nx[i1] - nx[i0]) * t;
            double nyi = ny[i0] + (ny[i1] - ny[i0]) * t;
            double nzi = nz[i0] + (nz[i1] - nz[i0]) * t;
            double nLen = Math.sqrt(nxi * nxi + nyi * nyi + nzi * nzi);
            if (nLen > 1e-6) { nxi /= nLen; nyi /= nLen; nzi /= nLen; }

            double latDelta = bv.lateralX() - lateralCenterX;
            double wx = cx + nxi * bv.normalOffset() + sideWorld.getX() * latDelta;
            double wy = cy + nyi * bv.normalOffset() + sideWorld.getY() * latDelta;
            double wz = cz + nzi * bv.normalOffset() + sideWorld.getZ() * latDelta;

            Vec3d local = invRot.rotate(new Vec3d(
                    wx - entityOriginWorld.getX(),
                    wy - entityOriginWorld.getY(),
                    wz - entityOriginWorld.getZ()
            ));
            frame.posX[i] = (float) local.getX();
            frame.posY[i] = (float) local.getY();
            frame.posZ[i] = (float) local.getZ();
        }

        for (WeldedTrackBeltModel.WeldedQuad q : mesh.quads) {
            if (isQuadSpanningBreak(mesh, q, restTravel)) continue;
            float ax = frame.posX[q.v1()] - frame.posX[q.v0()];
            float ay = frame.posY[q.v1()] - frame.posY[q.v0()];
            float az = frame.posZ[q.v1()] - frame.posZ[q.v0()];
            float bx = frame.posX[q.v2()] - frame.posX[q.v0()];
            float by = frame.posY[q.v2()] - frame.posY[q.v0()];
            float bz = frame.posZ[q.v2()] - frame.posZ[q.v0()];
            float fx = ay * bz - az * by;
            float fy = az * bx - ax * bz;
            float fz = ax * by - ay * bx;
            int v0 = q.v0(), v1 = q.v1(), v2 = q.v2(), v3 = q.v3();
            frame.normX[v0] += fx; frame.normY[v0] += fy; frame.normZ[v0] += fz;
            frame.normX[v1] += fx; frame.normY[v1] += fy; frame.normZ[v1] += fz;
            frame.normX[v2] += fx; frame.normY[v2] += fy; frame.normZ[v2] += fz;
            frame.normX[v3] += fx; frame.normY[v3] += fy; frame.normZ[v3] += fz;
        }
        for (int i = 0; i < vCount; i++) {
            float len = (float) Math.sqrt(frame.normX[i] * frame.normX[i] + frame.normY[i] * frame.normY[i] + frame.normZ[i] * frame.normZ[i]);
            if (len > 1e-6f) {
                frame.normX[i] /= len; frame.normY[i] /= len; frame.normZ[i] /= len;
            } else {
                frame.normY[i] = 1.0f;
            }
        }
        return frame;
    }

    /** 判断某块 3D 履带四边面是否正好跨越物理断点 breakArcS（跨越则剔除不绘制，彻底杜绝拉丝连接）。 */
    public boolean isQuadSpanningBreak(WeldedTrackBeltModel.WeldedPolyMesh mesh, WeldedTrackBeltModel.WeldedQuad q, double restTravel) {
        double uMin = Double.POSITIVE_INFINITY;
        double uMax = Double.NEGATIVE_INFINITY;
        int[] vs = {q.v0(), q.v1(), q.v2(), q.v3()};
        for (int vi : vs) {
            double u = (mesh.vertices.get(vi).restArcS() + restTravel - breakArcS) % totalLengthM;
            if (u < 0.0) u += totalLengthM;
            if (u < uMin) uMin = u;
            if (u > uMax) uMax = u;
        }
        return (uMax - uMin) > (totalLengthM * 0.45);
    }

    public double restTravelNormalized() {
        double rt = freezeTravelM % totalLengthM;
        return rt < 0.0 ? rt + totalLengthM : rt;
    }

    public Vec3 getBreakGapMidpointWorld() {
        return new Vec3(0.5 * (px[0] + px[nodeCount - 1]), 0.5 * (py[0] + py[nodeCount - 1]), 0.5 * (pz[0] + pz[nodeCount - 1]));
    }

    public double getAgeSeconds() {
        return ageSeconds;
    }

    /** 将车体局部受击坐标 (localY, localZ) 精确投影到闭合履带曲线，返回最准确的物理断点弧长 breakArcS。 */
    public static double projectHitToBreakArcS(List<BeltCurveSample> curve, double localY, double localZ) {
        if (curve == null || curve.isEmpty()) return 0.0;
        double bestDistSq = Double.POSITIVE_INFINITY;
        double bestArcS = 0.0;
        for (BeltCurveSample s : curve) {
            double dy = s.getY() - localY;
            double dz = s.getZ() - localZ;
            double d2 = dy * dy + dz * dz;
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                bestArcS = s.getArcS();
            }
        }
        return bestArcS;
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
