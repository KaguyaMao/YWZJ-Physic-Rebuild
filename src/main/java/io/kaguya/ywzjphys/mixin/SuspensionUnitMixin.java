package io.kaguya.ywzjphys.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.SuspensionUnit;

/**
 * 彻底接管受管履带车的 YWZJ 原生 {@link SuspensionUnit}：
 * - 拦截 {@code simulate()} 避免旧射线弹簧干扰；
 * - 拦截 {@code rendersBone()} 返回 {@code false}，让主模型保留原生负重轮骨骼并交由
 *   {@code ContinuousTrackMeshRenderer.prepareBonesBeforeRender} 实时按 Rapier 物理位移与转速驱动；
 * - 拦截 {@code render(...)} 彻底根除 YWZJ 冻死在 {@code minCompression (-0.14 m)} 的假负重轮重复渲染！
 */
@Mixin(value = SuspensionUnit.class, remap = false)
public abstract class SuspensionUnitMixin {

    @Inject(method = "simulate", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$bypassLegacySuspension(CallbackInfo ci) {
        AbstractVehicle vehicle = ((PartUnit<?>) (Object) this).getVehicle();
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        ci.cancel();
    }

    @Inject(method = "rendersBone", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$keepRoadWheelsInMainModel(CallbackInfoReturnable<Boolean> cir) {
        AbstractVehicle vehicle = ((PartUnit<?>) (Object) this).getVehicle();
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        cir.setReturnValue(false);
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$bypassFrozenSuspensionRender(
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            float partialTick,
            CallbackInfo ci
    ) {
        AbstractVehicle vehicle = ((PartUnit<?>) (Object) this).getVehicle();
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        ci.cancel();
    }
}
