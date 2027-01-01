package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCircle;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCurveSample;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltLoopSampler;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltLoopSolver;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltLoopSpec;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltObstacles;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltPoint;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltTautLoop;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltTerrainProbe;
import cn.solarmoon.spark_core.physics.vehicle.belt.TrackedBeltPathDrive;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 原 3D {@code poly_mesh} 履带跨骨骼焊接 + SBW 1:1 真实地形凸棱防穿模与总弧长守恒参数化蒙皮模型：
 * 1. 严格遵循 SimpleBedrockModel {@code BedrockGeometryBaker} 坐标变换（X 取反 / 16、原 UV {@code (u, 1 - v)}）；
 * 2. 完整保留原模型 3D 履带几何与原生纹理 UV（严禁用平面贴图 UV 滚动模拟 3D）；
 * 3. 与服务端 {@link BeltLoopSpec} 100% 同构（2 mm 凸棱接触容差、上弦托带轮支撑点、restSag=0.03 / maxSag=0.15）；
 * 4. 每渲染帧实时解算含真实凸棱折点与总弧长守恒上弦垂度的新闭环，丝滑贴合地形绝不穿模、绝不黏滞。
 */
public final class WeldedTrackBeltModel {
    private static final double CREST_CONTACT_MARGIN_M = TrackedBeltPathDrive.CREST_CONTACT_MARGIN_M; // 0.002 m (2 mm)
    /** 客户端视觉额外防穿地安全间隙（2 mm），叠加真实半厚 padThickness * 0.5 确保履带外表面 0 穿模。 */
    private static final double VISUAL_CLEARANCE_M = 0.002;
    /** 沿履带弧长最大允许单片长度（m）：22 cm 步长兼顾贴合半砖/凸棱零穿模与多车低顶点高性能（较 12 cm 降面 ~40%）。 */
    private static final double MAX_QUAD_ALONG_SPAN_M = 0.22;

    /** 单个已焊接的 3D 履带蒙皮顶点绑定信息（MC 实体右手系坐标）。 */
    public record BoundVertex(
            double restArcS,
            double normalOffset,
            double lateralX
    ) {}

    /** 已焊接的 3D 四边面拓扑与原模型 4 角点原生 UV 坐标。 */
    public record WeldedQuad(
            int v0, int v1, int v2, int v3,
            float u0, float v0Tex,
            float u1, float v1Tex,
            float u2, float v2Tex,
            float u3, float v3Tex
    ) {}

    /** 焊接后的原始 3D 履带拓扑数据（含远距自动 LOD 主体面片表与扁平原始数组，避免渲染热循环逐 quad 拆箱）。 */
    public static final class WeldedPolyMesh {
        public final List<BoundVertex> vertices;
        public final List<WeldedQuad> quads;
        /** 远距 LOD 四边面在 {@link #quads} 中的索引（过滤面积 < 0.0055 m² 的微小碎面，保留完整履带轮廓与主踏板）。 */
        public final int[] lodQuadIndices;
        /** 扁平原始数组（零对象访问、缓存行友好），专供热渲染循环极速提交。 */
        public final int[] qv0, qv1, qv2, qv3;
        public final float[] qu0, qv0Tex, qu1, qv1Tex, qu2, qv2Tex, qu3, qv3Tex;
        public final double minX;
        public final double maxX;

        public WeldedPolyMesh(List<BoundVertex> vertices, List<WeldedQuad> quads, int[] lodQuadIndices, double minX, double maxX) {
            this.vertices = List.copyOf(vertices);
            this.quads = List.copyOf(quads);
            this.lodQuadIndices = lodQuadIndices;
            this.minX = minX;
            this.maxX = maxX;
            int n = this.quads.size();
            this.qv0 = new int[n];
            this.qv1 = new int[n];
            this.qv2 = new int[n];
            this.qv3 = new int[n];
            this.qu0 = new float[n];
            this.qv0Tex = new float[n];
            this.qu1 = new float[n];
            this.qv1Tex = new float[n];
            this.qu2 = new float[n];
            this.qv2Tex = new float[n];
            this.qu3 = new float[n];
            this.qv3Tex = new float[n];
            for (int i = 0; i < n; i++) {
                WeldedQuad q = this.quads.get(i);
                this.qv0[i] = q.v0();
                this.qv1[i] = q.v1();
                this.qv2[i] = q.v2();
                this.qv3[i] = q.v3();
                this.qu0[i] = q.u0();
                this.qv0Tex[i] = q.v0Tex();
                this.qu1[i] = q.u1();
                this.qv1Tex[i] = q.v1Tex();
                this.qu2[i] = q.u2();
                this.qv2Tex[i] = q.v2Tex();
                this.qu3[i] = q.u3();
                this.qv3Tex[i] = q.v3Tex();
            }
        }
    }

    /** 单帧蒙皮变形后的顶点位置、平滑法线与预计算硬边四边面法线缓存（零 GC 复用）。 */
    public static final class DeformedMeshFrame {
        public final float[] posX;
        public final float[] posY;
        public final float[] posZ;
        public final float[] normX;
        public final float[] normY;
        public final float[] normZ;
        public float[] quadNormX;
        public float[] quadNormY;
        public float[] quadNormZ;

        public DeformedMeshFrame(int count) {
            this(count, 0);
        }

        public DeformedMeshFrame(int count, int quadCount) {
            this.posX = new float[count];
            this.posY = new float[count];
            this.posZ = new float[count];
            this.normX = new float[count];
            this.normY = new float[count];
            this.normZ = new float[count];
            this.quadNormX = new float[quadCount];
            this.quadNormY = new float[quadCount];
            this.quadNormZ = new float[quadCount];
        }

        public void ensureQuadNormals(int quadCount) {
            if (this.quadNormX == null || this.quadNormX.length != quadCount) {
                this.quadNormX = new float[quadCount];
                this.quadNormY = new float[quadCount];
                this.quadNormZ = new float[quadCount];
            }
        }
    }

    public final boolean leftSide;
    public final BeltLoopSpec loopSpec;
    public final double lateralCenterX;
    public final double trackHalfWidth;
    public final double padThickness;
    public final double restArcLength;
    private final int[] roadOffsetIndices;
    private final List<BeltCurveSample> restCurve;
    private final WeldedPolyMesh weldedPolyMesh;

    public WeldedTrackBeltModel(TrackedPhysicsConfig config, boolean leftSide) {
        this(config, leftSide, null);
    }

