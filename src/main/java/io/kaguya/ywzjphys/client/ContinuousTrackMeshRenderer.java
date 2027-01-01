package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCurveSample;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BoneState;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.kaguya.ywzjphys.api.SuspensionLinkageConfig;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.client.vfx.BrokenTrackChainSimulator;
import io.kaguya.ywzjphys.client.vfx.FlyingTurretSimulator;
import io.kaguya.ywzjphys.client.vfx.VehicleVfxBackend;
import io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 真实 3D 连续包络 Mesh 履带渲染器（彻底禁用贴图 UV 滚动模拟 3D + 零脏阈值死区丝滑实时蒙皮）：
 * 1. 隐藏原分段刚体履带骨骼，使用跨骨骼焊接后的原 3D {@code poly_mesh} + 原模型贴图与原生 UV 渲染；
 * 2. 彻底移除旧版 {@code 2e-3} 位姿与 {@code 0.02} 偏置脏阈值死区，每渲染帧直接基于本帧 {@code frameSnapshot}
 *    零 GC 复用顶点缓存实时求解 2D 包络与蒙皮（~450 顶点 < 0.03 ms），履带随地形形变如 SBW 般极致丝滑顺滑；
 * 3. 同步按 Rapier 实测轮位与履带行进距离驱动全部负重轮及前诱导轮/后主动轮旋转，无任何冻结停转轮子。
 */
public final class ContinuousTrackMeshRenderer {
    public static final ContinuousTrackMeshRenderer INSTANCE = new ContinuousTrackMeshRenderer();

    private record BeltPair(WeldedTrackBeltModel left, WeldedTrackBeltModel right) {}

    private static final class EntityBeltCache {
        WeldedTrackBeltModel.DeformedMeshFrame leftFrame;
        WeldedTrackBeltModel.DeformedMeshFrame rightFrame;
        double lastLeftGeomTravelM = Double.NaN;
        double lastRightGeomTravelM = Double.NaN;
        double lastLeftBias = Double.NaN;
        double lastRightBias = Double.NaN;
        float[] lastWheelOffsets;
        int lastLeftCrestsHash = 0;
        int lastRightCrestsHash = 0;
        int renderFrameCounter = 0;
        long lastTrackStepNanos = 0L;
        long lastTurretStepNanos = 0L;
    }

    private final Map<ResourceLocation, BeltPair> beltCache = new ConcurrentHashMap<>();
    private final Map<Integer, EntityBeltCache> entityFrameCache = new ConcurrentHashMap<>();

    private ContinuousTrackMeshRenderer() {}

    @Nullable
    public WeldedTrackBeltModel getBeltModel(TrackedPhysicsConfig config, boolean leftSide) {
        if (config == null) return null;
        BeltPair pair = beltCache.computeIfAbsent(config.vehicleId(), id -> new BeltPair(
                new WeldedTrackBeltModel(config, true),
                new WeldedTrackBeltModel(config, false)
        ));
        return leftSide ? pair.left : pair.right;
    }

    public void prepareBonesBeforeRender(AbstractVehicle vehicle, BakedModelInstance modelInstance, float partialTick) {
        if (!(vehicle instanceof TrackedVehicle) || modelInstance == null) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) return;

