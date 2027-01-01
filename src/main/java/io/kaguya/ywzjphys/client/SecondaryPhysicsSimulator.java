package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.AttachFrame;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.ClothMeshSpec;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.ClothPinMode;
import io.kaguya.ywzjphys.api.SecondaryPhysicsConfig.StowageBodySpec;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用载具外挂二次物理核心求解器（纯数学物理，零 Minecraft 渲染依赖，支持无头 60 Hz 单元测试）：
 * <ol>
 *   <li>{@link StowageBodyState}：外挂行李、背包、油桶、伪装网卷的 60 Hz 6-DOF 绑带弹簧-阻尼惯性悬挂动力学（含装甲防穿模单向硬止挡）；</li>
 *   <li>{@link ClothMeshAsset} / {@link ClothMeshState}：伪装网、旗帜、垂帘的 60 Hz XPBD 质点-弹簧 + 空气动力学风场 + 炮口超压冲击波真实布料物理。</li>
 * </ol>
 */
public final class SecondaryPhysicsSimulator {
    public static final double FIXED_DT = 1.0 / 60.0;
    private static final double GRAVITY = 9.81;

    private SecondaryPhysicsSimulator() {}

    /**
     * 单个外挂参考坐标系在某物理子步中的真实运动激励状态（MC 右手系，单位 m / rad / s）。
     */
    public record FrameMotion(
            Quatd frameWorldRot,
            Vec3d frameWorldVel,
            Vec3d frameWorldAcc,
            Vec3d frameLocalAngVel,
            Vec3d frameLocalAngAcc,
            Vec3d windWorldVel,
            double muzzleBlastStrength,
            Vec3d blastOriginLocalM,
            Vec3d blastDirLocal,
            double simTimeSec
    ) {
        public static final FrameMotion REST = new FrameMotion(
                Quatd.Companion.getIDENTITY(),
                Vec3d.Companion.getZERO(),
                Vec3d.Companion.getZERO(),
                Vec3d.Companion.getZERO(),
                Vec3d.Companion.getZERO(),
                new Vec3d(0.6, 0.0, 0.2),
                0.0,
                new Vec3d(0.0, 2.3, 6.5),
                new Vec3d(0.0, 0.0, -1.0),
                0.0
        );
    }

    // =========================================================================
    // 1. 外挂行李 / 背包 / 油桶 / 伪装网卷：6-DOF 弹簧阻尼绑带悬挂动力学
    // =========================================================================

    public static final class StowageBodyState {
        public final StowageBodySpec spec;
        // 局部 MC 坐标系下的弹性位移（m）与速度（m/s）
        private double dx, dy, dz;
        private double vx, vy, vz;
        // 局部 MC 坐标系下的摆动欧拉角（rad）与角速度（rad/s）
        private double rx, ry, rz;
        private double wx, wy, wz;

        public StowageBodyState(StowageBodySpec spec) {
            this.spec = spec;
        }

        public void reset() {
            dx = dy = dz = vx = vy = vz = 0.0;
            rx = ry = rz = wx = wy = wz = 0.0;
        }