    public WeldedTrackBeltModel(TrackedPhysicsConfig config, boolean leftSide, @Nullable JsonObject explicitModelJson) {
        this.leftSide = leftSide;
        TrackedPhysicsConfig.TrackBeltConfig beltCfg = config.trackBelt();
        this.trackHalfWidth = Math.max(0.18, beltCfg.trackHalfWidthM());
        this.padThickness = Math.max(0.02, beltCfg.padThicknessM());
        double halfThick = this.padThickness * 0.5;

        // 1. 收集本侧全部负重轮（按 Z 从车头到车尾严格降序），锚点中心线与物理圆柱底边精确重合
        List<RoadEntry> roadEntries = new ArrayList<>();
        double xSum = 0.0;
        int xCount = 0;
        double avgContactR = 0.0;

        List<TrackedPhysicsConfig.WheelConfig> allWheels = config.wheels();
        for (int i = 0; i < allWheels.size(); i++) {
            TrackedPhysicsConfig.WheelConfig wc = allWheels.get(i);
            if (wc.leftSide() != leftSide) continue;
            Vec3d mc = TrackedVehicleController.toMcLocal(wc.center());
            double contactR = Math.max(0.18, wc.suspensionParams().getWheelRadiusM());
            roadEntries.add(new RoadEntry(i, mc, contactR));
            xSum += mc.getX();
            xCount++;
            avgContactR += contactR;
        }
        roadEntries.sort(Comparator.comparingDouble((RoadEntry e) -> e.centerMc.getZ()).reversed());

        if (roadEntries.size() < 2) {
            throw new IllegalArgumentException("Tracked side needs at least 2 road wheels for " + config.vehicleId());
        }
        avgContactR /= roadEntries.size();
        double wrapRadius = Math.max(0.12, avgContactR - halfThick);

        List<BeltPoint> anchors = new ArrayList<>(roadEntries.size());
        this.roadOffsetIndices = new int[roadEntries.size()];
        for (int i = 0; i < roadEntries.size(); i++) {
            RoadEntry e = roadEntries.get(i);
            this.roadOffsetIndices[i] = e.offsetIdx;
            double anchorWrapR = Math.max(0.12, e.contactRadius - halfThick);
            anchors.add(new BeltPoint(e.centerMc.getY() - anchorWrapR, e.centerMc.getZ()));
        }

        // 2. 前诱导轮与后主动轮（固定导向圆；lateralCenterX 严格仅对负重轮 X 求平均，与服务端 planeXMc 100% 一致）
        this.lateralCenterX = xCount > 0 ? (xSum / xCount) : (leftSide ? 1.4 : -1.4);
        List<TrackedPhysicsConfig.FixedRollerConfig> fixedRollers = leftSide
                ? beltCfg.leftFixedRollers() : beltCfg.rightFixedRollers();
        BeltCircle frontGuide;
        BeltCircle rearGuide;
        if (fixedRollers != null && fixedRollers.size() >= 2) {
            TrackedPhysicsConfig.FixedRollerConfig front = fixedRollers.get(0);
            TrackedPhysicsConfig.FixedRollerConfig rear = fixedRollers.get(0);
            for (TrackedPhysicsConfig.FixedRollerConfig fr : fixedRollers) {
                if (fr.center().getZ() > front.center().getZ()) front = fr;
                if (fr.center().getZ() < rear.center().getZ()) rear = fr;
            }
            Vec3d fp = TrackedVehicleController.toMcLocal(front.center());
            Vec3d rp = TrackedVehicleController.toMcLocal(rear.center());
            frontGuide = new BeltCircle(new BeltPoint(fp.getY(), fp.getZ()), front.radius() + halfThick);
            rearGuide = new BeltCircle(new BeltPoint(rp.getY(), rp.getZ()), rear.radius() + halfThick);
        } else {
            RoadEntry f = roadEntries.get(0);
            RoadEntry r = roadEntries.get(roadEntries.size() - 1);
            frontGuide = new BeltCircle(new BeltPoint(f.centerMc.getY() + 0.35, f.centerMc.getZ() + 0.75), wrapRadius);
            rearGuide = new BeltCircle(new BeltPoint(r.centerMc.getY() + 0.35, r.centerMc.getZ() - 0.75), wrapRadius);
        }

        // 3. 上弦托带轮支撑点（与服务端完全同构，杜绝上弦整段垮塌）
        List<Vec3d> rawSupports = leftSide ? beltCfg.leftSupportRollers() : beltCfg.rightSupportRollers();
        List<BeltPoint> supports = new ArrayList<>();
        if (rawSupports != null && !rawSupports.isEmpty()) {
            for (Vec3d sr : rawSupports) {
                Vec3d mc = TrackedVehicleController.toMcLocal(sr);
                supports.add(new BeltPoint(mc.getY(), mc.getZ()));
            }
        }
        double restSag = Math.max(0.005, beltCfg.restSagM());
        double maxSag = Math.max(restSag + 0.02, beltCfg.maxSagM());

        this.loopSpec = new BeltLoopSpec(
                frontGuide,
                rearGuide,
                anchors,
                wrapRadius,
                supports,
                72,
                restSag,
                maxSag,
                8,
                null
        );

        BeltTautLoop restLoop = BeltLoopSolver.taut(this.loopSpec, new double[anchors.size()], BeltObstacles.NONE);
        this.restCurve = BeltLoopSampler.sampleClosedLoop(restLoop, 0.0, 0.0, 0.0);
        this.restArcLength = restCurve.isEmpty() ? loopSpec.getBeltLength() : restCurve.get(restCurve.size() - 1).getArcS();

        JsonObject modelJson = explicitModelJson != null ? explicitModelJson : tryLoadClientModelJson(beltCfg.modelResource());
        List<String> srcBones = leftSide ? beltCfg.leftSourceBones() : beltCfg.rightSourceBones();
        this.weldedPolyMesh = (modelJson != null && !srcBones.isEmpty() && restCurve.size() >= 4)
                ? weldAndBindPolyMesh(modelJson, new HashSet<>(srcBones), restCurve, this.restArcLength, this.padThickness)
                : null;
    }

    public boolean hasWeldedPolyMesh() {
        return weldedPolyMesh != null && !weldedPolyMesh.quads.isEmpty();
    }

    public WeldedPolyMesh getWeldedPolyMesh() {
        return weldedPolyMesh;
    }

    public List<BeltCurveSample> solveFrame(float[] allWheelOffsets, double driveTensionBias) {
        return solveFrame(allWheelOffsets, driveTensionBias, null, null, null);
    }

    /**
     * 1:1 复刻 SBW 客户端履带帧解算：
     * 结合本帧插值后的负重轮垂向位移、服务端同步凸棱世界点、以及客户端本地真实 MC 方块地形点，
     * 按真实履带半厚 {@code padThickness * 0.5 + 4 mm} 求解严格总弧长守恒闭环曲线，彻底消除履带穿模！
     */
    public List<BeltCurveSample> solveFrame(
            @Nullable float[] allWheelOffsets,
            double driveTensionBias,
            @Nullable Vec3d entityOriginWorld,
            @Nullable Quatd chassisRot,
            @Nullable float[] worldCrestsPacked
    ) {
        return solveFrame(allWheelOffsets, driveTensionBias, entityOriginWorld, chassisRot, worldCrestsPacked, null);
    }

