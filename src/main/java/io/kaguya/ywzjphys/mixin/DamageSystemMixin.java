package io.kaguya.ywzjphys.mixin;

import io.github.sweetzonzi.ballistics_framework.api.BFDamageApi;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import io.kaguya.ywzjphys.runtime.VehicleModuleHealth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.DamageSystem;

/**
 * 拦截 YWZJ {@link DamageSystem#hurt}，将受管载具的受击坐标映射到 Squad 3D 模块化装甲分区：
 * - 履带区命中主要损毁左/右履带并衰减传导至主车体的总伤（30%）；
 * - 车尾动力舱命中损毁引擎（归零强制熄火瘫痪）；
 * - 炮塔区命中损毁炮塔环（受损/瘫痪导致转速衰减卡滞）及 M1A2 尾舱弹药架；
 * - 车体中段命中损毁 T-72B3 自动装弹机转盘弹药架（归零触发 20 s Cook-off 起火殉爆）；
 * - 返回调整后的车体总伤害继续走 YWZJ 原生受击音效、命中方向指示与摧毁链路，零侵入原版载具！
 */
@Mixin(value = DamageSystem.class, remap = false)
public abstract class DamageSystemMixin {

    @ModifyVariable(method = "hurt", at = @At("HEAD"), ordinal = 0, argsOnly = true)
    private static float ywzjphys$applySquadModuleDamage(
            float amount,
            DamageSource source,
            float unusedAmount,
            AbstractVehicle vehicle
    ) {
        if (vehicle == null || vehicle.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(vehicle)) {
            return amount;
        }
        // 已由 BallisticsFramework + 3D Blockbench 装甲/部件模型协议管线精确计算完毕：直接放行严禁二次扣减或重复火花！
        if (BFDamageApi.hasContextFor(vehicle)) {
            return amount;
        }
        if (!Float.isFinite(amount) || amount <= 0.05f || vehicle.isDestroyed()) {
            return amount;
        }
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
        if (ctrl == null) {
            return amount;
        }

        Vec3 hitWorld = null;
        if (source != null) {
            hitWorld = source.getSourcePosition();
            if (hitWorld == null) {
                Entity direct = source.getDirectEntity();
                if (direct != null) {
                    hitWorld = direct.position();
                } else {
                    Entity attacker = source.getEntity();
                    if (attacker != null) {
                        hitWorld = attacker.position();
                    }
                }
            }
        }
        boolean explosive = source != null && (
                "ywzj_vehicle.explosion".equals(source.getMsgId())
                        || source.getMsgId().contains("explosion")
        );

        VehicleModuleHealth.DamageOutcome outcome = ctrl.applyLocalizedDamageWorld(hitWorld, amount, explosive);
        return outcome.hullDamageApplied();
    }
}
