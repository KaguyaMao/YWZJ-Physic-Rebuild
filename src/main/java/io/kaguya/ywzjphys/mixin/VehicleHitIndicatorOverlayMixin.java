package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TankHud;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.client.gui.VehicleHitIndicatorOverlay;

/** YWZJ listens to the vanilla crosshair even when that overlay was cancelled. */
@Mixin(value = VehicleHitIndicatorOverlay.class, remap = false)
public abstract class VehicleHitIndicatorOverlayMixin {
    @Inject(method = "renderHitMarker", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ywzjphys$hideHitMarker(GuiGraphics graphics, float partialTick, CallbackInfo ci) {
        if (TankHud.hideVehicleOverlay()) ci.cancel();
    }
}