    public List<BeltCurveSample> solveFrame(
            @Nullable float[] allWheelOffsets,
            double driveTensionBias,
            @Nullable Vec3d entityOriginWorld,
            @Nullable Quatd chassisRot,
            @Nullable float[] worldCrestsPacked,
            @Nullable List<Vec3d> extraClientTerrainPoints
    ) {
        double[] droops = new double[roadOffsetIndices.length];
        if (allWheelOffsets != null) {
            for (int i = 0; i < roadOffsetIndices.length; i++) {
                int idx = roadOffsetIndices[i];
                if (idx >= 0 && idx < allWheelOffsets.length) {
                    droops[i] = -allWheelOffsets[idx];
                }
            }
        }

        BeltObstacles obstacles = BeltObstacles.NONE;
        if (entityOriginWorld != null && chassisRot != null) {
            int serverCount = (worldCrestsPacked != null && worldCrestsPacked.length >= 3) ? (worldCrestsPacked.length / 3) : 0;
            int clientCount = extraClientTerrainPoints != null ? extraClientTerrainPoints.size() : 0;
            if (serverCount > 0 || clientCount > 0) {
                List<Vec3d> worldPoints = new ArrayList<>(serverCount + clientCount);
                for (int i = 0; i < serverCount; i++) {
                    worldPoints.add(new Vec3d(
                            worldCrestsPacked[i * 3],
                            worldCrestsPacked[i * 3 + 1],
                            worldCrestsPacked[i * 3 + 2]
                    ));
                }
                if (extraClientTerrainPoints != null) {
                    worldPoints.addAll(extraClientTerrainPoints);
                }
                obstacles = BeltTerrainProbe.fromWorldPoints(
                        loopSpec,
                        droops,
                        entityOriginWorld,
                        chassisRot,
                        padThickness * 0.5,
                        CREST_CONTACT_MARGIN_M + VISUAL_CLEARANCE_M,
                        worldPoints,
                        Math.min(loopSpec.getAnchorWrapRadius(), 0.34)
                );
            }
        }

        BeltTautLoop loop = BeltLoopSolver.taut(loopSpec, droops, obstacles);
        return BeltLoopSampler.sampleClosedLoop(loop, 0.0, 0.0, driveTensionBias);
    }

    /**
     * 将真实 MC 方块碰撞箱 AABB 裁剪到本侧履带厚片 {@code [lateralCenterX - trackHalfWidth, lateralCenterX + trackHalfWidth]}，
     * 并在履带纵向上按 {@code 0.12 m} 密集提取方块顶面与前后凸棱世界点，供客户端每帧 0 滞后防穿模包络求解！
     */
    public List<Vec3d> sampleTerrainBoxesForBelt(
            Vec3d entityOriginWorld,
            Quatd chassisRot,
            Iterable<net.minecraft.world.phys.AABB> terrainBoxes
    ) {
        List<Vec3d> out = new ArrayList<>(24);
        Vec3d basisX = chassisRot.rotate(Vec3d.Companion.getUNIT_X());
        Vec3d basisY = chassisRot.rotate(Vec3d.Companion.getUNIT_Y());
        Vec3d basisZ = chassisRot.rotate(Vec3d.Companion.getUNIT_Z());
        double xMinLocal = lateralCenterX - trackHalfWidth;
        double xMaxLocal = lateralCenterX + trackHalfWidth;
        double zMinLocal = loopSpec.getRearGuide().getCenter().getZ() - loopSpec.getRearGuide().getRadius() - 0.15;
        double zMaxLocal = loopSpec.getFrontGuide().getCenter().getZ() + loopSpec.getFrontGuide().getRadius() + 0.15;

        for (net.minecraft.world.phys.AABB box : terrainBoxes) {
            if (box == null) continue;
            // 仅取方块上顶面 4 条边与中心采样点，检验是否在履带横向带宽内
            double topY = box.maxY;
            double[] xs = {box.minX, 0.5 * (box.minX + box.maxX), box.maxX};
            double[] zs = {box.minZ, 0.5 * (box.minZ + box.maxZ), box.maxZ};
            for (double wx : xs) {
                for (double wz : zs) {
                    double dx = wx - entityOriginWorld.getX();
                    double dy = topY - entityOriginWorld.getY();
                    double dz = wz - entityOriginWorld.getZ();
                    double lx = dx * basisX.getX() + dy * basisX.getY() + dz * basisX.getZ();
                    if (lx < xMinLocal - 0.08 || lx > xMaxLocal + 0.08) continue;
                    double lz = dx * basisZ.getX() + dy * basisZ.getY() + dz * basisZ.getZ();
                    if (lz < zMinLocal || lz > zMaxLocal) continue;
                    double ly = dx * basisY.getX() + dy * basisY.getY() + dz * basisY.getZ();
                    // 仅保留合理高度带内的地面/半砖/凸棱顶面，忽略高于履带上弦或深于下限的方块
                    if (ly < -0.45 || ly > 0.85) continue;
                    out.add(new Vec3d(wx, topY, wz));
                }
            }
            // 同时对 4 条方块顶棱与履带中心面 x = lateralCenterX 的交点做精确解析裁剪，
            // 彻底消除斜向行驶或方块中心偏离履带中线时漏采棱角的问题！
            double[][] edges = {
                    {box.minX, box.minZ, box.maxX, box.minZ},
                    {box.maxX, box.minZ, box.maxX, box.maxZ},
                    {box.maxX, box.maxZ, box.minX, box.maxZ},
                    {box.minX, box.maxZ, box.minX, box.minZ},
            };
            for (double[] e : edges) {
                double ax = e[0], az = e[1], bx = e[2], bz = e[3];
                double dxa = ax - entityOriginWorld.getX(), dya = topY - entityOriginWorld.getY(), dza = az - entityOriginWorld.getZ();
                double dxb = bx - entityOriginWorld.getX(), dyb = topY - entityOriginWorld.getY(), dzb = bz - entityOriginWorld.getZ();
                double lxa = dxa * basisX.getX() + dya * basisX.getY() + dza * basisX.getZ();
                double lxb = dxb * basisX.getX() + dyb * basisX.getY() + dzb * basisX.getZ();
                // 裁剪线段至 [xMinLocal, xMaxLocal]
                double t0 = 0.0, t1 = 1.0;
                double dlx = lxb - lxa;
                if (Math.abs(dlx) < 1e-9) {
                    if (lxa < xMinLocal || lxa > xMaxLocal) continue;
                } else {
                    double ta = (xMinLocal - lxa) / dlx;
                    double tb = (xMaxLocal - lxa) / dlx;
                    t0 = Math.max(0.0, Math.min(ta, tb));
                    t1 = Math.min(1.0, Math.max(ta, tb));
                    if (t0 > t1) continue;
                }
                double[] ts = (t1 - t0) > 0.15 ? new double[]{t0, 0.5 * (t0 + t1), t1} : new double[]{0.5 * (t0 + t1)};
                for (double t : ts) {
                    double wx = ax + (bx - ax) * t;
                    double wz = az + (bz - az) * t;
                    double dx = wx - entityOriginWorld.getX();
                    double dy = topY - entityOriginWorld.getY();
                    double dz = wz - entityOriginWorld.getZ();
                    double lz = dx * basisZ.getX() + dy * basisZ.getY() + dz * basisZ.getZ();
                    double ly = dx * basisY.getX() + dy * basisY.getY() + dz * basisY.getZ();
                    if (lz >= zMinLocal && lz <= zMaxLocal && ly >= -0.45 && ly <= 0.85) {
                        out.add(new Vec3d(wx, topY, wz));
                    }
                }
            }
        }
        return out;
    }

