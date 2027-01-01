package io.kaguya.ywzjphys.mixin;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.mojang.blaze3d.vertex.PoseStack;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.client.ContinuousTrackMeshRenderer;
import io.kaguya.ywzjphys.client.F6PhysicsDebugRenderer;
import io.kaguya.ywzjphys.client.VehicleGpuBatchRenderer;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.all.AllKeys;
import org.ywzj.vehicle.client.render.entity.vehicle.VehicleRender;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;

@Mixin(value = VehicleRender.class)
public abstract class VehicleRenderMixin<T extends AbstractVehicle> extends EntityRenderer<T> {

    protected VehicleRenderMixin(EntityRendererProvider.Context ctx) {
        super(ctx);
    }

    /**
     * 100+ 多载具视锥与超距硬剔除：
     * 对位于视锥外（带 1.8 m 炮管安全外扩）或超出 {@link VehicleGpuBatchRenderer#MAX_RENDER_DISTANCE_M} 的受管载具直接拒绝进入渲染循环，
     * 避免镜头背对载具群时依然执行数百次渲染准备与动画计算。
     */
    @Override
    public boolean shouldRender(T vehicle, Frustum frustum, double camX, double camY, double camZ) {
        if (YwzjPhysicsRegistry.isManaged(vehicle)) {
            double dx = vehicle.getX() - camX;
            double dy = vehicle.getY() - camY;
            double dz = vehicle.getZ() - camZ;
            if (dx * dx + dy * dy + dz * dz > VehicleGpuBatchRenderer.MAX_RENDER_DISTANCE_SQ) {
                return false;
            }
            AABB cullBox = vehicle.getBoundingBoxForCulling().inflate(1.8);
            return frustum.isVisible(cullBox);
        }
        return super.shouldRender(vehicle, frustum, camX, camY, camZ);
    }