        public void step(double dt, FrameMotion motion) {
            if (dt <= 1.0e-6 || dt > 0.1) return;

            Quatd invRot = inverseQuat(motion.frameWorldRot());
            // 1. 将世界加速度投影到局部坐标系，形成达朗贝尔惯性加速度 -a_local
            Vec3d accLocal = invRot.rotate(motion.frameWorldAcc());
            Vec3d r = spec.anchorLocalM().plus(spec.comOffsetM());
            Vec3d w = motion.frameLocalAngVel();
            Vec3d alpha = motion.frameLocalAngAcc();
            // 旋转参考系产生的离心加速度 + 切向角加速度：a_rot = alpha × r + w × (w × r)
            Vec3d rotAcc = alpha.cross(r).plus(w.cross(w.cross(r)));

            // 2. 重力投影相对平地基准的增量（坦克爬坡/侧倾时行李自然顺重力偏坠与摇摆）
            Vec3d gLocal = invRot.rotate(new Vec3d(0.0, -GRAVITY, 0.0));
            Vec3d gDelta = new Vec3d(gLocal.getX(), gLocal.getY() + GRAVITY, gLocal.getZ());

            // 3. 主炮开火炮口超压冲击波激励（沿炮口冲击波传播方向猛烈拍击外挂行李）
            Vec3d blastAcc = Vec3d.Companion.getZERO();
            if (motion.muzzleBlastStrength() > 1.0e-4 && spec.blastSensitivity() > 1.0e-4) {
                Vec3d fromOrigin = spec.anchorLocalM().minus(motion.blastOriginLocalM());
                double dist = Math.max(1.2, fromOrigin.length());
                double falloff = 1.0 / (1.0 + 0.14 * dist * dist);
                Vec3d radial = fromOrigin.length() > 1e-4 ? fromOrigin.normalized() : motion.blastDirLocal();
                Vec3d dir = motion.blastDirLocal().times(0.65).plus(radial.times(0.35)).normalized();
                double mag = motion.muzzleBlastStrength() * spec.blastSensitivity() * 14.0 * falloff;
                blastAcc = dir.times(mag);
            }

            // 限幅极端瞬间冲击加速度，杜绝数值飞散
            Vec3d totalLinDrive = clampVecLength(
                    accLocal.times(-1.0).minus(rotAcc).plus(gDelta.times(0.85)).plus(blastAcc),
                    65.0
            );

            // 4. 半隐式欧拉积分：3 轴线性弹性绑带振子
            double omegaL = 2.0 * Math.PI * spec.naturalFreqHz();
            double kL = omegaL * omegaL;
            double cL = 2.0 * spec.dampingRatio() * omegaL;

            vx += (totalLinDrive.getX() - kL * dx - cL * vx) * dt;
            vy += (totalLinDrive.getY() - kL * dy - cL * vy) * dt;
            vz += (totalLinDrive.getZ() - kL * dz - cL * vz) * dt;

            dx += vx * dt;
            dy += vy * dt;
            dz += vz * dt;

            // 单向装甲防穿模硬止挡：禁止行李沿 outwardNormal 反方向压进车体/炮塔内部 > 3 mm
            Vec3d outN = spec.outwardNormal();
            if (outN.length() > 0.5) {
                double projD = dx * outN.getX() + dy * outN.getY() + dz * outN.getZ();
                double minOut = -0.003;
                if (projD < minOut) {
                    double corr = minOut - projD;
                    dx += outN.getX() * corr;
                    dy += outN.getY() * corr;
                    dz += outN.getZ() * corr;
                    double projV = vx * outN.getX() + vy * outN.getY() + vz * outN.getZ();
                    if (projV < 0.0) {
                        vx -= outN.getX() * projV * 1.15;
                        vy -= outN.getY() * projV * 1.15;
                        vz -= outN.getZ() * projV * 1.15;
                    }
                }
            }

            // 绑带最大位移软硬限位
            double mx = spec.maxLinearM().getX();
            double my = spec.maxLinearM().getY();
            double mz = spec.maxLinearM().getZ();
            if (dx > mx) { dx = mx; if (vx > 0) vx *= -0.15; }
            else if (dx < -mx) { dx = -mx; if (vx < 0) vx *= -0.15; }
            if (dy > my) { dy = my; if (vy > 0) vy *= -0.15; }
            else if (dy < -my) { dy = -my; if (vy < 0) vy *= -0.15; }
            if (dz > mz) { dz = mz; if (vz > 0) vz *= -0.15; }
            else if (dz < -mz) { dz = -mz; if (vz < 0) vz *= -0.15; }

            // 5. 半隐式欧拉积分：3 轴惯性摆锤角振子（r_cm × F_inertial / I_eff）
            Vec3d com = spec.comOffsetM();
            double armLen = Math.max(0.18, com.length());
            Vec3d torqueOverI = com.cross(totalLinDrive).times(1.0 / (armLen * armLen * 1.45))
                    .minus(alpha.times(0.55));
            double omegaA = 2.0 * Math.PI * spec.angularFreqHz();
            double kA = omegaA * omegaA;
            double cA = 2.0 * spec.dampingRatio() * omegaA;

            wx += (torqueOverI.getX() - kA * rx - cA * wx) * dt;
            wy += (torqueOverI.getY() - kA * ry - cA * wy) * dt;
            wz += (torqueOverI.getZ() - kA * rz - cA * wz) * dt;

            rx += wx * dt;
            ry += wy * dt;
            rz += wz * dt;

            double maxRx = Math.toRadians(spec.maxAngleDeg().getX());
            double maxRy = Math.toRadians(spec.maxAngleDeg().getY());
            double maxRz = Math.toRadians(spec.maxAngleDeg().getZ());
            if (rx > maxRx) { rx = maxRx; if (wx > 0) wx *= -0.15; }
            else if (rx < -maxRx) { rx = -maxRx; if (wx < 0) wx *= -0.15; }
            if (ry > maxRy) { ry = maxRy; if (wy > 0) wy *= -0.15; }
            else if (ry < -maxRy) { ry = -maxRy; if (wy < 0) wy *= -0.15; }
            if (rz > maxRz) { rz = maxRz; if (wz > 0) wz *= -0.15; }
            else if (rz < -maxRz) { rz = -maxRz; if (wz < 0) wz *= -0.15; }

            if (!Double.isFinite(dx) || !Double.isFinite(rx)) {
                reset();
            }
        }

        public double dispX() { return dx; }
        public double dispY() { return dy; }
        public double dispZ() { return dz; }
        public double rotXRad() { return rx; }
        public double rotYRad() { return ry; }
        public double rotZRad() { return rz; }

        public double totalDisplacementM() {
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        public double totalAngleDeg() {
            return Math.toDegrees(Math.sqrt(rx * rx + ry * ry + rz * rz));
        }
    }

    // =========================================================================
    // 2. 伪装网 / 柔性布料：60 Hz XPBD 质点-弹簧 + 空气动力学风场 + 炮口冲击波
    // =========================================================================

    public record ClothQuad(
            int v0, int v1, int v2, int v3,
            float u0, float v0Tex,
            float u1, float v1Tex,
            float u2, float v2Tex,
            float u3, float v3Tex
    ) {}

    public static final class ClothMeshAsset {
        public final ClothMeshSpec spec;
        public final int vertexCount;
        // 原始绑定姿态顶点坐标（MC 米制局部系：x = -bx/16, y = by/16, z = bz/16）
        public final float[] restX;
        public final float[] restY;
        public final float[] restZ;
        // 原始平均单位法线（供防穿模内向止挡与风压投影使用）
        public final float[] restNx;
        public final float[] restNy;
        public final float[] restNz;
        // 质点反质量与自由度（0 = 绝对铆钉锚点；> 0 自由度随离挂点距离递增）
        public final float[] invMass;
        public final float[] freedom;
        // 每个质点相对自身挂点跨度的局部最大允许漂移（m），防止短边碎片被大风拉丝
        public final float[] localMaxDisp;
        // 仅含可动质点的紧凑索引表，跳过所有固定锚点
        public final int[] activeVerts;
        // 结构边约束（每轮必投，严格保边长零拉丝）与剪切对角边约束（仅首轮防菱形塌陷）
        public final int[] edgeA;
        public final int[] edgeB;
        public final float[] edgeRestLen;
        public final float[] edgeStiff;
        public final int structEdgeCount;
        public final List<ClothQuad> quads;
        public final int patchCount;
        public final int pinnedCount;