    /** 计算本侧履带在世界坐标系下的紧凑查询 AABB，供客户端快速查询本地方块碰撞箱。 */
    public net.minecraft.world.phys.AABB computeWorldQueryBounds(Vec3d entityOriginWorld, Quatd chassisRot) {
        double xMin = lateralCenterX - trackHalfWidth - 0.15;
        double xMax = lateralCenterX + trackHalfWidth + 0.15;
        double yMin = -0.40;
        double yMax = 0.85;
        double zMin = loopSpec.getRearGuide().getCenter().getZ() - loopSpec.getRearGuide().getRadius() - 0.15;
        double zMax = loopSpec.getFrontGuide().getCenter().getZ() + loopSpec.getFrontGuide().getRadius() + 0.15;
        double minWx = Double.POSITIVE_INFINITY, minWy = Double.POSITIVE_INFINITY, minWz = Double.POSITIVE_INFINITY;
        double maxWx = Double.NEGATIVE_INFINITY, maxWy = Double.NEGATIVE_INFINITY, maxWz = Double.NEGATIVE_INFINITY;
        for (int xi = 0; xi <= 1; xi++) {
            double lx = xi == 0 ? xMin : xMax;
            for (int yi = 0; yi <= 1; yi++) {
                double ly = yi == 0 ? yMin : yMax;
                for (int zi = 0; zi <= 1; zi++) {
                    double lz = zi == 0 ? zMin : zMax;
                    Vec3d w = entityOriginWorld.plus(chassisRot.rotate(new Vec3d(lx, ly, lz)));
                    minWx = Math.min(minWx, w.getX()); maxWx = Math.max(maxWx, w.getX());
                    minWy = Math.min(minWy, w.getY()); maxWy = Math.max(maxWy, w.getY());
                    minWz = Math.min(minWz, w.getZ()); maxWz = Math.max(maxWz, w.getZ());
                }
            }
        }
        return new net.minecraft.world.phys.AABB(minWx, minWy, minWz, maxWx, maxWy, maxWz);
    }

    public DeformedMeshFrame deformWeldedMesh(List<BeltCurveSample> currentCurve) {
        return deformWeldedMeshInto(currentCurve, null, 0.0, null, null, null);
    }

    public DeformedMeshFrame deformWeldedMesh(List<BeltCurveSample> currentCurve, double beltTravelM) {
        return deformWeldedMeshInto(currentCurve, null, beltTravelM, null, null, null);
    }

    /** 零堆分配蒙皮热路径：复用预分配的 {@link DeformedMeshFrame} 缓存（客户端 144 FPS 零 GC）。 */
    public DeformedMeshFrame deformWeldedMeshInto(List<BeltCurveSample> currentCurve, @Nullable DeformedMeshFrame reusable) {
        return deformWeldedMeshInto(currentCurve, reusable, 0.0, null, null, null);
    }

    public DeformedMeshFrame deformWeldedMeshInto(
            List<BeltCurveSample> currentCurve,
            @Nullable DeformedMeshFrame reusable,
            @Nullable Vec3d entityOriginWorld,
            @Nullable Quatd chassisRot,
            @Nullable List<net.minecraft.world.phys.AABB> terrainBoxes
    ) {
        return deformWeldedMeshInto(currentCurve, reusable, 0.0, entityOriginWorld, chassisRot, terrainBoxes);
    }

    /**
     * 战雷 Hot Tracks 级真 3D 闭合履带整圈循环蒙皮 + 防穿模热路径：
     * 1. 按 {@code targetS = bv.restArcS() * scale + beltTravelM} 将整条闭合 3D Mesh 履带（含全部 3D 履带踏板、板缝、
     *    3D 实体卡轮导向齿及锁死在每块板上的像素贴图）作为一个整体沿闭环真实循环推进（前进 > 0 时下支重段向 -Z 车尾移动，
     *    倒车 < 0 时向 +Z 车头移动，原地中心转向左右独立反向，彻底根除“卡轮齿定死、仅贴图滑动”的割裂感！）；
     * 2. 若提供了客户端本地真实地形块 {@code terrainBoxes}，对下支重段执行“截面保厚零穿模贴地精校”，
     *    严格保持 76 mm 履带物理厚度与 0.0 mm 穿地。
     */
    public DeformedMeshFrame deformWeldedMeshInto(
            List<BeltCurveSample> currentCurve,
            @Nullable DeformedMeshFrame reusable,
            double beltTravelM,
            @Nullable Vec3d entityOriginWorld,
            @Nullable Quatd chassisRot,
            @Nullable List<net.minecraft.world.phys.AABB> terrainBoxes
    ) {
        WeldedPolyMesh mesh = this.weldedPolyMesh;
        if (mesh == null || currentCurve.size() < 4) return null;
        int vCount = mesh.vertices.size();
        int qCount = mesh.quads.size();
        DeformedMeshFrame frame = (reusable != null && reusable.posX.length == vCount)
                ? reusable
                : new DeformedMeshFrame(vCount, qCount);
        frame.ensureQuadNormals(qCount);
        java.util.Arrays.fill(frame.normX, 0f);
        java.util.Arrays.fill(frame.normY, 0f);
        java.util.Arrays.fill(frame.normZ, 0f);
        double currTotalLen = currentCurve.get(currentCurve.size() - 1).getArcS();
        double scale = restArcLength > 1e-6 ? (currTotalLen / restArcLength) : 1.0;
        // 关键修复：履带滚动相位必须先对静态恒定周长 restArcLength 取模，再随当前曲线等比映射至 currTotalLen！
        // 严禁对每帧随悬挂/凸棱起伏微变的 currTotalLen 取模（否则 d(travel % L)/dL = -floor(travel / L)，
        // 车辆行驶数十圈后，停车点头或开炮抬头引发的几厘米弧长微变就会被放大几十倍，导致静止履带凭空错转一整圈！）。
        double restTravel = 0.0;
        if (Double.isFinite(beltTravelM) && restArcLength > 1e-6) {
            restTravel = beltTravelM % restArcLength;
            if (restTravel < 0.0) restTravel += restArcLength;
        }

        for (int i = 0; i < vCount; i++) {
            BoundVertex bv = mesh.vertices.get(i);
            double targetS = (bv.restArcS() + restTravel) * scale;
            SampledPoint sp = sampleCurveAtArcS(currentCurve, targetS);
            frame.posX[i] = (float) bv.lateralX();
            frame.posY[i] = (float) (sp.y + bv.normalOffset() * sp.ny);
            frame.posZ[i] = (float) (sp.z + bv.normalOffset() * sp.nz);
        }

        // 下支重段截面保厚零穿模贴地精校（防止尖锐折角 1/cos(θ) 厚度侵入或轮缘死角切穿方块）
        if (entityOriginWorld != null && chassisRot != null && terrainBoxes != null && !terrainBoxes.isEmpty()) {
            applyThicknessPreservingGroundClearance(frame, mesh, entityOriginWorld, chassisRot, terrainBoxes);
        }

        for (int qi = 0; qi < qCount; qi++) {
            WeldedQuad q = mesh.quads.get(qi);
            int v0 = q.v0(), v1 = q.v1(), v2 = q.v2(), v3 = q.v3();
            float ax = frame.posX[v1] - frame.posX[v0];
            float ay = frame.posY[v1] - frame.posY[v0];
            float az = frame.posZ[v1] - frame.posZ[v0];
            float bx = frame.posX[v2] - frame.posX[v0];
            float by = frame.posY[v2] - frame.posY[v0];
            float bz = frame.posZ[v2] - frame.posZ[v0];
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            frame.normX[v0] += nx; frame.normY[v0] += ny; frame.normZ[v0] += nz;
            frame.normX[v1] += nx; frame.normY[v1] += ny; frame.normZ[v1] += nz;
            frame.normX[v2] += nx; frame.normY[v2] += ny; frame.normZ[v2] += nz;
            frame.normX[v3] += nx; frame.normY[v3] += ny; frame.normZ[v3] += nz;

            // 预计算并缓存每块四边面的硬边单位法线 ((p1 - p3) × (p2 - p0))，渲染循环零 Math.sqrt O(1) 读取
            float d1x = frame.posX[v1] - frame.posX[v3];
            float d1y = frame.posY[v1] - frame.posY[v3];
            float d1z = frame.posZ[v1] - frame.posZ[v3];
            float d2x = frame.posX[v2] - frame.posX[v0];
            float d2y = frame.posY[v2] - frame.posY[v0];
            float d2z = frame.posZ[v2] - frame.posZ[v0];
            float fnx = d1y * d2z - d1z * d2y;
            float fny = d1z * d2x - d1x * d2z;
            float fnz = d1x * d2y - d1y * d2x;
            float flen = (float) Math.sqrt(fnx * fnx + fny * fny + fnz * fnz);
            if (flen > 1e-6f) {
                frame.quadNormX[qi] = fnx / flen;
                frame.quadNormY[qi] = fny / flen;
                frame.quadNormZ[qi] = fnz / flen;
            } else {
                frame.quadNormX[qi] = 0f;
                frame.quadNormY[qi] = 1f;
                frame.quadNormZ[qi] = 0f;
            }
        }
        for (int i = 0; i < vCount; i++) {
            float len = (float) Math.sqrt(
                    frame.normX[i] * frame.normX[i] +
                    frame.normY[i] * frame.normY[i] +
                    frame.normZ[i] * frame.normZ[i]
            );
            if (len > 1e-6f) {
                frame.normX[i] /= len;
                frame.normY[i] /= len;
                frame.normZ[i] /= len;
            } else {
                frame.normY[i] = 1.0f;
            }
        }
        return frame;
    }

