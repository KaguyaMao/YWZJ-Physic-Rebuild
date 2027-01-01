package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.ContainerCraft;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

/**
 * 1:1 对齐 SBW VehicleEntity.lerpTo 与 MCSP PlatformStream.lerpTo：
 * 受管载具彻底吞掉 MC 原版 3-tick {@code lerpTo} 线性拉扯，防止与 60 Hz 时间轴打架闪回。
 */
@Mixin(value = ContainerCraft.class, remap = false)
public abstract class ContainerCraftMixin {
    @Shadow protected int lerpSteps;

    @Inject(method = {"lerpTo", "m_6453_"}, at = @At("HEAD"), cancellable = true)
    private void ywzjphys$suppressVanillaLerpTo(
            double x, double y, double z, float yRot, float xRot, int steps, boolean teleport, CallbackInfo ci
    ) {
        if ((Object) this instanceof AbstractVehicle vehicle && YwzjPhysicsRegistry.isManaged(vehicle)) {
            this.lerpSteps = 0;
            ci.cancel();
        }
    }
}