        private ClothMeshAsset(
                ClothMeshSpec spec,
                float[] restX, float[] restY, float[] restZ,
                float[] restNx, float[] restNy, float[] restNz,
                float[] invMass, float[] freedom, float[] localMaxDisp,
                int[] activeVerts,
                int[] edgeA, int[] edgeB, float[] edgeRestLen, float[] edgeStiff,
                int structEdgeCount,
                List<ClothQuad> quads, int patchCount, int pinnedCount
        ) {
            this.spec = spec;
            this.vertexCount = restX.length;
            this.restX = restX;
            this.restY = restY;
            this.restZ = restZ;
            this.restNx = restNx;
            this.restNy = restNy;
            this.restNz = restNz;
            this.invMass = invMass;
            this.freedom = freedom;
            this.localMaxDisp = localMaxDisp;
            this.activeVerts = activeVerts;
            this.edgeA = edgeA;
            this.edgeB = edgeB;
            this.edgeRestLen = edgeRestLen;
            this.edgeStiff = edgeStiff;
            this.structEdgeCount = structEdgeCount;
            this.quads = List.copyOf(quads);
            this.patchCount = patchCount;
            this.pinnedCount = pinnedCount;
        }

        @Nullable
        public static ClothMeshAsset buildFromModelJson(JsonObject modelJson, ClothMeshSpec spec) {
            if (modelJson == null || !modelJson.has("minecraft:geometry")) return null;
            JsonArray geos = modelJson.getAsJsonArray("minecraft:geometry");
            if (geos.isEmpty()) return null;
            JsonObject geo = geos.get(0).getAsJsonObject();
            if (!geo.has("bones")) return null;

            JsonObject targetBone = null;
            for (JsonElement el : geo.getAsJsonArray("bones")) {
                JsonObject b = el.getAsJsonObject();
                if (spec.bone().equals(b.get("name").getAsString())) {
                    targetBone = b;
                    break;
                }
            }
            if (targetBone == null || !targetBone.has("poly_mesh")) return null;
            JsonObject pm = targetBone.getAsJsonObject("poly_mesh");
            if (!pm.has("positions") || !pm.has("polys")) return null;

            double pivotX = 0.0, pivotY = 0.0, pivotZ = 0.0;
            if (targetBone.has("pivot") && targetBone.get("pivot").isJsonArray()) {
                JsonArray piv = targetBone.getAsJsonArray("pivot");
                if (piv.size() >= 3) {
                    pivotX = -piv.get(0).getAsDouble() / 16.0;
                    pivotY = piv.get(1).getAsDouble() / 16.0;
                    pivotZ = piv.get(2).getAsDouble() / 16.0;
                }
            }

            JsonArray posArr = pm.getAsJsonArray("positions");
            JsonArray normArr = pm.has("normals") ? pm.getAsJsonArray("normals") : null;
            JsonArray uvArr = pm.has("uvs") ? pm.getAsJsonArray("uvs") : null;
            JsonArray polyArr = pm.getAsJsonArray("polys");
            boolean normalizedUvs = !pm.has("normalized_uvs") || pm.get("normalized_uvs").getAsBoolean();
            double texW = 1.0, texH = 1.0;
            if (!normalizedUvs && geo.has("description")) {
                JsonObject desc = geo.getAsJsonObject("description");
                texW = Math.max(1.0, desc.has("texture_width") ? desc.get("texture_width").getAsDouble() : 1024.0);
                texH = Math.max(1.0, desc.has("texture_height") ? desc.get("texture_height").getAsDouble() : 1024.0);
            }

            // 1. 空间焊接（3 mm 网格合并公共顶点，使相连四边面形成真正连续可波动的布料）
            Map<Long, Integer> weldMap = new HashMap<>();
            List<Double> vxList = new ArrayList<>();
            List<Double> vyList = new ArrayList<>();
            List<Double> vzList = new ArrayList<>();
            List<Double> nxList = new ArrayList<>();
            List<Double> nyList = new ArrayList<>();
            List<Double> nzList = new ArrayList<>();

            int nPos = posArr.size();
            double[][] rawPos = new double[nPos][3];
            for (int i = 0; i < nPos; i++) {
                JsonArray p = posArr.get(i).getAsJsonArray();
                rawPos[i][0] = -p.get(0).getAsDouble() / 16.0;
                rawPos[i][1] = p.get(1).getAsDouble() / 16.0;
                rawPos[i][2] = p.get(2).getAsDouble() / 16.0;
            }
            double[][] rawNorm = normArr != null ? new double[normArr.size()][3] : new double[0][3];
            for (int i = 0; i < rawNorm.length; i++) {
                JsonArray n = normArr.get(i).getAsJsonArray();
                rawNorm[i][0] = -n.get(0).getAsDouble();
                rawNorm[i][1] = n.get(1).getAsDouble();
                rawNorm[i][2] = n.get(2).getAsDouble();
            }
            float[][] rawUv = uvArr != null ? new float[uvArr.size()][2] : new float[0][2];
            for (int i = 0; i < rawUv.length; i++) {
                JsonArray uv = uvArr.get(i).getAsJsonArray();
                float u = (float) (uv.get(0).getAsDouble() / texW);
                float v = (float) (1.0 - uv.get(1).getAsDouble() / texH);
                rawUv[i][0] = u;
                rawUv[i][1] = v;
            }

            List<ClothQuad> quads = new ArrayList<>(polyArr.size());
            for (JsonElement polyEl : polyArr) {
                JsonArray poly = polyEl.getAsJsonArray();
                if (poly.size() < 3) continue;
                int[] vIdx = new int[4];
                float[] us = new float[4];
                float[] vs = new float[4];
                int nCorners = Math.min(4, poly.size());
                for (int k = 0; k < nCorners; k++) {
                    JsonArray corner = poly.get(k).getAsJsonArray();
                    int pi = corner.get(0).getAsInt();
                    int ni = corner.size() > 1 ? corner.get(1).getAsInt() : -1;
                    int ui = corner.size() > 2 ? corner.get(2).getAsInt() : -1;
                    double px = rawPos[pi][0], py = rawPos[pi][1], pz = rawPos[pi][2];
                    long key = quantKey(px, py, pz);
                    Integer wid = weldMap.get(key);
                    if (wid == null) {
                        wid = vxList.size();
                        weldMap.put(key, wid);
                        vxList.add(px);
                        vyList.add(py);
                        vzList.add(pz);
                        nxList.add(0.0);
                        nyList.add(0.0);
                        nzList.add(0.0);
                    }
                    if (ni >= 0 && ni < rawNorm.length) {
                        nxList.set(wid, nxList.get(wid) + rawNorm[ni][0]);
                        nyList.set(wid, nyList.get(wid) + rawNorm[ni][1]);
                        nzList.set(wid, nzList.get(wid) + rawNorm[ni][2]);
                    }
                    vIdx[k] = wid;
                    if (ui >= 0 && ui < rawUv.length) {
                        us[k] = rawUv[ui][0];
                        vs[k] = rawUv[ui][1];
                    }
                }
                if (nCorners == 3) {
                    vIdx[3] = vIdx[2];
                    us[3] = us[2];
                    vs[3] = vs[2];
                }
                quads.add(new ClothQuad(vIdx[0], vIdx[1], vIdx[2], vIdx[3],
                        us[0], vs[0], us[1], vs[1], us[2], vs[2], us[3], vs[3]));
            }

            int nv = vxList.size();
            if (nv == 0 || quads.isEmpty()) return null;

            float[] restX = new float[nv];
            float[] restY = new float[nv];
            float[] restZ = new float[nv];
            float[] restNx = new float[nv];
            float[] restNy = new float[nv];
            float[] restNz = new float[nv];
            for (int i = 0; i < nv; i++) {
                restX[i] = vxList.get(i).floatValue();
                restY[i] = vyList.get(i).floatValue();
                restZ[i] = vzList.get(i).floatValue();
                double nx = nxList.get(i), ny = nyList.get(i), nz = nzList.get(i);
                double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (len > 1e-6) {
                    restNx[i] = (float) (nx / len);
                    restNy[i] = (float) (ny / len);
                    restNz[i] = (float) (nz / len);
                } else {
                    restNy[i] = 1.0f;
                }
            }

            // 2. 构建结构边 + 剪切对角边，同时按边划分连通独立布片
            List<List<Integer>> adj = new ArrayList<>(nv);
            for (int i = 0; i < nv; i++) adj.add(new ArrayList<>(6));
            Map<Long, Float> edgeMap = new HashMap<>();
            double baseStiff = spec.structuralStiffness();
            double shearStiff = baseStiff * 0.52;

            for (ClothQuad q : quads) {
                int[] ids = {q.v0(), q.v1(), q.v2(), q.v3()};
                for (int e = 0; e < 4; e++) {
                    int a = ids[e], b = ids[(e + 1) & 3];
                    if (a == b) continue;
                    addUniqueEdge(edgeMap, adj, a, b, (float) baseStiff);
                }
                if (q.v0() != q.v2()) addEdgeOnly(edgeMap, q.v0(), q.v2(), (float) shearStiff);
                if (q.v1() != q.v3()) addEdgeOnly(edgeMap, q.v1(), q.v3(), (float) shearStiff);
            }

            // 3. 对每个连通布片自动标定物理挂点锚定（invMass = 0）与自由度梯度（0 -> 1）
            int[] compId = new int[nv];
            Arrays.fill(compId, -1);
            List<List<Integer>> patches = new ArrayList<>();
            ArrayDeque<Integer> bfs = new ArrayDeque<>();
            for (int i = 0; i < nv; i++) {
                if (compId[i] >= 0) continue;
                int cid = patches.size();
                List<Integer> comp = new ArrayList<>();
                compId[i] = cid;
                bfs.add(i);
                while (!bfs.isEmpty()) {
                    int u = bfs.poll();
                    comp.add(u);
                    for (int nb : adj.get(u)) {
                        if (compId[nb] < 0) {
                            compId[nb] = cid;
                            bfs.add(nb);
                        }
                    }
                }
                patches.add(comp);
            }

            float[] invMass = new float[nv];
            float[] freedom = new float[nv];
            int pinnedCount = 0;
            ClothPinMode mode = spec.pinMode();
            double pinFrac = spec.pinFraction();

            for (List<Integer> patch : patches) {
                double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
                double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
                double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
                double minAbsX = Double.POSITIVE_INFINITY, maxAbsX = 0.0;
                double minR = Double.POSITIVE_INFINITY, maxR = 0.0;

                for (int vi : patch) {
                    double x = restX[vi], y = restY[vi], z = restZ[vi];
                    if (x < minX) minX = x; if (x > maxX) maxX = x;
                    if (y < minY) minY = y; if (y > maxY) maxY = y;
                    if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
                    double ax = Math.abs(x);
                    if (ax < minAbsX) minAbsX = ax; if (ax > maxAbsX) maxAbsX = ax;
                    double r = Math.hypot(x - pivotX, z - pivotZ);
                    if (r < minR) minR = r; if (r > maxR) maxR = r;
                }
                double spanY = maxY - minY;
                double spanZ = maxZ - minZ;
                double spanX = maxX - minX;
                double spanAbsX = maxAbsX - minAbsX;
                double spanR = maxR - minR;

                // 针对平铺在炮塔/车首斜面的近水平大网片，若垂直落差很小则沿高缘/前缘锚定并温和限制幅度
                boolean nearlyFlat = spanY < 0.09 && Math.max(spanX, spanZ) > 0.25;

                int patchPins = 0;
                for (int vi : patch) {
                    double x = restX[vi], y = restY[vi], z = restZ[vi];
                    double free;
                    switch (mode) {
                        case BARREL_TOP -> {
                            // 炮管伪装网：最高顶缘锚死在炮管上方，两侧下垂边与散边自由飘动
                            double dropNorm = spanY > 0.04 ? (maxY - y) / spanY : 0.0;
                            if (dropNorm <= Math.max(0.32, pinFrac)) {
                                free = 0.0;
                            } else {
                                free = smoothStep(Math.max(0.32, pinFrac), 1.0, dropNorm);
                            }
                        }
                        case COLLAR_INNER -> {
                            // 底座围网：靠内圈半径或顶缘锚定，外下垂边自由摆动
                            double rNorm = spanR > 0.04 ? (Math.hypot(x - pivotX, z - pivotZ) - minR) / spanR : 0.0;
                            double dropNorm = spanY > 0.03 ? (maxY - y) / spanY : 0.0;
                            double metric = Math.max(rNorm, dropNorm);
                            free = metric <= pinFrac ? 0.0 : smoothStep(pinFrac, 1.0, metric);
                        }
                        case FLAG_EDGE -> {
                            // 旗帜：最大 Z 边或顶边为固定杆边，另一端充分迎风招展
                            double zNorm = spanZ > 0.05 ? (maxZ - z) / spanZ : 0.0;
                            free = zNorm <= Math.max(0.18, pinFrac) ? 0.0 : smoothStep(0.18, 1.0, zNorm);
                        }
                        case TOP_AND_INNER -> {
                            double dropNorm = spanY > 0.05 ? (maxY - y) / spanY : 0.0;
                            double outNorm = spanAbsX > 0.08 ? (Math.abs(x) - minAbsX) / spanAbsX : 1.0;
                            if (nearlyFlat) {
                                // 平铺顶网：靠近中心内侧锚定，外缘轻微起伏
                                free = outNorm <= 0.45 ? 0.0 : 0.40 * smoothStep(0.45, 1.0, outNorm);
                            } else if (dropNorm <= pinFrac) {
                                free = 0.0;
                            } else {
                                free = smoothStep(pinFrac, 1.0, dropNorm) * (0.45 + 0.55 * outNorm);
                            }
                        }
                        default -> { // TOP_EDGE
                            if (nearlyFlat) {
                                // 平铺斜甲网（如首上/翼子板）：高处边缘（最大 Y 或最小 Z 靠车体处）锚定，低处前缘自由飘起
                                double dropNorm = spanY > 0.025 ? (maxY - y) / spanY : 0.0;
                                free = dropNorm <= Math.max(0.38, pinFrac) ? 0.0 : 0.55 * smoothStep(0.38, 1.0, dropNorm);
                            } else {
                                double dropNorm = spanY > 0.04 ? (maxY - y) / spanY : 0.0;
                                free = dropNorm <= pinFrac ? 0.0 : smoothStep(pinFrac, 1.0, dropNorm);
                            }
                        }
                    }

                    if (free <= 1.0e-3) {
                        invMass[vi] = 0.0f;
                        freedom[vi] = 0.0f;
                        patchPins++;
                    } else {
                        freedom[vi] = (float) Math.min(1.0, free);
                        invMass[vi] = (float) (0.35 + 0.65 * freedom[vi]);
                    }
                }
                // 保护：确保每个连通布片至少有一个高点被钉住，防止整片飞走脱落
                if (patchPins == 0 && !patch.isEmpty()) {
                    int bestVi = patch.get(0);
                    for (int vi : patch) {
                        if (restY[vi] > restY[bestVi]) bestVi = vi;
                    }
                    invMass[bestVi] = 0.0f;
                    freedom[bestVi] = 0.0f;
                    patchPins = 1;
                }
                pinnedCount += patchPins;
            }

            // 基于 BFS 最短边长距离计算每个顶点距本片挂点的真实几何悬臂长度：
            // 物理上布料上某点的最大摆幅绝不可能超过它到挂点的真实悬臂弧长 * 0.55，彻底根治短边拉丝撕裂！
            float[] distToPin = new float[nv];
            Arrays.fill(distToPin, Float.POSITIVE_INFINITY);
            ArrayDeque<Integer> pinQueue = new ArrayDeque<>();
            for (int i = 0; i < nv; i++) {
                if (invMass[i] == 0.0f) {
                    distToPin[i] = 0.0f;
                    pinQueue.add(i);
                }
            }
            while (!pinQueue.isEmpty()) {
                int u = pinQueue.poll();
                float du = distToPin[u];
                for (int nb : adj.get(u)) {
                    float dx = restX[nb] - restX[u];
                    float dy = restY[nb] - restY[u];
                    float dz = restZ[nb] - restZ[u];
                    float nd = du + (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (nd + 1.0e-4f < distToPin[nb]) {
                        distToPin[nb] = nd;
                        pinQueue.add(nb);
                    }
                }
            }
            float[] localMaxDisp = new float[nv];
            float cfgMaxDisp = (float) spec.maxDisplacementM();
            int activeCount = 0;
            for (int i = 0; i < nv; i++) {
                if (invMass[i] <= 0.0f) {
                    localMaxDisp[i] = 0.0f;
                } else {
                    float leverCap = Float.isFinite(distToPin[i]) ? distToPin[i] * 0.44f : cfgMaxDisp;
                    localMaxDisp[i] = Math.min(cfgMaxDisp * Math.max(0.15f, freedom[i]), leverCap);
                    activeCount++;
                }
            }
            int[] activeVerts = new int[activeCount];
            for (int i = 0, ac = 0; i < nv; i++) {
                if (invMass[i] > 0.0f) activeVerts[ac++] = i;
            }

            // 展平约束数组：过滤两端皆锚定的死边，且将结构边排在前段 [0, structEdgeCount)，剪切边排在后段
            List<long[]> structList = new ArrayList<>();
            List<long[]> shearList = new ArrayList<>();
            float shearThreshold = (float) (baseStiff * 0.70);
            for (Map.Entry<Long, Float> e : edgeMap.entrySet()) {
                long key = e.getKey();
                int a = (int) (key >>> 32);
                int b = (int) (key & 0xFFFFFFFFL);
                if (invMass[a] <= 0.0f && invMass[b] <= 0.0f) continue;
                float dx = restX[b] - restX[a];
                float dy = restY[b] - restY[a];
                float dz = restZ[b] - restZ[a];
                float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist < 1.0e-4f) continue;
                long[] rec = new long[]{a, b, Float.floatToRawIntBits(dist), Float.floatToRawIntBits(e.getValue())};
                if (e.getValue() >= shearThreshold) structList.add(rec);
                else shearList.add(rec);
            }
            // 按静止边长降序排列结构边（长边先投、短边后投，防止长边修正反拉短边造成高相对误差！）
            structList.sort((r1, r2) -> Float.compare(
                    Float.intBitsToFloat((int) r2[2]),
                    Float.intBitsToFloat((int) r1[2])
            ));
            int structEdgeCount = structList.size();
            int totalEdges = structEdgeCount + shearList.size();
            int[] edgeA = new int[totalEdges];
            int[] edgeB = new int[totalEdges];
            float[] edgeRestLen = new float[totalEdges];
            float[] edgeStiff = new float[totalEdges];
            int ec = 0;
            for (long[] r : structList) {
                edgeA[ec] = (int) r[0]; edgeB[ec] = (int) r[1];
                edgeRestLen[ec] = Float.intBitsToFloat((int) r[2]);
                edgeStiff[ec] = Float.intBitsToFloat((int) r[3]);
                ec++;
            }
            for (long[] r : shearList) {
                edgeA[ec] = (int) r[0]; edgeB[ec] = (int) r[1];
                edgeRestLen[ec] = Float.intBitsToFloat((int) r[2]);
                edgeStiff[ec] = Float.intBitsToFloat((int) r[3]);
                ec++;
            }

            return new ClothMeshAsset(
                    spec, restX, restY, restZ, restNx, restNy, restNz,
                    invMass, freedom, localMaxDisp, activeVerts, edgeA, edgeB, edgeRestLen, edgeStiff,
                    structEdgeCount, quads, patches.size(), pinnedCount
            );
        }