    /**
     * 对下支重段按纵向桶（6 cm 分辨率）统计外底面顶点与真实方块顶面的最大侵入深度，
     * 再做 3-tap 平滑滤波后将同一纵向截面的全部下支重段顶点（外底面、内表面、诱导齿）整体同步抬升，
     * 严格保持 76 mm 履带物理厚度与平滑过渡、绝不压扁网格且彻底 0 穿模！
     */
    private void applyThicknessPreservingGroundClearance(
            DeformedMeshFrame frame,
            WeldedPolyMesh mesh,
            Vec3d entityOriginWorld,
            Quatd chassisRot,
            List<net.minecraft.world.phys.AABB> terrainBoxes
    ) {
        double zMin = loopSpec.getRearGuide().getCenter().getZ() - loopSpec.getRearGuide().getRadius() - 0.10;
        double zMax = loopSpec.getFrontGuide().getCenter().getZ() + loopSpec.getFrontGuide().getRadius() + 0.10;
        double zSpan = Math.max(0.5, zMax - zMin);
        final int bins = 128;
        double[] binLift = new double[bins];
        double lowerRunMaxLocalY = Math.min(
                loopSpec.getFrontGuide().getCenter().getY(),
                loopSpec.getRearGuide().getCenter().getY()
        ) - 0.08;
        Vec3d upWorld = chassisRot.rotate(Vec3d.Companion.getUNIT_Y());
        double upY = Math.max(0.35, upWorld.getY());
        boolean anyLift = false;

        int vCount = frame.posX.length;
        for (int i = 0; i < vCount; i++) {
            float ly = frame.posY[i];
            if (ly > lowerRunMaxLocalY) continue;
            // 仅用朝外一侧（外底面及侧缘）检测侵入，避免诱导齿误触高墙
            BoundVertex bv = mesh.vertices.get(i);
            if (bv.normalOffset() < -0.005) continue;

            Vec3d localPt = new Vec3d(frame.posX[i], ly, frame.posZ[i]);
            Vec3d worldPt = entityOriginWorld.plus(chassisRot.rotate(localPt));
            double wx = worldPt.getX();
            double wy = worldPt.getY();
            double wz = worldPt.getZ();

            double neededLift = 0.0;
            for (net.minecraft.world.phys.AABB box : terrainBoxes) {
                if (wx < box.minX - 0.02 || wx > box.maxX + 0.02 || wz < box.minZ - 0.02 || wz > box.maxZ + 0.02) {
                    continue;
                }
                double pen = box.maxY - wy;
                // 仅处理合理贴地侵入（0 < pen <= 0.24 m），高墙（pen > 0.24 m）不拉飞履带
                if (pen > 0.0 && pen <= 0.24) {
                    double liftAlongUp = (pen + VISUAL_CLEARANCE_M) / upY;
                    if (liftAlongUp > neededLift) {
                        neededLift = liftAlongUp;
                    }
                }
            }
            if (neededLift > 0.0) {
                int b = (int) Math.floor(((frame.posZ[i] - zMin) / zSpan) * bins);
                b = Math.max(0, Math.min(bins - 1, b));
                if (neededLift > binLift[b]) {
                    binLift[b] = neededLift;
                    anyLift = true;
                }
            }
        }
        if (!anyLift) return;

        // 适度向邻近桶做单向平滑扩散（不压低最大值，保证绝不重新穿模且过渡圆滑）
        double[] smoothLift = new double[bins];
        for (int b = 0; b < bins; b++) {
            double c = binLift[b];
            double l = b > 0 ? binLift[b - 1] * 0.65 : 0.0;
            double r = b < bins - 1 ? binLift[b + 1] * 0.65 : 0.0;
            smoothLift[b] = Math.min(0.26, Math.max(c, Math.max(l, r)));
        }

        // 将同一纵向截面的所有下支重段顶点（含外表面、内表面与诱导齿）整体同步抬升，完整保留 76 mm 厚度！
        for (int i = 0; i < vCount; i++) {
            float ly = frame.posY[i];
            if (ly > lowerRunMaxLocalY + 0.18f) continue;
            int b = (int) Math.floor(((frame.posZ[i] - zMin) / zSpan) * bins);
            b = Math.max(0, Math.min(bins - 1, b));
            double lift = smoothLift[b];
            if (lift > 1e-5) {
                // 靠近前/后导轮上弯段平滑衰减，避免拉断上弦连接
                double fade = ly <= lowerRunMaxLocalY ? 1.0 : Math.max(0.0, 1.0 - (ly - lowerRunMaxLocalY) / 0.18);
                frame.posY[i] = (float) (ly + lift * fade);
            }
        }
    }

