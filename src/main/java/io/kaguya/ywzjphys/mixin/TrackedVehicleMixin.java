package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

@Mixin(value = TrackedVehicle.class, remap = false)
public abstract class TrackedVehicleMixin {

    @Inject(method = "tickMove", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$bypassLegacyTrackedMove(CallbackInfoReturnable<Vec3> cir) {
        TrackedVehicle self = (TrackedVehicle) (Object) this;
        if (!YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        cir.setReturnValue(Vec3.ZERO);
    }
}