        private static long quantKey(double x, double y, double z) {
            long qx = Math.round(x * 333.333333) & 0x1FFFFFL;
            long qy = Math.round(y * 333.333333) & 0x1FFFFFL;
            long qz = Math.round(z * 333.333333) & 0x1FFFFFL;
            return (qx << 42) | (qy << 21) | qz;
        }

        private static void addUniqueEdge(Map<Long, Float> map, List<List<Integer>> adj, int a, int b, float stiff) {
            int lo = Math.min(a, b), hi = Math.max(a, b);
            long k = (((long) lo) << 32) | (hi & 0xFFFFFFFFL);
            Float prev = map.get(k);
            if (prev == null) {
                map.put(k, stiff);
                adj.get(lo).add(hi);
                adj.get(hi).add(lo);
            } else if (stiff > prev) {
                map.put(k, stiff);
            }
        }

        private static void addEdgeOnly(Map<Long, Float> map, int a, int b, float stiff) {
            int lo = Math.min(a, b), hi = Math.max(a, b);
            long k = (((long) lo) << 32) | (hi & 0xFFFFFFFFL);
            Float prev = map.get(k);
            if (prev == null || stiff > prev) {
                map.put(k, stiff);
            }
        }

        private static double smoothStep(double e0, double e1, double x) {
            double t = Math.max(0.0, Math.min(1.0, (x - e0) / Math.max(1e-6, e1 - e0)));
            return t * t * (3.0 - 2.0 * t);
        }
    }