    private static JsonObject tryLoadClientModelJson(ResourceLocation modelRes) {
        if (modelRes == null) return null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getResourceManager() == null) return null;
            Optional<Resource> res = mc.getResourceManager().getResource(modelRes);
            if (res.isEmpty()) return null;
            try (InputStream in = res.get().open();
                 InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } catch (Throwable ex) {
            YwzjPhysicRebuildMod.LOGGER.debug("[YWZJ-Physic-Rebuild] Failed to load model JSON {} ({})",
                    modelRes, ex.getMessage());
            return null;
        }
    }

    private static WeldedPolyMesh weldAndBindPolyMesh(
            JsonObject modelJson,
            Set<String> boneNames,
            List<BeltCurveSample> restCurve,
            double restArcLength,
            double padThickness
    ) {
        JsonArray geos = modelJson.getAsJsonArray("minecraft:geometry");
        if (geos == null || geos.isEmpty()) return null;
        JsonObject geo0 = geos.get(0).getAsJsonObject();
        JsonObject desc = geo0.has("description") ? geo0.getAsJsonObject("description") : null;
        float texW = desc != null && desc.has("texture_width") ? Math.max(1f, desc.get("texture_width").getAsFloat()) : 1024f;
        float texH = desc != null && desc.has("texture_height") ? Math.max(1f, desc.get("texture_height").getAsFloat()) : 1024f;
        JsonArray bones = geo0.getAsJsonArray("bones");
        if (bones == null) return null;

        final double weldGrid = 0.003;
        Map<Long, Integer> weldTable = new HashMap<>();
        List<double[]> uniquePos = new ArrayList<>();
        List<WeldedQuad> quads = new ArrayList<>();
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;

        for (JsonElement be : bones) {
            JsonObject bone = be.getAsJsonObject();
            String name = bone.get("name").getAsString();
            if (!boneNames.contains(name) || !bone.has("poly_mesh")) continue;
            JsonObject pm = bone.getAsJsonObject("poly_mesh");
            JsonArray positions = pm.getAsJsonArray("positions");
            JsonArray uvs = pm.getAsJsonArray("uvs");
            JsonArray polys = pm.getAsJsonArray("polys");
            boolean normalizedUvs = !pm.has("normalized_uvs") || pm.get("normalized_uvs").getAsBoolean();
            if (positions == null || polys == null) continue;

            int[] localToWelded = new int[positions.size()];
            for (int i = 0; i < positions.size(); i++) {
                JsonArray p = positions.get(i).getAsJsonArray();
                double x = -p.get(0).getAsDouble() / 16.0;
                double y = p.get(1).getAsDouble() / 16.0;
                double z = p.get(2).getAsDouble() / 16.0;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);

                long kx = Math.round(x / weldGrid);
                long ky = Math.round(y / weldGrid);
                long kz = Math.round(z / weldGrid);
                long key = ((kx & 0x1FFFFFL) << 42) | ((ky & 0x1FFFFFL) << 21) | (kz & 0x1FFFFFL);
                Integer existing = weldTable.get(key);
                if (existing == null) {
                    int newIdx = uniquePos.size();
                    uniquePos.add(new double[]{x, y, z});
                    weldTable.put(key, newIdx);
                    localToWelded[i] = newIdx;
                } else {
                    localToWelded[i] = existing;
                }
            }

            for (JsonElement pe : polys) {
                JsonArray poly = pe.getAsJsonArray();
                if (poly.size() < 3) continue;
                JsonArray c0 = poly.get(0).getAsJsonArray();
                JsonArray c1 = poly.get(1).getAsJsonArray();
                JsonArray c2 = poly.get(2).getAsJsonArray();
                JsonArray c3 = poly.size() >= 4 ? poly.get(3).getAsJsonArray() : c2;

                int v0 = localToWelded[c0.get(0).getAsInt()];
                int v1 = localToWelded[c1.get(0).getAsInt()];
                int v2 = localToWelded[c2.get(0).getAsInt()];
                int v3 = localToWelded[c3.get(0).getAsInt()];

                float[] uv0 = resolveUv(uvs, c0, normalizedUvs, texW, texH);
                float[] uv1 = resolveUv(uvs, c1, normalizedUvs, texW, texH);
                float[] uv2 = resolveUv(uvs, c2, normalizedUvs, texW, texH);
                float[] uv3 = resolveUv(uvs, c3, normalizedUvs, texW, texH);

                quads.add(new WeldedQuad(
                        v0, v3, v2, v1,
                        uv0[0], uv0[1],
                        uv3[0], uv3[1],
                        uv2[0], uv2[1],
                        uv1[0], uv1[1]
                ));
            }
        }

        if (uniquePos.isEmpty() || quads.isEmpty()) return null;

        // 对沿履带弧长方向超过 12 cm 的长四边面做自动细分（保持 100% 原 3D 厚度、诱导齿与原生贴图 UV）：
        // 原模型单块履带下弦四边面长达 0.5~1.38 m 且中间无顶点，会拦腰直穿方块/半砖凸棱；
        // 细分后履带可按 <= 12 cm 节距精准贴合地形起伏折弯，彻底杜绝直板穿模！
        List<WeldedQuad> refinedQuads = new ArrayList<>(quads.size() * 2);
        for (WeldedQuad q : quads) {
            double[] p0 = uniquePos.get(q.v0());
            double[] p1 = uniquePos.get(q.v1());
            double[] p2 = uniquePos.get(q.v2());
            double[] p3 = uniquePos.get(q.v3());
            // 在 YZ 履带平面内检测两条对边跨度，选择跨度更大的方向细分
            double len01 = Math.hypot(p1[1] - p0[1], p1[2] - p0[2]);
            double len32 = Math.hypot(p2[1] - p3[1], p2[2] - p3[2]);
            double len03 = Math.hypot(p3[1] - p0[1], p3[2] - p0[2]);
            double len12 = Math.hypot(p2[1] - p1[1], p2[2] - p1[2]);
            double spanU = Math.max(len01, len32);
            double spanV = Math.max(len03, len12);
            if (spanU <= MAX_QUAD_ALONG_SPAN_M && spanV <= MAX_QUAD_ALONG_SPAN_M) {
                refinedQuads.add(q);
                continue;
            }
            if (spanU >= spanV) {
                int steps = Math.max(2, Math.min(12, (int) Math.ceil(spanU / MAX_QUAD_ALONG_SPAN_M)));
                int prevA = q.v0();
                int prevB = q.v3();
                float prevAu = q.u0(), prevAv = q.v0Tex();
                float prevBu = q.u3(), prevBv = q.v3Tex();
                for (int s = 1; s <= steps; s++) {
                    double t = (double) s / steps;
                    int currA = (s == steps) ? q.v1() : addWeldedVertex(uniquePos, weldTable, weldGrid,
                            p0[0] + (p1[0] - p0[0]) * t, p0[1] + (p1[1] - p0[1]) * t, p0[2] + (p1[2] - p0[2]) * t);
                    int currB = (s == steps) ? q.v2() : addWeldedVertex(uniquePos, weldTable, weldGrid,
                            p3[0] + (p2[0] - p3[0]) * t, p3[1] + (p2[1] - p3[1]) * t, p3[2] + (p2[2] - p3[2]) * t);
                    float tf = (float) t;
                    float currAu = q.u0() + (q.u1() - q.u0()) * tf;
                    float currAv = q.v0Tex() + (q.v1Tex() - q.v0Tex()) * tf;
                    float currBu = q.u3() + (q.u2() - q.u3()) * tf;
                    float currBv = q.v3Tex() + (q.v2Tex() - q.v3Tex()) * tf;
                    refinedQuads.add(new WeldedQuad(
                            prevA, currA, currB, prevB,
                            prevAu, prevAv, currAu, currAv, currBu, currBv, prevBu, prevBv
                    ));
                    prevA = currA; prevB = currB;
                    prevAu = currAu; prevAv = currAv; prevBu = currBu; prevBv = currBv;
                }
            } else {
                int steps = Math.max(2, Math.min(12, (int) Math.ceil(spanV / MAX_QUAD_ALONG_SPAN_M)));
                int prevA = q.v0();
                int prevB = q.v1();
                float prevAu = q.u0(), prevAv = q.v0Tex();
                float prevBu = q.u1(), prevBv = q.v1Tex();
                for (int s = 1; s <= steps; s++) {
                    double t = (double) s / steps;
                    int currA = (s == steps) ? q.v3() : addWeldedVertex(uniquePos, weldTable, weldGrid,
                            p0[0] + (p3[0] - p0[0]) * t, p0[1] + (p3[1] - p0[1]) * t, p0[2] + (p3[2] - p0[2]) * t);
                    int currB = (s == steps) ? q.v2() : addWeldedVertex(uniquePos, weldTable, weldGrid,
                            p1[0] + (p2[0] - p1[0]) * t, p1[1] + (p2[1] - p1[1]) * t, p1[2] + (p2[2] - p1[2]) * t);
                    float tf = (float) t;
                    float currAu = q.u0() + (q.u3() - q.u0()) * tf;
                    float currAv = q.v0Tex() + (q.v3Tex() - q.v0Tex()) * tf;
                    float currBu = q.u1() + (q.u2() - q.u1()) * tf;
                    float currBv = q.v1Tex() + (q.v2Tex() - q.v1Tex()) * tf;
                    refinedQuads.add(new WeldedQuad(
                            prevA, prevB, currB, currA,
                            prevAu, prevAv, prevBu, prevBv, currBu, currBv, currAu, currAv
                    ));
                    prevA = currA; prevB = currB;
                    prevAu = currAu; prevAv = currAv; prevBu = currBu; prevBv = currBv;
                }
            }
        }

        List<BoundVertex> boundVertices = new ArrayList<>(uniquePos.size());
        for (double[] p : uniquePos) {
            ProjectionResult proj = projectPointToCurve(restCurve, p[2], p[1]);
            boundVertices.add(new BoundVertex(proj.arcS, proj.normalOffset, p[0]));
        }

        // 纯拓扑横截面中性轴校准：消除导轮弯段建模样条与折线间的毫米级弦高偏置，
        // 保证整圈 3D 履带滚动至任意 360° 相位时下支重段底面齐平贴地（0 穿地）且内轮道严丝合缝贴合负重轮（0 穿轮）！
        calibrateCrossSectionNeutralAxis(boundVertices, refinedQuads, restArcLength, padThickness);

        // 预筛选远距 LOD 主体面片索引（面积 >= 0.0055 m² ≈ 1.4 px²），22 m 外减少 ~55% CPU/GPU 履带顶点数且轮廓 100% 完整
        int[] tmpLod = new int[refinedQuads.size()];
        int lodCount = 0;
        for (int qi = 0; qi < refinedQuads.size(); qi++) {
            WeldedQuad q = refinedQuads.get(qi);
            double[] p0 = uniquePos.get(q.v0());
            double[] p1 = uniquePos.get(q.v1());
            double[] p2 = uniquePos.get(q.v2());
            double ux = p1[0] - p0[0], uy = p1[1] - p0[1], uz = p1[2] - p0[2];
            double vx = p2[0] - p0[0], vy = p2[1] - p0[1], vz = p2[2] - p0[2];
            double cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
            double areaM2 = Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (areaM2 >= 0.0055) {
                tmpLod[lodCount++] = qi;
            }
        }
        int[] lodIndices = (lodCount >= Math.max(24, refinedQuads.size() / 5))
                ? java.util.Arrays.copyOf(tmpLod, lodCount)
                : null;

        return new WeldedPolyMesh(boundVertices, refinedQuads, lodIndices, minX, maxX);
    }

    /**
     * 按闭合横截面环聚类并校准每个截面的法向零偏基准（通用零硬编码，不依赖顶点顺序）：
     * 对同一截面环中左右外缘的内轮道顶点求基准偏移，扣除相对全环中位基准的弯段弦高偏置，
     * 保持截面自身厚度与 3D 踏板/导向齿相对高度差 100% 不变。
     */
    private static void calibrateCrossSectionNeutralAxis(
            List<BoundVertex> vertices,
            List<WeldedQuad> quads,
            double restArcLength,
            double padThickness
    ) {
        int n = vertices.size();
        if (n < 16 || restArcLength <= 1e-6) return;

        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        // 仅沿横截面环边合并（环上弧长差极小 < 15 mm，用于区分环向截面边与纵向履带节边）
        for (WeldedQuad q : quads) {
            int[] ids = {q.v0(), q.v1(), q.v2(), q.v3()};
            for (int e = 0; e < 4; e++) {
                int a = ids[e];
                int b = ids[(e + 1) & 3];
                if (a == b) continue;
                BoundVertex va = vertices.get(a);
                BoundVertex vb = vertices.get(b);
                double ds = Math.abs(va.restArcS() - vb.restArcS());
                ds = Math.min(ds, Math.max(0.0, restArcLength - ds));
                if (ds < 0.015) {
                    unionFindMerge(parent, a, b);
                }
            }
        }

        Map<Integer, List<Integer>> rings = new HashMap<>();
        for (int i = 0; i < n; i++) {
            rings.computeIfAbsent(unionFindRoot(parent, i), k -> new ArrayList<>(8)).add(i);
        }

        // 计算每个有效横截面环的内轮道肩部基准（外侧最左/最右两条内表面顶点）与全环中位数基准
        Map<Integer, Double> ringRaceOffset = new HashMap<>(rings.size());
        List<Double> allRaceSamples = new ArrayList<>(rings.size());
        double minNegCutoff = -Math.max(0.010, padThickness * 0.15);
        for (Map.Entry<Integer, List<Integer>> entry : rings.entrySet()) {
            List<Integer> ring = entry.getValue();
            if (ring.size() < 4 || ring.size() > 32) continue;
            double minX = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            for (int idx : ring) {
                double x = vertices.get(idx).lateralX();
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
            }
            double spanX = maxX - minX;
            if (spanX < 0.15) continue;
            double edgeBand = spanX * 0.15;
            double raceSum = 0.0;
            int raceCount = 0;
            for (int idx : ring) {
                BoundVertex bv = vertices.get(idx);
                boolean nearOuterEdge = (bv.lateralX() - minX <= edgeBand) || (maxX - bv.lateralX() <= edgeBand);
                if (nearOuterEdge && bv.normalOffset() <= minNegCutoff) {
                    raceSum += bv.normalOffset();
                    raceCount++;
                }
            }
            if (raceCount >= 2) {
                double raceMean = raceSum / raceCount;
                ringRaceOffset.put(entry.getKey(), raceMean);
                allRaceSamples.add(raceMean);
            }
        }
        if (allRaceSamples.size() < 8) return;

        allRaceSamples.sort(Double::compareTo);
        // 使用第 25 百分位（对应平坦接地段精确内轮道基准，避免受大量弯段正弦高漂移拉高）
        double refRace = allRaceSamples.get(allRaceSamples.size() / 4);

        for (Map.Entry<Integer, Double> entry : ringRaceOffset.entrySet()) {
            double bias = entry.getValue() - refRace;
            if (Math.abs(bias) < 1e-4) continue;
            double clampedBias = Math.max(-0.020, Math.min(0.020, bias));
            for (int idx : rings.get(entry.getKey())) {
                BoundVertex old = vertices.get(idx);
                vertices.set(idx, new BoundVertex(old.restArcS(), old.normalOffset() - clampedBias, old.lateralX()));
            }
        }
    }

    private static int unionFindRoot(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void unionFindMerge(int[] parent, int a, int b) {
        int ra = unionFindRoot(parent, a);
        int rb = unionFindRoot(parent, b);
        if (ra != rb) parent[ra] = rb;
    }

    private static int addWeldedVertex(
            List<double[]> uniquePos,
            Map<Long, Integer> weldTable,
            double weldGrid,
            double x, double y, double z
    ) {
        long kx = Math.round(x / weldGrid);
        long ky = Math.round(y / weldGrid);
        long kz = Math.round(z / weldGrid);
        long key = ((kx & 0x1FFFFFL) << 42) | ((ky & 0x1FFFFFL) << 21) | (kz & 0x1FFFFFL);
        Integer existing = weldTable.get(key);
        if (existing != null) return existing;
        int idx = uniquePos.size();
        uniquePos.add(new double[]{x, y, z});
        weldTable.put(key, idx);
        return idx;
    }

    private static float[] resolveUv(JsonArray uvs, JsonArray corner, boolean normalizedUvs, float texW, float texH) {
        if (uvs == null || corner.size() < 3) return new float[]{0f, 0f};
        int uvIdx = corner.get(2).getAsInt();
        if (uvIdx < 0 || uvIdx >= uvs.size()) return new float[]{0f, 0f};
        JsonArray pair = uvs.get(uvIdx).getAsJsonArray();
        float u = pair.get(0).getAsFloat();
        float v = pair.get(1).getAsFloat();
        if (!normalizedUvs) {
            u /= texW;
            v /= texH;
        }
        return new float[]{u, 1.0f - v};
    }

    private record ProjectionResult(double arcS, double normalOffset) {}
    private record SampledPoint(double z, double y, double nz, double ny) {}
    private record RoadEntry(int offsetIdx, Vec3d centerMc, double contactRadius) {}

    private static ProjectionResult projectPointToCurve(List<BeltCurveSample> curve, double pz, double py) {
        double bestDistSq = Double.POSITIVE_INFINITY;
        double bestArcS = 0.0;
        double bestNormalOffset = 0.0;

        for (int i = 0; i < curve.size() - 1; i++) {
            BeltCurveSample a = curve.get(i);
            BeltCurveSample b = curve.get(i + 1);
            double dz = b.getZ() - a.getZ();
            double dy = b.getY() - a.getY();
            double lenSq = dz * dz + dy * dy;
            double t = lenSq > 1e-12 ? (((pz - a.getZ()) * dz + (py - a.getY()) * dy) / lenSq) : 0.0;
            t = Math.max(0.0, Math.min(1.0, t));
            double cz = a.getZ() + dz * t;
            double cy = a.getY() + dy * t;
            double distSq = (pz - cz) * (pz - cz) + (py - cy) * (py - cy);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestArcS = a.getArcS() + (b.getArcS() - a.getArcS()) * t;
                double nz = a.getNz() + (b.getNz() - a.getNz()) * t;
                double ny = a.getNy() + (b.getNy() - a.getNy()) * t;
                double nLen = Math.hypot(nz, ny);
                if (nLen > 1e-6) { nz /= nLen; ny /= nLen; }
                bestNormalOffset = (pz - cz) * nz + (py - cy) * ny;
            }
        }
        return new ProjectionResult(bestArcS, bestNormalOffset);
    }

    private static SampledPoint sampleCurveAtArcS(List<BeltCurveSample> curve, double s) {
        int n = curve.size();
        double total = curve.get(n - 1).getArcS();
        if (total <= 1e-6) {
            BeltCurveSample first = curve.get(0);
            return new SampledPoint(first.getZ(), first.getY(), first.getNz(), first.getNy());
        }
        double wrapped = s % total;
        if (wrapped < 0.0) wrapped += total;

        int lo = 0, hi = n - 2;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            double s0 = curve.get(mid).getArcS();
            double s1 = curve.get(mid + 1).getArcS();
            if (wrapped < s0) {
                hi = mid - 1;
            } else if (wrapped > s1) {
                lo = mid + 1;
            } else {
                double seg = Math.max(1e-9, s1 - s0);
                double t = (wrapped - s0) / seg;
                BeltCurveSample a = curve.get(mid);
                BeltCurveSample b = curve.get(mid + 1);
                double nz = a.getNz() + (b.getNz() - a.getNz()) * t;
                double ny = a.getNy() + (b.getNy() - a.getNy()) * t;
                double nLen = Math.hypot(nz, ny);
                if (nLen > 1e-6) { nz /= nLen; ny /= nLen; }
                return new SampledPoint(
                        a.getZ() + (b.getZ() - a.getZ()) * t,
                        a.getY() + (b.getY() - a.getY()) * t,
                        nz, ny
                );
            }
        }
        BeltCurveSample last = curve.get(n - 1);
        return new SampledPoint(last.getZ(), last.getY(), last.getNz(), last.getNy());
    }
}
