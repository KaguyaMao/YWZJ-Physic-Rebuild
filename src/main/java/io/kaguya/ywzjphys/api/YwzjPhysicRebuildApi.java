package io.kaguya.ywzjphys.api;

import cn.solarmoon.spark_core.physics.vehicle.recoil.DerivedBarrelRecoil;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilFormula;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilSpec;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

import java.util.Optional;
import java.util.Set;

/**
 * YWZJ-Physic-Rebuild 对外开放的通用载具物理 API 门面（参考 SuperbWarfare {@code VehiclePhysicsApi} 设计）。
 *
 * 所有方法均面向通用 {@link AbstractVehicle} 与 {@link ResourceLocation}，屏蔽具体车型与底层物理后端细节，
 * 供任意附属模组与脚本安全调用。
 */
public final class YwzjPhysicRebuildApi {
    private YwzjPhysicRebuildApi() {}

    /** 判断载具实体是否被 YWZJ-Physic-Rebuild 接管；未接管载具 100% 保持 YWZJ 原版行为。 */
    public static boolean isManaged(@Nullable AbstractVehicle vehicle) {
        return YwzjPhysicsRegistry.isManaged(vehicle);
    }

    /** 判断指定载具 ID 是否已启用物理接管。 */
    public static boolean isManagedId(@Nullable ResourceLocation vehicleId) {
        return YwzjPhysicsRegistry.isManagedId(vehicleId);
    }

    /** 解析载具实体对应的物理动力学模型（未接管时返回 {@link VehiclePhysicsModel#NONE}）。 */
    public static VehiclePhysicsModel resolveModel(@Nullable AbstractVehicle vehicle) {
        return YwzjPhysicsRegistry.resolveModel(vehicle);
    }

    /** 解析指定载具 ID 对应的物理动力学模型。 */
    public static VehiclePhysicsModel resolveModel(@Nullable ResourceLocation vehicleId) {
        return YwzjPhysicsRegistry.resolveModel(vehicleId);
    }

    /** 查询指定载具 ID 的物理数据包配置。 */
    public static Optional<TrackedPhysicsConfig> getConfig(@Nullable ResourceLocation vehicleId) {
        return YwzjPhysicsRegistry.getConfig(vehicleId);
    }

    /** 返回当前所有已接管载具 ID 快照。 */
    public static Set<ResourceLocation> getManagedVehicleIds() {
        return YwzjPhysicsRegistry.getManagedIds();
    }

    /** 返回指定命名空间下所有已接管载具 ID 快照。 */
    public static Set<ResourceLocation> getManagedVehicleIds(String namespace) {
        return YwzjPhysicsRegistry.getManagedIds(namespace);
    }

    /** 获取服务端通用物理控制器接口（客户端或未接管实体返回 empty）。 */
    public static Optional<VehiclePhysicsController> getController(@Nullable AbstractVehicle vehicle) {
        if (vehicle == null || vehicle.level().isClientSide() || !isManaged(vehicle)) {
            return Optional.empty();
        }
        return Optional.ofNullable(ServerPhysicsWorldManager.INSTANCE.getController(vehicle));
    }

    /** 运行期动态微调某辆已接管载具的单个悬挂轮位参数；硬悬挂 (RIGID) 会直接抛出 IllegalArgumentException。 */
    public static boolean tuneWheelSuspension(
            AbstractVehicle vehicle,
            String wheelId,
            @Nullable Double stiffnessOverride,
            @Nullable Double dampingOverride
    ) {
        VehiclePhysicsController controller = getController(vehicle).orElse(null);
        if (controller == null) {
            return false;
        }
        return controller.tuneWheelSuspension(wheelId, stiffnessOverride, dampingOverride);
    }

    /** 复用预封装弹道物理公式：按武器弹道参数与精简系数计算单发物理后坐冲量（N·s）。 */
    public static double computeWeaponRecoilImpulseNs(
            WeaponRecoilSpec weapon,
            double vehicleRecoilFactor,
            @Nullable DerivedBarrelRecoil barrelRecoil
    ) {
        return WeaponRecoilFormula.computeShotImpulseNs(weapon, vehicleRecoilFactor, barrelRecoil);
    }

    /** 复用预封装炮管驻退复进公式：按整车质量与无量纲系数推导 60 Hz 稳定 SI 复进器参数。 */
    public static DerivedBarrelRecoil deriveBarrelRecoil(
            double vehicleMassKg,
            double recoilFactor,
            double returnSpeedFactor,
            @Nullable Double maxStrokeM
    ) {
        return WeaponRecoilFormula.deriveBarrelRecoil(
                vehicleMassKg, recoilFactor, returnSpeedFactor, maxStrokeM,
                null, null, null, null, null, null, null
        );
    }
}