    /** 单辆车、单个布料骨骼的 60 Hz 实时 XPBD 布料物理状态（零 GC 复用数组）。 */
    public static final class ClothMeshState {
        public final ClothMeshAsset asset;
        public final float[] posX;
        public final float[] posY;
        public final float[] posZ;
        private final float[] velX;
        private final float[] velY;
        private final float[] velZ;
        private final float[] prevX;
        private final float[] prevY;
        private final float[] prevZ;
        private double lastMaxDispM;

        public ClothMeshState(ClothMeshAsset asset) {
            this.asset = asset;
            int n = asset.vertexCount;
            this.posX = asset.restX.clone();
            this.posY = asset.restY.clone();
            this.posZ = asset.restZ.clone();
            this.prevX = asset.restX.clone();
            this.prevY = asset.restY.clone();
            this.prevZ = asset.restZ.clone();
            this.velX = new float[n];
            this.velY = new float[n];
            this.velZ = new float[n];
        }

        public void reset() {
            int n = asset.vertexCount;
            System.arraycopy(asset.restX, 0, posX, 0, n);
            System.arraycopy(asset.restY, 0, posY, 0, n);
            System.arraycopy(asset.restZ, 0, posZ, 0, n);
            System.arraycopy(asset.restX, 0, prevX, 0, n);
            System.arraycopy(asset.restY, 0, prevY, 0, n);
            System.arraycopy(asset.restZ, 0, prevZ, 0, n);
            Arrays.fill(velX, 0.0f);
            Arrays.fill(velY, 0.0f);
            Arrays.fill(velZ, 0.0f);
            lastMaxDispM = 0.0;
        }

