package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.ballistics.BallisticsTrajectoryBridge;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.weapon.BulletEntity;

/**
 * 将 YWZJ {@link BulletEntity} 无缝接入 {@code BallisticsFramework} 物理融合外弹道引擎：
 * - 仅对数据包 {@code data/.../ywzj_physic_rebuild/ballistics/*.json} 中已注册的武器生效，
 *   对未声明的原版武器 100% 透传零侵入；
 * - 开火瞬间应用归零仰角补偿、标定初速与 Rapier 车体实时 6-DOF 线速度叠加；
 * - 每 tick 采用与 {@code RealisticTrajectory} 完全同构的 SI 制二次空气阻力 + 重力 2-substep 半隐式欧拉步进，
 *   使真实弹着点与 7 型主战坦克炮镜分划测距刻线精准重合。
 */
@Mixin(value = BulletEntity.class, remap = false)
public abstract class BulletEntityMixin {

    @Inject(method = "shoot", at = @At("TAIL"))
    private void ywzjphys$applyRealisticLaunch(
            AbstractVehicle vehicle,
            Component name,
            Vec3 pos,
            float xRot,
            float yRot,
            float velocity,
            float inaccuracy,
            LivingEntity shooter,
            CallbackInfo ci
    ) {
        BulletEntity self = (BulletEntity) (Object) this;
        BallisticsTrajectoryBridge.onBulletShot(self, vehicle, pos, xRot, yRot);
    }

    @Inject(method = "tickMove", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$stepRealisticTrajectory(CallbackInfo ci) {
        BulletEntity self = (BulletEntity) (Object) this;
        if (BallisticsTrajectoryBridge.stepManagedBulletTick(self)) {
            ci.cancel();
        }
    }
}
