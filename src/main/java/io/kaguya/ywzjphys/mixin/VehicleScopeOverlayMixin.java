package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TankHud;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.client.gui.VehicleScopeOverlay;

/**
 * 物理级屏蔽 YWZJ 原生开镜覆盖层（CRT 准星/测距/炮击参数），
 * 彻底杜绝与 Squad 1:1 炮手炮镜和车长电摇位分划产生任何重叠或闪烁。
 */
@Mixin(value = VehicleScopeOverlay.class, remap = false)
public abstract class VehicleScopeOverlayMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
    private void ywzjphys$hideStockScopeOverlay(
            ForgeGui gui, GuiGraphics graphics, float partialTick, int width, int height, CallbackInfo ci
    ) {
        if (TankHud.hideVehicleOverlay()) {
            ci.cancel();
        }
    }
}