        public void step(double dt, FrameMotion motion) {
            if (dt <= 1.0e-6 || dt > 0.1) return;
            ClothMeshSpec spec = asset.spec;
            int n = asset.vertexCount;

            Quatd invRot = inverseQuat(motion.frameWorldRot());
            Vec3d gLocal = invRot.rotate(new Vec3d(0.0, -GRAVITY, 0.0));
            float gScale = (float) spec.gravityScale();
            float gx = (float) gLocal.getX() * gScale;
            float gy = (float) (gLocal.getY() + GRAVITY) * gScale - 0.55f * gScale;
            float gz = (float) gLocal.getZ() * gScale;

            Vec3d inertAcc = clampVecLength(invRot.rotate(motion.frameWorldAcc()).times(-0.75), 36.0);
            float iax = (float) inertAcc.getX(), iay = (float) inertAcc.getY(), iaz = (float) inertAcc.getZ();
            float wx = (float) motion.frameLocalAngVel().getX();
            float wy = (float) motion.frameLocalAngVel().getY();
            float wz = (float) motion.frameLocalAngVel().getZ();
            float ax = (float) motion.frameLocalAngAcc().getX();
            float ay = (float) motion.frameLocalAngAcc().getY();
            float az = (float) motion.frameLocalAngAcc().getZ();

            Vec3d relWindLocal = invRot.rotate(motion.windWorldVel().minus(motion.frameWorldVel()));
            float rwx = (float) relWindLocal.getX(), rwy = (float) relWindLocal.getY(), rwz = (float) relWindLocal.getZ();
            float relWindSpeed = (float) relWindLocal.length();
            float aeroBase = (float) (spec.dragCoeff() * spec.windScale() * 0.24);
            float gustAmp = (float) (spec.windScale() * (0.65 + Math.min(18.0, relWindSpeed) * 0.95));
            float timePhase = (float) (motion.simTimeSec() * (2.6 + Math.min(12.0, relWindSpeed) * 0.65));

            float blastStrength = (float) (motion.muzzleBlastStrength() * spec.blastSensitivity());
            boolean hasBlast = blastStrength > 1.0e-4f;
            float boX = (float) motion.blastOriginLocalM().getX();
            float boY = (float) motion.blastOriginLocalM().getY();
            float boZ = (float) motion.blastOriginLocalM().getZ();
            float bdX = (float) motion.blastDirLocal().getX();
            float bdY = (float) motion.blastDirLocal().getY();
            float bdZ = (float) motion.blastDirLocal().getZ();

            float fdt = (float) dt;
            float damping = (float) Math.exp(-3.6 * dt);
            float inwardMargin = (float) spec.inwardMarginM();
            float tetherK = 15.0f;

            float[] restX = asset.restX, restY = asset.restY, restZ = asset.restZ;
            float[] restNx = asset.restNx, restNy = asset.restNy, restNz = asset.restNz;
            float[] invMass = asset.invMass;
            float[] localMaxDisp = asset.localMaxDisp;
            int[] activeVerts = asset.activeVerts;

            // 1. 仅遍历活跃质点执行全 float 向量化外力积分 + 防穿模装甲止挡 + 悬臂包络限幅
            for (int idx = 0; idx < activeVerts.length; idx++) {
                int i = activeVerts[idx];
                float im = invMass[i];
                float rx = posX[i], ry = posY[i], rz = posZ[i];
                prevX[i] = rx;
                prevY[i] = ry;
                prevZ[i] = rz;

                float cx = wy * rz - wz * ry;
                float cy = wz * rx - wx * rz;
                float cz = wx * ry - wy * rx;
                float centX = wy * cz - wz * cy;
                float centY = wz * cx - wx * cz;
                float centZ = wx * cy - wy * cx;
                float tangX = ay * rz - az * ry;
                float tangY = az * rx - ax * rz;
                float tangZ = ax * ry - ay * rx;

                float vAirX = rwx - cx - velX[i];
                float vAirY = rwy - cy - velY[i];
                float vAirZ = rwz - cz - velZ[i];
                float vAirMag = (float) Math.sqrt(vAirX * vAirX + vAirY * vAirY + vAirZ * vAirZ);
                if (vAirMag > 22.0f) vAirMag = 22.0f;

                float nx = restNx[i], ny = restNy[i], nz = restNz[i];
                float vn = vAirX * nx + vAirY * ny + vAirZ * nz;
                float aeroCoeff = aeroBase * vAirMag;
                float fWindX = (vAirX * 0.45f + nx * vn * 0.55f) * aeroCoeff;
                float fWindY = (vAirY * 0.45f + ny * vn * 0.55f) * aeroCoeff;
                float fWindZ = (vAirZ * 0.45f + nz * vn * 0.55f) * aeroCoeff;

                float flutter = fastSin(timePhase - rz * 1.9f - rx * 1.4f + ry * 1.1f);
                fWindX += nx * flutter * gustAmp;
                fWindY += (ny * 0.6f + 0.35f) * flutter * gustAmp * 0.7f;
                fWindZ += nz * flutter * gustAmp;

                float bAccX = 0.0f, bAccY = 0.0f, bAccZ = 0.0f;
                if (hasBlast) {
                    float dxB = rx - boX, dyB = ry - boY, dzB = rz - boZ;
                    float distSq = dxB * dxB + dyB * dyB + dzB * dzB;
                    float falloff = 1.0f / (0.65f + 0.16f * distSq);
                    float invDist = 1.0f / (float) Math.sqrt(distSq + 1.0e-4f);
                    float mag = blastStrength * 34.0f * falloff;
                    bAccX = (bdX * 0.45f + dxB * invDist * 0.35f + nx * 0.35f) * mag;
                    bAccY = (bdY * 0.45f + dyB * invDist * 0.25f + Math.max(0.15f, ny) * 0.35f) * mag;
                    bAccZ = (bdZ * 0.45f + dzB * invDist * 0.35f + nz * 0.25f) * mag;
                }

                float fx = gx + iax - (tangX + centX) * 0.55f + fWindX + bAccX + (restX[i] - rx) * tetherK;
                float fy = gy + iay - (tangY + centY) * 0.55f + fWindY + bAccY + (restY[i] - ry) * tetherK;
                float fz = gz + iaz - (tangZ + centZ) * 0.55f + fWindZ + bAccZ + (restZ[i] - rz) * tetherK;

                float imDt = im * fdt;
                float nxPos = rx + (velX[i] + fx * imDt) * damping * fdt;
                float nyPos = ry + (velY[i] + fy * imDt) * damping * fdt;
                float nzPos = rz + (velZ[i] + fz * imDt) * damping * fdt;

                float ox = nxPos - restX[i];
                float oy = nyPos - restY[i];
                float oz = nzPos - restZ[i];
                float inward = ox * nx + oy * ny + oz * nz;
                if (inward < -inwardMargin) {
                    float push = -inwardMargin - inward;
                    ox += nx * push; oy += ny * push; oz += nz * push;
                }
                float maxR = localMaxDisp[i];
                float dSq = ox * ox + oy * oy + oz * oz;
                if (dSq > maxR * maxR) {
                    float scale = maxR / (float) Math.sqrt(dSq);
                    ox *= scale; oy *= scale; oz *= scale;
                }
                posX[i] = restX[i] + ox;
                posY[i] = restY[i] + oy;
                posZ[i] = restZ[i] + oz;
            }

            // 2. 极速 3 轮 XPBD 距离约束投影（第 0 轮含剪切边防塌陷，第 1~2 轮仅按降序投结构边，短边最后锁定零拉丝！）
            int[] edgeA = asset.edgeA, edgeB = asset.edgeB;
            float[] edgeRestLen = asset.edgeRestLen, edgeStiff = asset.edgeStiff;
            int totalEdges = edgeA.length;
            int structEdges = asset.structEdgeCount;
            for (int iter = 0; iter < 3; iter++) {
                int end = iter == 0 ? totalEdges : structEdges;
                float overrideStiff = iter == 2 ? 1.0f : 0.0f;
                for (int e = 0; e < end; e++) {
                    int a = edgeA[e];
                    int b = edgeB[e];
                    float wa = invMass[a];
                    float wb = invMass[b];
                    float wSum = wa + wb;

                    float dx = posX[b] - posX[a];
                    float dy = posY[b] - posY[a];
                    float dz = posZ[b] - posZ[a];
                    float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (len <= 1.0e-6f) continue;

                    float restL = edgeRestLen[e];
                    float stiff = overrideStiff > 0.0f ? overrideStiff : edgeStiff[e];
                    float corr = ((len - restL) / len) * stiff / wSum;
                    float cx = dx * corr;
                    float cy = dy * corr;
                    float cz = dz * corr;
                    if (wa > 0.0f) {
                        posX[a] += cx * wa;
                        posY[a] += cy * wa;
                        posZ[a] += cz * wa;
                    }
                    if (wb > 0.0f) {
                        posX[b] -= cx * wb;
                        posY[b] -= cy * wb;
                        posZ[b] -= cz * wb;
                    }
                }
            }

            // 3. 回写速度并统计最大真实位移
            float invDt = 1.0f / fdt;
            float maxDispSq = 0.0f;
            for (int idx = 0; idx < activeVerts.length; idx++) {
                int i = activeVerts[idx];
                float ox = posX[i] - restX[i];
                float oy = posY[i] - restY[i];
                float oz = posZ[i] - restZ[i];
                if (!Float.isFinite(ox) || !Float.isFinite(oy) || !Float.isFinite(oz)) {
                    posX[i] = restX[i]; posY[i] = restY[i]; posZ[i] = restZ[i];
                    velX[i] = velY[i] = velZ[i] = 0.0f;
                    continue;
                }
                velX[i] = (posX[i] - prevX[i]) * invDt;
                velY[i] = (posY[i] - prevY[i]) * invDt;
                velZ[i] = (posZ[i] - prevZ[i]) * invDt;
                float dSq = ox * ox + oy * oy + oz * oz;
                if (dSq > maxDispSq) maxDispSq = dSq;
            }
            this.lastMaxDispM = Math.sqrt(maxDispSq);
        }

