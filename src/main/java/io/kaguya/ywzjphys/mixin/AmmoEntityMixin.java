package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter;
import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter.ImpactFlowAction;
import io.kaguya.ywzjphys.ballistics.BallisticsTrajectoryBridge;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.weapon.AmmoEntity;
import org.ywzj.vehicle.util.EntityUtil;

/**
 * 拦截 YWZJ {@link AmmoEntity#tickHit} 命中受管 3D 装甲载具的伤害结算：
 * <ul>
 *   <li>对步兵与未接管原版载具：原样转发 {@link EntityUtil#hurt}，100% 保留原版行为与命中提示；</li>
 *   <li>对受管 3D 装甲载具：路由至 {@link VehicleBfArmorAdapter#handleAmmoEntityImpact} 走完整
 *       {@code BallisticsFramework} 协议管线（3D 旋转 OBB 穿透、临界跳弹、过口径碾压、独立 ERA 爆轰消耗、
 *       SLAT 格栅切破引信与内部破片锥模块毁伤）；</li>
 *   <li>当发生真实物理跳弹、背甲过穿或擦空 AABB 缝隙时，取消本次销毁与爆炸，使炮弹带着真实物理反射/出射速度继续飞行！</li>
 * </ul>
 */
@Mixin(value = AmmoEntity.class, remap = false)
public abstract class AmmoEntityMixin {
    @Shadow
    private boolean discard;

    @Unique
    private boolean ywzjphys$keepFlyingThisTick;

    @Inject(method = "tickHit", at = @At("HEAD"))
    private void ywzjphys$resetKeepFlyingFlag(CallbackInfo ci) {
        this.ywzjphys$keepFlyingThisTick = false;
    }

    @Redirect(
            method = "tickHit",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/ywzj/vehicle/util/EntityUtil;hurt(Lnet/minecraft/world/damagesource/DamageSource;Lnet/minecraft/world/entity/Entity;F)V"
            )
    )
    private void ywzjphys$routeArmorImpactThroughBallisticsFramework(DamageSource source, Entity target, float rawDamage) {
        AmmoEntity self = (AmmoEntity) (Object) this;
        if (target instanceof AbstractVehicle vehicle && VehicleBfArmorAdapter.hasManagedArmorModel(vehicle)) {
            Vec3 hitPos = source != null && source.getSourcePosition() != null
                    ? source.getSourcePosition()
                    : self.position();
            ImpactFlowAction action = VehicleBfArmorAdapter.handleAmmoEntityImpact(self, vehicle, source, hitPos);
            if (action == ImpactFlowAction.CONSUMED_KEEP_FLYING) {
                this.ywzjphys$keepFlyingThisTick = true;
                return;
            }
            if (action == ImpactFlowAction.CONSUMED_DISCARD) {
                return;
            }
        }
        EntityUtil.hurt(source, target, rawDamage);
    }

    @Inject(
            method = "tickHit",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/ywzj/vehicle/util/EntityUtil;hurt(Lnet/minecraft/world/damagesource/DamageSource;Lnet/minecraft/world/entity/Entity;F)V",
                    shift = At.Shift.AFTER
            ),
            cancellable = true
    )
    private void ywzjphys$preserveRicochetOrOverpenProjectile(CallbackInfo ci) {
        if (this.ywzjphys$keepFlyingThisTick) {
            this.ywzjphys$keepFlyingThisTick = false;
            this.discard = false;
            ci.cancel();
        }
    }

    @Inject(method = {"tick", "m_8119_"}, at = @At("TAIL"))
    private void ywzjphys$cleanupRemovedProjectileState(CallbackInfo ci) {
        AmmoEntity self = (AmmoEntity) (Object) this;
        if (self.isRemoved() || this.discard) {
            BallisticsTrajectoryBridge.removeState(self.getId());
        }
    }
}
