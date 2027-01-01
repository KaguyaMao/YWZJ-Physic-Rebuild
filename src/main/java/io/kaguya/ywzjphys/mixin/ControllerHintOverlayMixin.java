package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TankHud;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Controllable 0.21.9 builds the walking hints in tick() without firing GATHER_ACTIONS. */
@Pseudo
@Mixin(targets = "com.mrcrayfish.controllable.client.overlay.ActionHintOverlay", remap = false)
public abstract class ControllerHintOverlayMixin {
    @Inject(method = "isVisible", at = @At("HEAD"), cancellable = true, require = 0)
    private void ywzjphys$hideWalkingHints(CallbackInfoReturnable<Boolean> result) {
        if (Minecraft.getInstance().screen == null && TankHud.currentTank() != null) {
            result.setReturnValue(false);
        }
    }
}