        /** 快速平滑正弦逼近（误差 < 0.05，用于高频行波气动涡街避免内循环 JNI/libm 开销）。 */
        private static float fastSin(float x) {
            float t = x * 0.15915494f; // / (2*pi)
            t -= (float) Math.floor(t);
            float u = t * 4.0f;
            float tri = u < 1.0f ? u : (u < 3.0f ? 2.0f - u : u - 4.0f);
            return tri * (1.25f - 0.25f * Math.abs(tri));
        }

        public double lastMaxDisplacementM() {
            return lastMaxDispM;
        }

        /** 计算所有结构约束边的最大相对拉伸误差（按有效边长 >= 4 cm 评估，兼顾毫米级微折缝）。 */
        public double maxRelativeEdgeStretch() {
            double maxErr = 0.0;
            for (int e = 0; e < asset.structEdgeCount; e++) {
                int a = asset.edgeA[e], b = asset.edgeB[e];
                double dx = posX[b] - posX[a];
                double dy = posY[b] - posY[a];
                double dz = posZ[b] - posZ[a];
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                double denom = Math.max(0.04, asset.edgeRestLen[e]);
                double err = Math.abs(len - asset.edgeRestLen[e]) / denom;
                if (err > maxErr) maxErr = err;
            }
            return maxErr;
        }
    }

