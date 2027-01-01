package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.audio.VehicleSound;
import org.ywzj.vehicle.client.resource.ClientAssetsManager;
import org.ywzj.vehicle.client.resource.vehicle.BaseDisplay;
import org.ywzj.vehicle.custom.weapon.data.BaseVehicleWeaponData;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;

import java.util.Map;

/**
 * 客户端受管载具武器装填开始音效钩子：
 * YWZJ 原生 {@code setReloadTime} 仅在装填结束瞬间播放 {@code sounds.reload}；
 * 本钩子针对 Opt-in 接管载具读取武器显示配置中的 {@code sounds.reload_start}，
 * 在换弹开始瞬间（{@code reloadTime <= 0 -> > 0}）于炮塔位置播放跟随载具的装填过程原声
 * （如 M1A2 手工填弹、T-72B3 AZ 自动装弹机运转、同轴机枪更换弹箱），
 * 随后在装填完成时无缝衔接原生 {@code sounds.reload}（如装填手 "UP!" 或炮闩闭锁音）。
 * 绝不触碰任何未接管的 {@code ywzj_vehicle:*} 原版载具。
 */
@Mixin(value = AbstractVehicleWeapon.class, remap = false)
public abstract class AbstractVehicleWeaponMixin {
    @Shadow
    protected AbstractVehicle vehicle;

    @Shadow
    protected int reloadTime;

    @Shadow
    public abstract BaseVehicleWeaponData getData();

    @Shadow
    public abstract WeaponUnit getWeaponUnit();

    @Inject(method = "setReloadTime", at = @At("HEAD"))
    private void ywzjphys$playReloadStartSound(int newReloadTime, CallbackInfo ci) {
        if (this.reloadTime > 0 || newReloadTime <= 0) {
            return;
        }
        AbstractVehicle v = this.vehicle;
        if (v == null || !v.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(v)) {
            return;
        }
        BaseVehicleWeaponData data = this.getData();
        if (data == null || data.getWeaponId() == null) {
            return;
        }
        SoundEvent reloadStartSound = ClientAssetsManager.INSTANCE
                .getWeaponDisplay(data.getWeaponId())
                .map(BaseDisplay::getSoundEvents)
                .map(map -> map.get("reload_start"))
                .orElse(null);
        if (reloadStartSound == null) {
            return;
        }
        WeaponUnit unit = this.getWeaponUnit();
        Vec3 relPos = unit != null
                ? unit.worldPivotPosition().subtract(v.position())
                : Vec3.ZERO;
        new VehicleSound(reloadStartSound, relPos, 1.0f, 2.0f, 1.0f, false, 0, false, false, v.getId()).play();
    }
}
