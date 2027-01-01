package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TankHud;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** YWZJ gates thermal vision on the CRT state. Skip only its final scanline pass. */
@Pseudo
@Mixin(targets = "org.ywzj.vehicle.client.shader.CrtHandler", remap = false)
public abstract class VehicleCrtMixin {
    @Inject(method = "onRenderLevel", at = @At("HEAD"), cancellable = true)
    private static void ywzjphys$useTankOptics(RenderLevelStageEvent event, CallbackInfo ci) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_LEVEL && TankHud.hideVehicleOverlay()) {
            ci.cancel();
        }
    }
}