    private static boolean isHitboxDebugVisibleFor(AbstractVehicle vehicle) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return false;
        if (mc.getEntityRenderDispatcher().shouldRenderHitBoxes()) {
            return true;
        }
        return vehicle == LocalVehiclePlayer.instance.vehicle
                && AllKeys.INSPECT_VEHICLE != null
                && AllKeys.INSPECT_VEHICLE.isDown();
    }

    /**
     * 100+ 载具主渲染高速通道：
     * 对静止近景车（LOD0 GPU VBO）、中景车（LOD1 GPU VBO，-75% 面数）和远景车（LOD2 GPU VBO，-88% 面数）
     * 直接由 {@link VehicleGpuBatchRenderer} 提交常驻显存共享 VBO 并短路原生逐顶点 CPU 渲染与 MAE 动画混合！
     */
    @Inject(
            method = "render(Lorg/ywzj/vehicle/entity/vehicle/AbstractVehicle;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void ywzjphys$tryGpuBatchOrLodRender(
            AbstractVehicle vehicle,
            float entityYaw,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            CallbackInfo ci
    ) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        if (VehicleGpuBatchRenderer.INSTANCE.tryRenderManagedVehicle(vehicle, partialTick, poseStack, bufferSource, packedLight)) {
            if (isHitboxDebugVisibleFor(vehicle)) {
                VehicleRender.renderHitbox(vehicle, poseStack, bufferSource);
            }
            ci.cancel();
        }
    }

    /**
     * 在绘制 YWZJ OBB 与 F3+B 框之前：
     * 1. 未开 F3+B 且未按检视键时直接 O(1) 短路取消，彻底消除 100 车每帧 100 次无意义的 {@code bufferSource.getBuffer(lines())} 与 {@code ArrayList} 分配！
     * 2. 开启调试线框时才同步当帧 {@code frameSnapshot} 与 OBB，保证 0 mm 贴合。
     */
    @Inject(method = "renderHitbox", at = @At("HEAD"), cancellable = true, remap = false)
    private static void ywzjphys$syncHitboxBeforeRender(
            AbstractVehicle vehicle,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            CallbackInfo ci
    ) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        if (!isHitboxDebugVisibleFor(vehicle)) {
            ci.cancel();
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap != null) {
            ClientTrackedStateStore.applyPoseToVehicleEntity(vehicle, snap, true);
        }
    }

    @Inject(method = "applyVehicleRotation", at = @At("HEAD"), cancellable = true, remap = false)
    private static void ywzjphys$applySlerpVehicleRotation(
            AbstractVehicle vehicle,
            float partialTick,
            PoseStack poseStack,
            CallbackInfo ci
    ) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap == null) {
            return;
        }
        double entityRenderX = Mth.lerp(partialTick, vehicle.xOld, vehicle.getX());
        double entityRenderY = Mth.lerp(partialTick, vehicle.yOld, vehicle.getY());
        double entityRenderZ = Mth.lerp(partialTick, vehicle.zOld, vehicle.getZ());
        Vec3 center = vehicle.centerOffset;
        Quatd q = snap.getRotation();
        Vec3d smoothYwzjPos = io.kaguya.ywzjphys.runtime.TrackedVehicleController.toYwzjEntityPos(snap.getPosition(), q, center);
        double dx = smoothYwzjPos.getX() - entityRenderX;
        double dy = smoothYwzjPos.getY() - entityRenderY;
        double dz = smoothYwzjPos.getZ() - entityRenderZ;
        if (Math.abs(dx) > 1e-6 || Math.abs(dy) > 1e-6 || Math.abs(dz) > 1e-6) {
            poseStack.translate(dx, dy, dz);
        }

        boolean hasCenterOffset = center != null
                && (Math.abs(center.x) > 1e-6 || Math.abs(center.y) > 1e-6 || Math.abs(center.z) > 1e-6);
        if (hasCenterOffset) {
            poseStack.translate(center.x, center.y, center.z);
        }
        Quaternionf jomlQ = new Quaternionf((float) q.getX(), (float) q.getY(), (float) q.getZ(), (float) q.getW());
        poseStack.mulPose(jomlQ);
        if (hasCenterOffset) {
            poseStack.translate(-center.x, -center.y, -center.z);
        }
        ci.cancel();
    }

    @Inject(method = "applyAnimationPose", at = @At("TAIL"), remap = false)
    private static void ywzjphys$prepareContinuousTrackBones(
            AbstractVehicle vehicle,
            float partialTick,
            BakedModelInstance modelInstance,
            boolean isCabinView,
            CallbackInfo ci
    ) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        if (isCabinView) {
            ContinuousTrackMeshRenderer.INSTANCE.applyBarrelRecoilOnly(vehicle, modelInstance);
            return;
        }
        ContinuousTrackMeshRenderer.INSTANCE.prepareBonesBeforeRender(vehicle, modelInstance, partialTick);
    }

    /**
     * 1:1 复刻 SBW F6 车体刚体同源零错位渲染：
     * 在 {@code VehicleRender.render()} 仍处于本帧已应用 {@code frameSnapshot} 的车体局部 {@code PoseStack} 内
     * 绘制 F6 黄色车体 OBB 与绿/白负重轮/导轮圆柱，保证相对偏差恒为 0.000 m / 0.000 ms！
     */
    @Inject(
            method = "render(Lorg/ywzj/vehicle/entity/vehicle/AbstractVehicle;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/ywzj/vehicle/entity/vehicle/AbstractVehicle;getDecorationUnits()Ljava/util/Map;"
            ),
            remap = false
    )
    private void ywzjphys$renderSameFrameF6LocalBodies(
            AbstractVehicle vehicle,
            float entityYaw,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            CallbackInfo ci
    ) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        if (!F6PhysicsDebugRenderer.isDebugActiveFor(vehicle.getId())) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        F6PhysicsDebugRenderer.renderVehicleLocalBodies(vehicle, poseStack, bufferSource, snap);
    }
}