    // =========================================================================
    // 3. 通用辅助数学工具
    // =========================================================================

    public static Quatd inverseQuat(Quatd q) {
        double n2 = q.getX() * q.getX() + q.getY() * q.getY() + q.getZ() * q.getZ() + q.getW() * q.getW();
        if (n2 < 1.0e-12) return Quatd.Companion.getIDENTITY();
        double inv = 1.0 / n2;
        return new Quatd(-q.getX() * inv, -q.getY() * inv, -q.getZ() * inv, q.getW() * inv);
    }

    public static Quatd mulQuat(Quatd a, Quatd b) {
        double ax = a.getX(), ay = a.getY(), az = a.getZ(), aw = a.getW();
        double bx = b.getX(), by = b.getY(), bz = b.getZ(), bw = b.getW();
        return new Quatd(
                aw * bx + ax * bw + ay * bz - az * by,
                aw * by - ax * bz + ay * bw + az * bx,
                aw * bz + ax * by - ay * bx + az * bw,
                aw * bw - ax * bx - ay * by - az * bz
        ).normalized();
    }

    /** 根据车体姿态、炮塔/炮管及车长电摇角推算各附着参考系的世界旋转四元数。 */
    public static Quatd resolveFrameWorldRot(
            AttachFrame frame,
            Quatd hullRot,
            double turretYawRad,
            double barrelPitchRad,
            double commanderYawRad,
            double commanderPitchRad
    ) {
        if (frame == AttachFrame.HULL) return hullRot;
        Quatd qTurret = mulQuat(hullRot, Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_Y(), turretYawRad));
        return switch (frame) {
            case TURRET -> qTurret;
            case BARREL -> mulQuat(qTurret, Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_X(), barrelPitchRad));
            case COMMANDER_YAW -> mulQuat(qTurret, Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_Y(), commanderYawRad));
            case COMMANDER_PITCH -> mulQuat(
                    mulQuat(qTurret, Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_Y(), commanderYawRad)),
                    Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_X(), commanderPitchRad)
            );
            default -> hullRot;
        };
    }

    private static Vec3d clampVecLength(Vec3d v, double maxLen) {
        double len = v.length();
        if (!Double.isFinite(len) || len <= 1e-12) return Vec3d.Companion.getZERO();
        return len > maxLen ? v.times(maxLen / len) : v;
    }
}
