package io.kaguya.ywzjphys.mixin;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.github.sweetzonzi.ballistics_framework.api.ArmorLevel;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageContext;
import io.github.sweetzonzi.ballistics_framework.api.BFHurtTarget;
import io.github.sweetzonzi.ballistics_framework.api.PenetrationResult;
import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Implements;
import org.spongepowered.asm.mixin.Interface;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

@Mixin(value = AbstractVehicle.class, remap = false)
@Implements(@Interface(iface = BFHurtTarget.class, prefix = "ywzjphys_bf$"))
public abstract class AbstractVehicleMixin {

    private static final String MODULE_HEALTH_NBT_KEY = "YwzjPhysModuleHealth";

    @Inject(method = {"tick", "m_8119_"}, at = @At("HEAD"))
    private void ywzjphys$ensureManagedRegistered(CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (!YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        if (!self.level().isClientSide() && self instanceof TrackedVehicle tracked) {
            ServerPhysicsWorldManager.INSTANCE.getOrCreateController(tracked);
        }
    }

    /**
     * 监听 YWZJ 原生 toggleEngine（如键盘默认引擎键或 NBT 读取），将玩家意愿同步到 Squad 引擎状态机，
     * 并在内部同步时通过重入保护避免死循环。
     */
    @Inject(method = "toggleEngine", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$routeEngineToggleToStateMachine(Boolean on, CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(self);
        if (ctrl == null || ctrl.isSyncingEngineEntityFlag()) {
            return;
        }
        if (on == null) {
            ctrl.requestToggleEngine();
        } else {
            ctrl.setEngineCommand(on);
        }
        ci.cancel();
    }

    /** 持久化受管载具的 Squad 模块化血量到实体 NBT。 */
    @Inject(method = {"addAdditionalSaveData", "m_7380_"}, at = @At("TAIL"))
    private void ywzjphys$saveModuleHealthNbt(CompoundTag tag, CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(self);
        if (ctrl != null) {
            tag.put(MODULE_HEALTH_NBT_KEY, ctrl.moduleHealth().saveNbt());
        } else {
            CompoundTag pending = ServerPhysicsWorldManager.INSTANCE.peekPendingModuleNbt(self.getUUID());
            if (pending != null) {
                tag.put(MODULE_HEALTH_NBT_KEY, pending.copy());
            }
        }
    }

    /** 从实体 NBT 恢复受管载具的 Squad 模块化血量。 */
    @Inject(method = {"readAdditionalSaveData", "m_7378_"}, at = @At("TAIL"))
    private void ywzjphys$loadModuleHealthNbt(CompoundTag tag, CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (self.level().isClientSide() || !tag.contains(MODULE_HEALTH_NBT_KEY, 10)) {
            return;
        }
        CompoundTag modTag = tag.getCompound(MODULE_HEALTH_NBT_KEY);
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(self);
        if (ctrl != null) {
            ctrl.moduleHealth().loadNbt(modTag);
        } else {
            ServerPhysicsWorldManager.INSTANCE.stashModuleNbt(self.getUUID(), modTag);
        }
    }

    /**
     * 禁止受管载具在服务端或客户端执行 MC 原版 {@code move(MoverType.SELF, deltaMovement)}：
     * 物理位移与地形碰撞完全由 60 Hz Rapier 多体世界权威接管，彻底消除三方互扯。
     */
    @Inject(method = "aiStep", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$bypassLegacyAiStepMove(CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (YwzjPhysicsRegistry.isManaged(self)) {
            ci.cancel();
        }
    }

    /**
     * 客户端受管载具屏蔽 MC 原版 3-tick {@code lerpSteps} / {@code lerpRotSteps} 拉扯，
     * 同时消费 20 Hz 真实车身旋转增量调用 {@code afterVehicleRot} 保持乘客平滑随车旋转，并刷新 OBB！
     */
    @Inject(method = "tickPosAndRot", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$applySmoothClientPosAndRot(CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (!self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(self.getId());
        if (snap == null) {
            return;
        }
        ClientTrackedStateStore.applyTickPoseIfDirty(self, snap);
        float[] deltaRot = ClientTrackedStateStore.INSTANCE.consumeTickRotationDelta(self.getId());
        if (Math.abs(deltaRot[0]) > 1e-4f || Math.abs(deltaRot[1]) > 1e-4f || Math.abs(deltaRot[2]) > 1e-4f) {
            try {
                self.afterVehicleRot(deltaRot[0], deltaRot[1], deltaRot[2]);
            } catch (Throwable ignored) {
            }
        }
        ci.cancel();
    }

    /**
     * 百车同屏客户端减负：距主相机 &gt; 64 m 且非本地乘坐的受管载具短路 YWZJ 原生音频/粒子每 tick 轮询，
     * 避免 100 辆远距载具每 tick 持续分配 OBB 轴数组与 OpenAL 音源检查。
     */
    @Inject(method = "tickSound", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$cullDistantManagedSound(CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (self.level().isClientSide() && YwzjPhysicsRegistry.isManaged(self)
                && ClientTrackedStateStore.isDistantClientVehicle(self, 64.0 * 64.0)) {
            ci.cancel();
        }
    }

    @Inject(method = "tickParticle", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$cullDistantManagedParticle(CallbackInfo ci) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (self.level().isClientSide() && YwzjPhysicsRegistry.isManaged(self)
                && ClientTrackedStateStore.isDistantClientVehicle(self, 64.0 * 64.0)) {
            ci.cancel();
        }
    }

    @Inject(method = "position(F)Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$unifiedCameraPosition(float partialTick, CallbackInfoReturnable<Vec3> cir) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (!self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(self.getId());
        if (snap != null) {
            Vec3d p = snap.getPosition();
            cir.setReturnValue(new Vec3(p.getX(), p.getY(), p.getZ()));
        }
    }

    @Inject(method = "rotYXZ(F)Lorg/joml/Quaternionf;", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$unifiedCameraRotationPartial(float partialTick, CallbackInfoReturnable<Quaternionf> cir) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (!self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(self.getId());
        if (snap != null) {
            Quatd q = snap.getRotation();
            cir.setReturnValue(new Quaternionf((float) q.getX(), (float) q.getY(), (float) q.getZ(), (float) q.getW()));
        }
    }

    @Inject(method = "rotYXZ()Lorg/joml/Quaternionf;", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$unifiedCameraRotation(CallbackInfoReturnable<Quaternionf> cir) {
        AbstractVehicle self = (AbstractVehicle) (Object) this;
        if (!self.level().isClientSide() || !YwzjPhysicsRegistry.isManaged(self)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(self.getId());
        if (snap != null) {
            Quatd q = snap.getRotation();
            cir.setReturnValue(new Quaternionf((float) q.getX(), (float) q.getY(), (float) q.getZ(), (float) q.getW()));
        }
    }

    // ==================== BallisticsFramework BFHurtTarget 协议实现（仅受管 3D 装甲载具生效） ====================
    // 使用 @Implements(prefix = "ywzjphys_bf$") 确保运行期 SRG 环境下同时生成 BFHurtTarget.hurt(DamageSource, float)Z，
    // 并在内部委托给经 ForgeGradle 重混淆为 m_6469_ 的 AbstractVehicle.hurt，杜绝 SRG 与协议接口同名错位导致的 AbstractMethodError！

    public ArmorLevel ywzjphys_bf$getArmorLevel(BFDamageContext ctx) {
        return VehicleBfArmorAdapter.getArmorLevel((AbstractVehicle) (Object) this, ctx);
    }

    public float ywzjphys_bf$getRHA(BFDamageContext ctx) {
        return VehicleBfArmorAdapter.getRHA((AbstractVehicle) (Object) this, ctx);
    }

    public float ywzjphys_bf$modifyPenetration(BFDamageContext ctx) {
        return VehicleBfArmorAdapter.modifyPenetration((AbstractVehicle) (Object) this, ctx);
    }

    public PenetrationResult ywzjphys_bf$resolvePenetration(BFDamageContext ctx) {
        return VehicleBfArmorAdapter.resolvePenetration((AbstractVehicle) (Object) this, ctx);
    }

    public float ywzjphys_bf$calculateFinalDamage(BFDamageContext ctx, PenetrationResult result) {
        return VehicleBfArmorAdapter.calculateFinalDamage((AbstractVehicle) (Object) this, ctx, result);
    }

    public boolean ywzjphys_bf$hurt(DamageSource source, float amount) {
        return ((AbstractVehicle) (Object) this).hurt(source, amount);
    }

    public void ywzjphys_bf$afterHurt(BFDamageContext ctx, PenetrationResult result, float finalDamage) {
        VehicleBfArmorAdapter.afterHurt((AbstractVehicle) (Object) this, ctx, result, finalDamage);
    }

    @Nullable
    public BFDamageContext ywzjphys_bf$createContextFromVanilla(DamageSource source, float amount) {
        return VehicleBfArmorAdapter.createContextFromVanilla((AbstractVehicle) (Object) this, source, amount);
    }
}
