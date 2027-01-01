package io.kaguya.ywzjphys.mixin;

import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.item.RepairToolItem;

/**
 * 拦截 YWZJ 维修工具（{@link RepairToolItem}）对受管载具的维修周期：
 * 保持原版火花粒子、工具耐久消耗与手感的同时，额外按 Squad 优先级同步修复弹药架起火（Cook-off 灭火）、
 * 断履带、损坏引擎、损坏炮塔环并同步模块健康状态。
 */
@Mixin(value = RepairToolItem.class, remap = false)
public abstract class RepairToolItemMixin {

    @Inject(method = {"onUseTick", "m_5929_"}, at = @At("TAIL"))
    private void ywzjphys$repairSquadModules(
            Level level,
            LivingEntity livingEntity,
            ItemStack stack,
            int remainingUseDuration,
            CallbackInfo ci
    ) {
        if (level.isClientSide() || livingEntity == null) {
            return;
        }
        if (livingEntity.tickCount % 2 != 0 || livingEntity.getTicksUsingItem() <= 8) {
            return;
        }
        Vec3 look = livingEntity.getViewVector(1.0f);
        Vec3 eye = livingEntity.getEyePosition();
        Vec3 end = eye.add(look.scale(3.5));
        BlockHitResult blockHit = level.clip(new ClipContext(
                eye, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, livingEntity
        ));
        if (blockHit.getType() != HitResult.Type.MISS) {
            end = blockHit.getLocation();
        }
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
                livingEntity,
                eye,
                end,
                livingEntity.getBoundingBox().expandTowards(look.scale(6.0)).inflate(1.0),
                e -> e instanceof AbstractVehicle,
                50.0
        );
        if (entityHit == null || !(entityHit.getEntity() instanceof AbstractVehicle vehicle)) {
            return;
        }
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
        if (ctrl == null) {
            return;
        }
        // 每 2 tick（0.1 s）修复约 30 HP 模块/车体（总修满 3000 HP 约 10 s，修过 25% 履带/弹药架约 2.5~3.5 s，1:1 对齐 Squad 战地抢修节奏）
        float repairStep = Math.max(25.0f, vehicle.getMaxHealth() / 100.0f);
        ctrl.applySquadRepair(repairStep);
        if (vehicle.getHealth() >= vehicle.getMaxHealth() * 0.98f) {
            VehicleBfArmorAdapter.resetEraMask(vehicle.getId());
        }
    }
}
