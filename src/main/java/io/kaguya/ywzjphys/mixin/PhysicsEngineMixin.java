package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.PhysicsEngine;

@Mixin(value = PhysicsEngine.class, remap = false)
public abstract class PhysicsEngineMixin {
    @Shadow @Final public AbstractVehicle vehicle;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$bypassLegacyPhysicsWhenManaged(Vec3 force, CallbackInfo ci) {
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        // 受管履带车改由 ServerPhysicsWorldManager 的 60 Hz Rapier 多体世界权威解算
        ci.cancel();
    }
}