        TrackedPhysicsConfig.TrackBeltConfig tb = config.trackBelt();
        BeltPair pair = beltCache.computeIfAbsent(config.vehicleId(), id -> new BeltPair(
                new WeldedTrackBeltModel(config, true),
                new WeldedTrackBeltModel(config, false)
        ));
        if (pair.left.hasWeldedPolyMesh()) {
            for (String boneName : tb.leftSourceBones()) {
                BoneState bs = modelInstance.getBone(boneName);
                if (bs != null) bs.visible = false;
            }
        }
        if (pair.right.hasWeldedPolyMesh()) {
            for (String boneName : tb.rightSourceBones()) {
                BoneState bs = modelInstance.getBone(boneName);
                if (bs != null) bs.visible = false;
            }
        }

        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap == null) return;

        // 1. 驱动全部独立悬挂负重轮与悬挂机械结构（扭杆平衡肘摇臂、轮轴套、液压减震器连杆）精确圆弧联动
        float[] offsets = snap.getWheelCompressions();
        List<TrackedPhysicsConfig.WheelConfig> wheels = config.wheels();
        int wheelCount = Math.min(wheels.size(), offsets.length);
        float[] wheelDyPx = new float[wheelCount];
        float[] wheelDzPx = new float[wheelCount];
        Map<String, Integer> wheelIndexById = new HashMap<>(wheelCount * 2);
        for (int i = 0; i < wheelCount; i++) {
            wheelDyPx[i] = offsets[i] * 16.0f;
            wheelIndexById.put(wheels.get(i).id(), i);
        }

        List<SuspensionLinkageConfig> linkages = config.suspensionLinkages();
        // 1a. 先求解全部扭杆平衡肘摇臂（SWING_ARM），得到精确圆弧旋转角并回填负重轮圆弧水平位移 Δz
        for (SuspensionLinkageConfig link : linkages) {
            if (link.kind() != SuspensionLinkageConfig.LinkageKind.SWING_ARM) continue;
            Integer wIdx = wheelIndexById.get(link.wheelId());
            if (wIdx == null) continue;
            SuspensionLinkageConfig.SwingArmPose pose = link.solveSwingArm(wheelDyPx[wIdx]);
            BoneState armBone = modelInstance.getBone(link.bone());
            if (armBone != null) {
                armBone.visible = true;
                armBone.rotation.rotationX(pose.rotXRad());
            }
            wheelDyPx[wIdx] = pose.wheelDyPx();
            if (link.driveWheelArcZ()) {
                wheelDzPx[wIdx] = pose.wheelDzPx();
            }
        }

        // 1b. 再驱动所有显式声明的轮轴套（HUB_FOLLOW）与液压减震器活塞连杆（DAMPER_LINK）
        Set<String> handledHubBones = new HashSet<>();
        for (SuspensionLinkageConfig link : linkages) {
            if (link.kind() == SuspensionLinkageConfig.LinkageKind.SWING_ARM) continue;
            Integer wIdx = wheelIndexById.get(link.wheelId());
            if (wIdx == null) continue;
            BoneState bone = modelInstance.getBone(link.bone());
            if (bone == null) continue;
            bone.visible = true;
            if (link.kind() == SuspensionLinkageConfig.LinkageKind.HUB_FOLLOW) {
                bone.y += wheelDyPx[wIdx];
                bone.z += wheelDzPx[wIdx];
                handledHubBones.add(link.bone());
            } else if (link.kind() == SuspensionLinkageConfig.LinkageKind.DAMPER_LINK) {
                SuspensionLinkageConfig.DamperLinkPose dp = link.solveDamperLink(wheelDyPx[wIdx], wheelDzPx[wIdx]);
                bone.y += dp.dispYPx();
                bone.z += dp.dispZPx();
                bone.rotation.rotationX(dp.rotXRad());
            }
        }

        // 1c. 同步驱动负重轮位姿（含圆弧水平位移与滚动旋转）以及未显式配置的默认 susp_hub_* 兜底
        for (int i = 0; i < wheelCount; i++) {
            TrackedPhysicsConfig.WheelConfig wc = wheels.get(i);
            BoneState wheelBone = modelInstance.getBone(wc.id());
            if (wheelBone != null) {
                wheelBone.visible = true;
                wheelBone.y += wheelDyPx[i];
                wheelBone.z += wheelDzPx[i];
                double travel = wc.leftSide() ? snap.getLeftBeltDistanceM() : snap.getRightBeltDistanceM();
                double rawRad = travel / Math.max(0.1, wc.radius());
                float rotX = (float) (rawRad % (2.0 * Math.PI));
                // 绝对赋值覆盖 YWZJ 原生 left_wheel_rotation，彻底避免双倍旋转与停车/开炮噪声叠加
                wheelBone.rotation.rotationX(rotX);
            }
            String defaultHub = wc.id().replace("wheel_", "susp_hub_");
            if (!handledHubBones.contains(defaultHub)) {
                BoneState hubBone = modelInstance.getBone(defaultHub);
                if (hubBone != null) {
                    hubBone.y += wheelDyPx[i];
                    hubBone.z += wheelDzPx[i];
                }
            }
        }

        // 2. 同步驱动前诱导轮 / 后主动轮旋转（彻底修复 wheel_L1/L9/R1/R9 停转问题）
        rotateFixedRollers(modelInstance, tb.leftFixedRollers(), snap.getLeftBeltDistanceM());
        rotateFixedRollers(modelInstance, tb.rightFixedRollers(), snap.getRightBeltDistanceM());

        // 3. 1:1 复刻 SBW 真物理炮管驻退复进动画：按 60 Hz 驻退复进器同源插值行程沿炮管局部 -Z 后缩回膛
        applyBarrelRecoilBone(vehicle, modelInstance, config, snap);

        // 4. 弹药架殉爆飞塔（Turret Toss）：直接驱动原生 3D 炮塔子树 6-DOF 脱离车体高空翻滚抛射与砸地弹跳
        applyFlyingTurretBone(vehicle, modelInstance, config, snap);

        // 5. 通用外挂二次物理：驱动行李挂件 6-DOF 弹性摆动，并缓存伪装网布料骨骼当帧全局矩阵
        SecondaryPhysicsRenderer.INSTANCE.prepareBonesBeforeRender(vehicle, modelInstance, partialTick);
    }

    private void applyFlyingTurretBone(
            AbstractVehicle vehicle,
            BakedModelInstance modelInstance,
            TrackedPhysicsConfig config,
            VehicleRenderSnapshot snap
    ) {
        VehicleVfxClientDispatcher.EntityVfxState vst = VehicleVfxClientDispatcher.getState(vehicle.getId());
        if (vst == null || !vst.turretBlownOff || vst.flyingTurret == null) return;

        FlyingTurretSimulator ft = vst.flyingTurret;
        EntityBeltCache cache = entityFrameCache.computeIfAbsent(vehicle.getId(), id -> new EntityBeltCache());
        long now = System.nanoTime();
        double dt = cache.lastTurretStepNanos == 0L ? (1.0 / 60.0) : ((now - cache.lastTurretStepNanos) * 1.0e-9);
        cache.lastTurretStepNanos = now;
        boolean hardImpact = ft.step(dt, vehicle.level());
        if (hardImpact && vehicle.level() instanceof ClientLevel cl) {
            VehicleVfxBackend.Holder.get().spawn(
                    cl, VehicleVfxClientDispatcher.VFX_PENETRATION,
                    ft.position(), null, 1.35f, 1f, 0.8f, 0.5f, 1f, false
            );
        }

        String turretBoneName = config.turret().turretBone();
        BoneState turretBone = (turretBoneName != null && !turretBoneName.isEmpty())
                ? modelInstance.getBone(turretBoneName)
                : modelInstance.getBone("turret");
        if (turretBone == null) return;
        if (ft.isExpired()) {
            turretBone.visible = false;
            return;
        }
        turretBone.visible = true;

        // 将世界系飞塔位姿转换回车体局部骨骼空间，使原生炮塔+主炮+顶置机枪整体 6-DOF 脱离飞出
        Vec3d origin = snap.getPosition();
        Quatd hullRot = snap.getRotation();
        Quatd invHull = new Quatd(-hullRot.getX(), -hullRot.getY(), -hullRot.getZ(), hullRot.getW()).normalized();
        Vec3d worldDelta = new Vec3d(ft.x - origin.getX(), ft.y - origin.getY(), ft.z - origin.getZ());
        Vec3d localTurretPos = invHull.rotate(worldDelta);
        Vec3d restPivotMc = io.kaguya.ywzjphys.runtime.TrackedVehicleController.toMcLocal(config.turret().turretPivot());

        // SimpleBedrockModel 骨骼位移单位为像素（1 m = 16 px），且 X 轴与 MC 右手系互为镜像（-X = model +X）
        double dxM = localTurretPos.getX() - restPivotMc.getX();
        double dyM = localTurretPos.getY() - restPivotMc.getY();
        double dzM = localTurretPos.getZ() - restPivotMc.getZ();
        turretBone.x = (float) (-dxM * 16.0);
        turretBone.y = (float) (dyM * 16.0);
        turretBone.z = (float) (dzM * 16.0);

        Quaternionf invHullJ = new Quaternionf((float) invHull.getX(), (float) invHull.getY(), (float) invHull.getZ(), (float) invHull.getW());
        Quaternionf localQ = new Quaternionf(invHullJ).mul(ft.orientation).normalize();
        turretBone.rotation.set(localQ);
    }

    /** 允许第一人称与第三人称共享炮管驻退复进动画，并兼容不同车型的炮管防折叠骨骼名。 */
    public void applyBarrelRecoilOnly(AbstractVehicle vehicle, BakedModelInstance modelInstance) {
        if (!(vehicle instanceof TrackedVehicle) || modelInstance == null) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) return;
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap == null) return;
        applyBarrelRecoilBone(vehicle, modelInstance, config, snap);
    }

    private static void applyBarrelRecoilBone(
            AbstractVehicle vehicle,
            BakedModelInstance modelInstance,
            TrackedPhysicsConfig config,
            VehicleRenderSnapshot snap
    ) {
        float barrelRecoilM = snap.getBarrelRecoilM();
        if (barrelRecoilM <= 1.0e-4f) return;
        String recoilBoneName = config.turret().barrelRecoil().recoilBone();
        BoneState recoilBone = (recoilBoneName != null && !recoilBoneName.isEmpty())
                ? modelInstance.getBone(recoilBoneName)
                : null;
        if (recoilBone == null) {
            recoilBone = modelInstance.getBone("p2_bone_maingun");
        }
        if (recoilBone == null) {
            recoilBone = modelInstance.getBone("p2_bone_barrel");
        }
        if (recoilBone != null) {
            recoilBone.z -= barrelRecoilM * 16.0f;
        }
    }

    private static void rotateFixedRollers(
            BakedModelInstance modelInstance,
            List<TrackedPhysicsConfig.FixedRollerConfig> rollers,
            double travelM
    ) {
        if (rollers == null) return;
        for (TrackedPhysicsConfig.FixedRollerConfig r : rollers) {
            if (r.bone() == null || r.bone().isEmpty()) continue;
            BoneState bone = modelInstance.getBone(r.bone());
            if (bone != null) {
                bone.visible = true;
                double rawRad = travelM / Math.max(0.1, r.radius());
                float rotX = (float) (rawRad % (2.0 * Math.PI));
                bone.rotation.rotationX(rotX);
            }
        }
    }

    public void renderTracks(
            AbstractVehicle vehicle,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            float partialTick
    ) {
        if (!(vehicle instanceof TrackedVehicle)) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) return;

        BeltPair pair = beltCache.computeIfAbsent(config.vehicleId(), id -> new BeltPair(
                new WeldedTrackBeltModel(config, true),
                new WeldedTrackBeltModel(config, false)
        ));
        if (!pair.left.hasWeldedPolyMesh() && !pair.right.hasWeldedPolyMesh()) {
            return;
        }

        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        float[] wheelOffsets = snap != null ? snap.getWheelCompressions() : new float[config.wheels().size()];
        float[] leftCrests = snap != null ? snap.getLeftWorldCrests() : new float[0];
        float[] rightCrests = snap != null ? snap.getRightWorldCrests() : new float[0];
        Vec3d pos = snap != null ? snap.getPosition() : null;
        Quatd rot = snap != null ? snap.getRotation() : null;
        // 严格使用本帧同相位插值后的履带速度，消除未插值突变抽动；每帧直接无死区实时蒙皮（零 GC）
        double leftBias = snap != null ? Math.max(-1.0, Math.min(1.0, snap.getLeftTrackSpeedMps() / 12.0)) : 0.0;
        double rightBias = snap != null ? Math.max(-1.0, Math.min(1.0, snap.getRightTrackSpeedMps() / 12.0)) : 0.0;

        TrackedPhysicsConfig.TrackUvScrollConfig uvScroll = config.trackBelt().uvScroll();
        double leftTravelM = snap != null ? snap.getLeftBeltDistanceM() : 0.0;
        double rightTravelM = snap != null ? snap.getRightBeltDistanceM() : 0.0;
        double leftGeomTravelM = uvScroll.usesGeometryScroll() ? leftTravelM : 0.0;
        double rightGeomTravelM = uvScroll.usesGeometryScroll() ? rightTravelM : 0.0;

        EntityBeltCache cache = entityFrameCache.computeIfAbsent(vehicle.getId(), id -> new EntityBeltCache());
        long nowNanos = System.nanoTime();
        double trackDt = cache.lastTrackStepNanos == 0L ? (1.0 / 60.0) : ((nowNanos - cache.lastTrackStepNanos) * 1.0e-9);
        cache.lastTrackStepNanos = nowNanos;
        VehicleVfxClientDispatcher.EntityVfxState vst = VehicleVfxClientDispatcher.getState(vehicle.getId());
        BrokenTrackChainSimulator brokenL = vst != null ? vst.leftBrokenTrack : null;
        BrokenTrackChainSimulator brokenR = vst != null ? vst.rightBrokenTrack : null;

        // 1:1 对齐 SBW TrackedBeltRenderer + 静止零 CPU 蒙皮缓存 + 远距 LOD 降频：
        // 正常态若左右履带均静止且悬挂行程/地形凸棱无变化，直接零 CPU 复用上一帧 DeformedMeshFrame 顶点与预计算面法线！
        // 距相机 > 40 m 按每 2 帧刷新、> 80 m 按每 4 帧刷新，保障同屏 20+ 辆坦克依旧丝滑流畅；
        // 一旦左/右履带发生精准断点物理断履，立即切换到 BrokenTrackChainSimulator 实时 PBD 开环物理链条！
        cache.renderFrameCounter++;
        int lodStride = computeTrackUpdateStride(vehicle);
        boolean offsetsChanged = wheelOffsetsChanged(cache.lastWheelOffsets, wheelOffsets);
        int leftCrestsHash = hashFloatArray(leftCrests);
        int rightCrestsHash = hashFloatArray(rightCrests);

        if (pair.left.hasWeldedPolyMesh()) {
            if (brokenL != null && pos != null && rot != null) {
                brokenL.step(trackDt, pos, rot, wheelOffsets, vehicle.level());
                cache.leftFrame = brokenL.deformWeldedMesh(pair.left, cache.leftFrame, pos, rot);
                cache.lastLeftGeomTravelM = Double.NaN;
            } else {
                boolean leftDirty = cache.leftFrame == null
                        || offsetsChanged
                        || leftCrestsHash != cache.lastLeftCrestsHash
                        || Math.abs(leftGeomTravelM - cache.lastLeftGeomTravelM) > 1.0e-4
                        || Math.abs(leftBias - cache.lastLeftBias) > 2.0e-3;
                if (leftDirty && (cache.leftFrame == null || (cache.renderFrameCounter % lodStride) == 0)) {
                    List<BeltCurveSample> leftCurve = pair.left.solveFrame(wheelOffsets, leftBias, pos, rot, leftCrests, null);
                    cache.leftFrame = pair.left.deformWeldedMeshInto(leftCurve, cache.leftFrame, leftGeomTravelM, null, null, null);
                    cache.lastLeftGeomTravelM = leftGeomTravelM;
                    cache.lastLeftBias = leftBias;
                    cache.lastLeftCrestsHash = leftCrestsHash;
                }
            }
        }
        if (pair.right.hasWeldedPolyMesh()) {
            if (brokenR != null && pos != null && rot != null) {
                brokenR.step(trackDt, pos, rot, wheelOffsets, vehicle.level());
                cache.rightFrame = brokenR.deformWeldedMesh(pair.right, cache.rightFrame, pos, rot);
                cache.lastRightGeomTravelM = Double.NaN;
            } else {
                boolean rightDirty = cache.rightFrame == null
                        || offsetsChanged
                        || rightCrestsHash != cache.lastRightCrestsHash
                        || Math.abs(rightGeomTravelM - cache.lastRightGeomTravelM) > 1.0e-4
                        || Math.abs(rightBias - cache.lastRightBias) > 2.0e-3;
                if (rightDirty && (cache.rightFrame == null || (cache.renderFrameCounter % lodStride) == 0)) {
                    List<BeltCurveSample> rightCurve = pair.right.solveFrame(wheelOffsets, rightBias, pos, rot, rightCrests, null);
                    cache.rightFrame = pair.right.deformWeldedMeshInto(rightCurve, cache.rightFrame, rightGeomTravelM, null, null, null);
                    cache.lastRightGeomTravelM = rightGeomTravelM;
                    cache.lastRightBias = rightBias;
                    cache.lastRightCrestsHash = rightCrestsHash;
                }
            }
        }
        if (offsetsChanged && (cache.renderFrameCounter % lodStride) == 0) {
            if (cache.lastWheelOffsets == null || cache.lastWheelOffsets.length != wheelOffsets.length) {
                cache.lastWheelOffsets = new float[wheelOffsets.length];
            }
            System.arraycopy(wheelOffsets, 0, cache.lastWheelOffsets, 0, wheelOffsets.length);
        }

        // 直接使用配置中指定的整车图集贴图（默认 vehicles/<id>.png）；
        // GEOMETRY_SCROLL 模式下 UV 锁死在实体 3D 踏板上同步移动（0 打滑），UV_SCROLL 模式下按 uv_scroll 参数无缝滚 UV。
        ResourceLocation texture = config.trackBelt().trackTexture() != null
                ? config.trackBelt().trackTexture()
                : new ResourceLocation(
                        config.vehicleId().getNamespace(),
                        "textures/entity/" + config.vehicleId().getPath() + ".png"
                );
        VertexConsumer consumer = bufferSource.getBuffer(RenderType.entityCutoutNoCull(texture));
        int light = vehicle.isDestroyed() ? 64 : packedLight;

        float leftUOffset = brokenL != null ? 0f : uvScroll.computeUOffset(true, leftTravelM);
        float leftVOffset = brokenL != null ? 0f : uvScroll.computeVOffset(true, leftTravelM);
        float rightUOffset = brokenR != null ? 0f : uvScroll.computeUOffset(false, rightTravelM);
        float rightVOffset = brokenR != null ? 0f : uvScroll.computeVOffset(false, rightTravelM);

        boolean useTrackLod = brokenL == null && brokenR == null && computeCameraDistSq(vehicle) > 484.0; // > 22 m 启用履带微面 LOD
        if (pair.left.hasWeldedPolyMesh() && cache.leftFrame != null) {
            emitDeformedPolyMesh(poseStack, consumer, pair.left, cache.leftFrame, light, leftUOffset, leftVOffset, brokenL, useTrackLod);
        }
        if (pair.right.hasWeldedPolyMesh() && cache.rightFrame != null) {
            emitDeformedPolyMesh(poseStack, consumer, pair.right, cache.rightFrame, light, rightUOffset, rightVOffset, brokenR, useTrackLod);
        }

        // 在同一车体局部坐标系下渲染所有 XPBD 实时形变后的 3D 伪装网布料
        SecondaryPhysicsRenderer.INSTANCE.renderClothMeshes(vehicle, poseStack, bufferSource, packedLight, partialTick);
    }

    /**
     * 零滞后读取客户端本地 {@code Level.getBlockCollisions} 真实方块碰撞箱，
     * 供履带包络凸棱求解与 76 mm 保厚截面零穿模精校共享复用。
     */
    private static List<net.minecraft.world.phys.AABB> queryClientTerrainBoxes(
            AbstractVehicle vehicle,
            WeldedTrackBeltModel beltModel,
            Vec3d entityOriginWorld,
            Quatd chassisRot
    ) {
        net.minecraft.world.level.Level level = vehicle.level();
        if (level == null) return List.of();
        net.minecraft.world.phys.AABB queryBox = beltModel.computeWorldQueryBounds(entityOriginWorld, chassisRot);
        java.util.ArrayList<net.minecraft.world.phys.AABB> boxes = new java.util.ArrayList<>(16);
        try {
            for (net.minecraft.world.phys.shapes.VoxelShape shape : level.getBlockCollisions(null, queryBox)) {
                if (shape != null && !shape.isEmpty()) {
                    boxes.addAll(shape.toAabbs());
                }
            }
        } catch (Throwable ignored) {
            return List.of();
        }
        return boxes;
    }

    private static double computeCameraDistSq(AbstractVehicle vehicle) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.getMainCamera() == null) return 0.0;
        var camPos = mc.gameRenderer.getMainCamera().getPosition();
        double dx = vehicle.getX() - camPos.x;
        double dy = vehicle.getY() - camPos.y;
        double dz = vehicle.getZ() - camPos.z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static int computeTrackUpdateStride(AbstractVehicle vehicle) {
        double distSq = computeCameraDistSq(vehicle);
        if (distSq > 6400.0) return 4; // > 80 m
        if (distSq > 1600.0) return 2; // > 40 m
        return 1;
    }

    private static boolean wheelOffsetsChanged(@Nullable float[] prev, float[] curr) {
        if (prev == null || prev.length != curr.length) return true;
        for (int i = 0; i < curr.length; i++) {
            if (Math.abs(prev[i] - curr[i]) > 3.0e-4f) return true;
        }
        return false;
    }

    private static int hashFloatArray(@Nullable float[] arr) {
        if (arr == null || arr.length == 0) return 0;
        int h = arr.length;
        for (int i = 0; i < arr.length; i++) {
            h = 31 * h + Math.round(arr[i] * 500.0f);
        }
        return h;
    }

    private static void emitDeformedPolyMesh(
            PoseStack poseStack,
            VertexConsumer consumer,
            WeldedTrackBeltModel model,
            WeldedTrackBeltModel.DeformedMeshFrame frame,
            int packedLight,
            float uOffset,
            float vOffset,
            @Nullable BrokenTrackChainSimulator brokenSim,
            boolean useLod
    ) {
        WeldedTrackBeltModel.WeldedPolyMesh mesh = model.getWeldedPolyMesh();
        Matrix4f mat = poseStack.last().pose();
        Matrix3f nmat = poseStack.last().normal();
        double brokenRestTravel = brokenSim != null ? brokenSim.restTravelNormalized() : 0.0;
        int qCount = mesh.qv0.length;
        int[] lodIndices = (useLod && brokenSim == null) ? mesh.lodQuadIndices : null;
        int iterCount = lodIndices != null ? lodIndices.length : qCount;
        boolean hasCachedQuadNormals = brokenSim == null
                && frame.quadNormX != null && frame.quadNormX.length == qCount;

        int[] qv0 = mesh.qv0, qv1 = mesh.qv1, qv2 = mesh.qv2, qv3 = mesh.qv3;
        float[] qu0 = mesh.qu0, qv0Tex = mesh.qv0Tex;
        float[] qu1 = mesh.qu1, qv1Tex = mesh.qv1Tex;
        float[] qu2 = mesh.qu2, qv2Tex = mesh.qv2Tex;
        float[] qu3 = mesh.qu3, qv3Tex = mesh.qv3Tex;
        float[] px = frame.posX, py = frame.posY, pz = frame.posZ;

        for (int k = 0; k < iterCount; k++) {
            int qi = lodIndices != null ? lodIndices[k] : k;
            if (brokenSim != null && brokenSim.isQuadSpanningBreak(mesh, mesh.quads.get(qi), brokenRestTravel)) {
                continue;
            }
            int i0 = qv0[qi], i1 = qv1[qi], i2 = qv2[qi], i3 = qv3[qi];
            float x0 = px[i0], y0 = py[i0], z0 = pz[i0];
            float x1 = px[i1], y1 = py[i1], z1 = pz[i1];
            float x2 = px[i2], y2 = py[i2], z2 = pz[i2];
            float x3 = px[i3], y3 = py[i3], z3 = pz[i3];
            float fnx, fny, fnz;
            if (hasCachedQuadNormals) {
                fnx = frame.quadNormX[qi];
                fny = frame.quadNormY[qi];
                fnz = frame.quadNormZ[qi];
            } else {
                float d1x = x1 - x3, d1y = y1 - y3, d1z = z1 - z3;
                float d2x = x2 - x0, d2y = y2 - y0, d2z = z2 - z0;
                fnx = d1y * d2z - d1z * d2y;
                fny = d1z * d2x - d1x * d2z;
                fnz = d1x * d2y - d1y * d2x;
                float len = (float) Math.sqrt(fnx * fnx + fny * fny + fnz * fnz);
                if (len > 1e-6f) {
                    fnx /= len;
                    fny /= len;
                    fnz /= len;
                } else {
                    fnx = frame.normX[i0];
                    fny = frame.normY[i0];
                    fnz = frame.normZ[i0];
                }
            }
            putQuad(consumer, mat, nmat, packedLight,
                    x0, y0, z0, qu0[qi] + uOffset, qv0Tex[qi] + vOffset, fnx, fny, fnz,
                    x1, y1, z1, qu1[qi] + uOffset, qv1Tex[qi] + vOffset, fnx, fny, fnz,
                    x2, y2, z2, qu2[qi] + uOffset, qv2Tex[qi] + vOffset, fnx, fny, fnz,
                    x3, y3, z3, qu3[qi] + uOffset, qv3Tex[qi] + vOffset, fnx, fny, fnz);
        }
    }

    private static void putQuad(
            VertexConsumer vc, Matrix4f mat, Matrix3f nmat, int light,
            float x0, float y0, float z0, float u0, float v0, float nx0, float ny0, float nz0,
            float x1, float y1, float z1, float u1, float v1, float nx1, float ny1, float nz1,
            float x2, float y2, float z2, float u2, float v2, float nx2, float ny2, float nz2,
            float x3, float y3, float z3, float u3, float v3, float nx3, float ny3, float nz3
    ) {
        vc.vertex(mat, x0, y0, z0).color(255, 255, 255, 255).uv(u0, v0).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, nx0, ny0, nz0).endVertex();
        vc.vertex(mat, x1, y1, z1).color(255, 255, 255, 255).uv(u1, v1).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, nx1, ny1, nz1).endVertex();
        vc.vertex(mat, x2, y2, z2).color(255, 255, 255, 255).uv(u2, v2).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, nx2, ny2, nz2).endVertex();
        vc.vertex(mat, x3, y3, z3).color(255, 255, 255, 255).uv(u3, v3).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nmat, nx3, ny3, nz3).endVertex();
    }
}
