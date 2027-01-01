package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

/**
 * 接管受管履带载具主炮塔在 {@link WeaponUnit#tickRot()} 中的原生 20 Hz {@code <5°} 伪稳定器：
 * <ul>
 *   <li>服务端：统一屏蔽原生伪稳像，完全由 60 Hz Rapier 真物理双轴稳定器与多体关节伺服驱动，零抢控；</li>
 *   <li>客户端：与服务端同步的 {@code statusFlags} 稳定器开关及炮塔环战损状态严格联动，
 *       关闭稳定器（MANUAL）或炮塔瘫痪时立即关闭客户端稳像补偿，使车身起伏真实传递至炮镜视野。</li>
 * </ul>
 */
@Mixin(value = WeaponUnit.class, remap = false)
public abstract class WeaponUnitMixin {

    @Redirect(
            method = "tickRot",
            at = @At(
                    value = "FIELD",
                    target = "Lorg/ywzj/vehicle/vehicle/part/WeaponUnit;withStabilizer:Z",
                    opcode = Opcodes.GETFIELD
            )
    )
    private boolean ywzjphys$gateNativeStabilizer(WeaponUnit self) {
        AbstractVehicle vehicle = self.getVehicle();
        if (vehicle == null || !YwzjPhysicsRegistry.isManaged(vehicle) || !"turret".equals(self.getId())) {
            return self.withStabilizer();
        }
        if (!vehicle.level().isClientSide()) {
            // 服务端受管主炮塔由 60 Hz 物理双轴稳定器权威接管，彻底关闭原生 20 Hz <5° 伪稳像
            return false;
        }
        ClientTrackedStateStore.ClientTrackEntry entry = ClientTrackedStateStore.INSTANCE.getEntry(vehicle.getId());
        if (entry == null) {
            return self.withStabilizer();
        }
        return self.withStabilizer() && entry.isStabilizerOn() && !entry.isTurretDisabled() && vehicle.hasPower();
    }
}
