package io.kaguya.ywzjphys.runtime;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.api.event.VehicleFireEvent;
import org.ywzj.vehicle.custom.weapon.data.BaseVehicleWeaponData;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;

import java.lang.reflect.Method;

/**
 * 监听 YWZJ 载具全武器开火事件（主炮 APFSDS / HEAT-HE-HESH、同轴 7.62mm / 车长 12.7mm 机枪、烟幕弹发射器）：
 * 1. 精确采集当前开火 {@link WeaponUnit} 的实时发射枪口/发射筒世界坐标与射击方向；
 * 2. 经由 {@link TrackedVehicleController} 触发分级 GHPC 开火特效与 SBW 同源 60 Hz 物理后坐力。
 */
public final class WeaponRecoilEventHandler {
    public static final WeaponRecoilEventHandler INSTANCE = new WeaponRecoilEventHandler();

    private static volatile boolean boltMethodResolved = false;
    private static volatile @Nullable Method cachedWorldCurrentBoltPosMethod = null;

    private WeaponRecoilEventHandler() {}

    @SubscribeEvent
    public void onVehicleFirePost(VehicleFireEvent.Post event) {
        if (event.isClientSide()) {
            return;
        }
        AbstractVehicle vehicle = event.getVehicle();
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
        if (ctrl == null) {
            return;
        }
        AbstractVehicleWeapon<?> weapon = event.getWeapon();
        BaseVehicleWeaponData data = weapon != null ? weapon.getData() : null;
        ResourceLocation weaponId = data != null ? data.getWeaponId() : null;
        double fallbackCaliberMm = (data != null && data.getCaliber() != null && data.getCaliber() > 0f)
                ? data.getCaliber().doubleValue()
                : -1.0;
        double fallbackVelBlocksPerTick = data != null ? data.getVelocity() : -1.0;
        double fallbackRecoil = data != null ? data.getRecoil() : -1.0;

        Vec3 boltPosWorld = null;
        Vec3 fireDirWorld = null;
        WeaponUnit unit = weapon != null ? weapon.getWeaponUnit() : null;
        if (unit != null) {
            boltPosWorld = resolveBoltWorldPos(unit);
            try {
                Vec3 wv = unit.worldVec(unit.getXRot(), unit.getYRot());
                if (wv != null && wv.lengthSqr() > 1.0e-6) {
                    fireDirWorld = wv.normalize();
                }
            } catch (Throwable ignored) {}
        }

        ctrl.queueWeaponRecoil(
                weaponId,
                fallbackCaliberMm,
                fallbackVelBlocksPerTick,
                fallbackRecoil,
                boltPosWorld,
                fireDirWorld
        );
    }

    @Nullable
    private static Vec3 resolveBoltWorldPos(WeaponUnit unit) {
        if (!boltMethodResolved) {
            boltMethodResolved = true;
            try {
                Method m = WeaponUnit.class.getMethod("worldCurrentBoltPosition");
                m.setAccessible(true);
                cachedWorldCurrentBoltPosMethod = m;
            } catch (Throwable ignored) {
                cachedWorldCurrentBoltPosMethod = null;
            }
        }
        Method m = cachedWorldCurrentBoltPosMethod;
        if (m != null) {
            try {
                Object res = m.invoke(unit);
                if (res instanceof Vec3 v && v.lengthSqr() > 1.0e-6) {
                    return v;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Vec3 pivot = unit.worldPivotPosition();
            if (pivot != null && pivot.lengthSqr() > 1.0e-6) {
                return pivot;
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
