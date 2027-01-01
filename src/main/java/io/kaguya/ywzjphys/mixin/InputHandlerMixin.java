package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TrackedGamepad;
import io.kaguya.ywzjphys.client.TracksideCameraController;
import net.minecraft.client.KeyMapping;
import net.minecraftforge.event.TickEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.control.ControlUnit;
import org.ywzj.vehicle.vehicle.control.InputHandler;

@Mixin(value = InputHandler.class, remap = false)
public abstract class InputHandlerMixin {
    @Shadow public static boolean freeCamera;
    @Shadow private static void sendControl(AbstractVehicle tank, ControlUnit control) { throw new AssertionError(); }

    @Inject(method = "checkKey", at = @At("HEAD"))
    private static void ywzjphys$samplePad(TickEvent.ClientTickEvent event, CallbackInfo ci) {
        if (event.phase != TickEvent.Phase.START) return;
        var release = TrackedGamepad.beginTick();
        if (release != null) {
            ControlUnit neutral = new ControlUnit(release);
            neutral.xRot = release.controlUnit.xRot;
            neutral.yRot = release.controlUnit.yRot;
            release.controlUnit.update(neutral);
            sendControl(release, neutral);
        }
    }

    @Inject(method = "checkKey", at = @At(value = "FIELD",
            target = "Lorg/ywzj/vehicle/vehicle/control/InputHandler;freeCamera:Z",
            opcode = 179, shift = At.Shift.AFTER))
    private static void ywzjphys$mergeFreelook(TickEvent.ClientTickEvent event, CallbackInfo ci) {
        freeCamera |= TrackedGamepad.current().freelook();
    }

    @ModifyArg(method = "checkKey", at = @At(value = "INVOKE",
            target = "Lorg/ywzj/vehicle/vehicle/control/ControlUnit;update(Lorg/ywzj/vehicle/vehicle/control/ControlUnit;)V"))
    private static ControlUnit ywzjphys$mergeMovement(ControlUnit control) {
        if (TracksideCameraController.INSTANCE.isSideCameraActive()) {
            // 拍片侧拍机位下 WASD 与左摇杆专用于精调机位位置，不触发载具移动转向
            control.forward = false;
            control.backward = false;
            control.left = false;
            control.right = false;
            return control;
        }
        TrackedGamepad.current().merge(control);
        return control;
    }

    // handleShoot 中的第 0 次 isDown() 为主炮 MAIN_WEAPON_SHOOT，第 1 次为副武器（同轴机枪）SECONDARY_WEAPON_SHOOT。
    // 完整保留 YWZJ 原生射速、冷却、弹药、装填音效与网络发包链路。
    @Group(name = "ywzjphysMainFire", min = 1, max = 1)
    @Redirect(method = "handleShoot", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/KeyMapping;m_90857_()Z", ordinal = 0), require = 0)
    private static boolean ywzjphys$fire(KeyMapping key) {
        return key.isDown() || TrackedGamepad.current().fire();
    }

    @Group(name = "ywzjphysMainFire", min = 1, max = 1)
    @Redirect(method = "handleShoot", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/KeyMapping;isDown()Z", ordinal = 0), require = 0)
    private static boolean ywzjphys$fireDev(KeyMapping key) {
        return key.isDown() || TrackedGamepad.current().fire();
    }

    @Group(name = "ywzjphysSecondaryFire", min = 1, max = 1)
    @Redirect(method = "handleShoot", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/KeyMapping;m_90857_()Z", ordinal = 1), require = 0)
    private static boolean ywzjphys$secondaryFire(KeyMapping key) {
        return key.isDown() || TrackedGamepad.current().secondaryFire();
    }

    @Group(name = "ywzjphysSecondaryFire", min = 1, max = 1)
    @Redirect(method = "handleShoot", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/KeyMapping;isDown()Z", ordinal = 1), require = 0)
    private static boolean ywzjphys$secondaryFireDev(KeyMapping key) {
        return key.isDown() || TrackedGamepad.current().secondaryFire();
    }
}
