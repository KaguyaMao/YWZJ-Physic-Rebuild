package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.TracksideCameraController;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

/**
 * 通用受管履带载具视角路由（彻底移除座舱内视角，并为炮手位接入左右履带侧拍电影机位）：
 * <ul>
 *   <li>拦截 {@link LocalVehiclePlayer#switchViewType}，彻底跳过空壳 {@code OPERATOR} 座舱视角，
 *       在炮手位循环接入 {@code 第三人称 → 炮镜 → 左侧履带拍片机位 → 右侧履带拍片机位 → 第三人称}；</li>
 *   <li>侧拍机位激活时，接管 {@code cameraPosition / cameraRotation / cameraRotationO} 返回当帧同源 0 延迟电影机位，
 *       并解耦炮塔自动追踪与鼠标误晃，把方向微调完全交给方向键与手柄右摇杆。</li>
 * </ul>
 */
@Mixin(value = LocalVehiclePlayer.class, remap = false)
public abstract class LocalVehiclePlayerMixin {
    @Shadow public AbstractVehicle vehicle;
    @Shadow public AbstractVehicle.Seat seat;
    @Shadow public LocalVehiclePlayer.ViewType viewType;

    @ModifyVariable(method = "switchViewType", at = @At("HEAD"), argsOnly = true)
    private LocalVehiclePlayer.ViewType ywzjphys$routeSideCameraAndRemoveCabin(LocalVehiclePlayer.ViewType toViewType) {
        LocalVehiclePlayer self = (LocalVehiclePlayer) (Object) this;
        if (!(this.vehicle instanceof TrackedVehicle) || !YwzjPhysicsRegistry.isManaged(this.vehicle)) {
            TracksideCameraController.INSTANCE.deactivate();
            return toViewType;
        }
        return TracksideCameraController.INSTANCE.handleSwitchViewType(self, toViewType);
    }

    @Inject(method = "cameraPosition", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$overrideTracksideCameraPosition(
            PartUnit<?> partUnit,
            float partialTick,
            CallbackInfoReturnable<Vec3> cir
    ) {
        if (!TracksideCameraController.INSTANCE.isActiveFor(this.vehicle)) {
            return;
        }
        Vec3 worldPos = TracksideCameraController.INSTANCE.resolveWorldCameraPosition(this.vehicle, partialTick);
        if (worldPos != null) {
            cir.setReturnValue(worldPos);
        }
    }

    @Inject(method = "cameraRotation", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$overrideTracksideCameraRotation(CallbackInfoReturnable<Quaternionf> cir) {
        if (!TracksideCameraController.INSTANCE.isActiveFor(this.vehicle)) {
            return;
        }
        Quaternionf rot = TracksideCameraController.INSTANCE.resolveWorldCameraRotation(this.vehicle);
        if (rot != null) {
            cir.setReturnValue(rot);
        }
    }

    @Inject(method = "cameraRotationO", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$overrideTracksideCameraRotationO(CallbackInfoReturnable<Quaternionf> cir) {
        if (!TracksideCameraController.INSTANCE.isActiveFor(this.vehicle)) {
            return;
        }
        Quaternionf rot = TracksideCameraController.INSTANCE.resolveWorldCameraRotation(this.vehicle);
        if (rot != null) {
            cir.setReturnValue(rot);
        }
    }

    @Inject(method = "handlePlayerTurn", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$lockMouseTurnInSideCamera(double pYRot, double pXRot, CallbackInfoReturnable<Boolean> cir) {
        // 拍宣传片侧拍机位下屏蔽鼠标误碰抖动，由键盘方向键与手柄右摇杆匀速精调镜头方向
        if (TracksideCameraController.INSTANCE.isActiveFor(this.vehicle)) {
            cir.setReturnValue(true);
        }
    }

    @Redirect(
            method = "tickAim",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/ywzj/vehicle/vehicle/part/WeaponUnit;aim(Lnet/minecraft/world/phys/Vec3;)V"
            ),
            require = 0
    )
    private void ywzjphys$decoupleTurretAimInSideCamera(WeaponUnit weaponUnit, Vec3 targetPos) {
        if (TracksideCameraController.INSTANCE.isActiveFor(this.vehicle)) {
            return;
        }
        weaponUnit.aim(targetPos);
    }
}
