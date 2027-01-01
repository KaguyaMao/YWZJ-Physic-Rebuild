package io.kaguya.ywzjphys.api;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import io.kaguya.ywzjphys.runtime.VehicleEngineState;
import io.kaguya.ywzjphys.runtime.VehicleModuleHealth;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

/**
 * 通用载具 60 Hz 多体物理控制器公开契约（屏蔽具体车型与底盘类型，供履带/轮式/航空/舰船统一扩展）。
 */
public interface VehiclePhysicsController {
    /** 关联的 YWZJ 载具实体。 */
    AbstractVehicle getEntity();

    /** 载具数据注册 ID（如 {@code es_vehicle:m1a2}）。 */
    ResourceLocation getVehicleId();

    /** 当前控制器使用的物理动力学模型类型。 */
    VehiclePhysicsModel getPhysicsModel();

    /** 完整物理数据包配置。 */
    TrackedPhysicsConfig getConfig();

    /** 模块化血量与装甲分区状态机。 */
    VehicleModuleHealth getModuleHealth();

    /** 引擎开关与启停状态机。 */
    VehicleEngineState getEngineState();

    /** 查询实体是否仍在所属世界存活。 */
    boolean isEntityAliveInLevel();

    /** 运行期微调指定轮位/悬挂部位的刚度与阻尼；硬悬挂 (RIGID) 禁止调整并抛出异常。 */
    boolean tuneWheelSuspension(String wheelId, @Nullable Double stiffnessOverride, @Nullable Double dampingOverride);

    /** 结算一次局部装甲受击伤害。 */
    VehicleModuleHealth.DamageOutcome applyLocalizedModuleDamage(@Nullable Vec3d localHit, float rawDamage, boolean explosive);

    /** 立即销毁底层 Rapier 多体刚体与局部地形资源（幂等）。 */
    void destroy();
}
