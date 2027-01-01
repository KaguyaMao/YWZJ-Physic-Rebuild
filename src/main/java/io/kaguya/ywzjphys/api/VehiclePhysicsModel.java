package io.kaguya.ywzjphys.api;

import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.util.Locale;

/**
 * 通用载具多体物理动力学模型分类（参考 SuperbWarfare {@code VehiclePhysicsModel} 设计）。
 *
 * 附属模组既可在 {@code data/<modid>/ywzj_physic_rebuild/vehicles/<id>.json} 的
 * {@code "physics_model"} 字段中直接声明，也可通过 {@link RegisterYwzjPhysicsEvent}
 * 编程式注册或自定义解析器推导。
 */
public enum VehiclePhysicsModel {
    /** 履带式多体负重轮、独立扭杆悬挂与连续包络履带模型。 */
    TRACKED,
    /** 轮式独立悬挂与驱动模型（预留扩展槽位）。 */
    WHEELED,
    /** 直升机旋翼多体飞行模型（预留扩展槽位）。 */
    HELICOPTER,
    /** 固定翼多体气动飞行模型（预留扩展槽位）。 */
    FIXED_WING,
    /** 多旋翼无人机多体飞行模型（预留扩展槽位）。 */
    DRONE,
    /** 水面舰艇多体浮力与推进模型（预留扩展槽位）。 */
    SHIP,
    /** 固定炮台/牵引火炮多体模型（预留扩展槽位）。 */
    STATIC_TURRET,
    /** 显式禁用 YWZJ-Physic-Rebuild 多体物理，完全回退至 YWZJ 原版物理。 */
    NONE;

    public boolean isEnabled() {
        return this != NONE;
    }

    public boolean isGround() {
        return this == TRACKED || this == WHEELED;
    }

    public boolean isAir() {
        return this == HELICOPTER || this == FIXED_WING || this == DRONE;
    }

    public boolean isShip() {
        return this == SHIP;
    }

    public boolean isStaticTurret() {
        return this == STATIC_TURRET;
    }

    /** 判断当前已实现的物理后端是否支持驱动指定实体实例。 */
    public boolean supportsEntity(@Nullable AbstractVehicle vehicle) {
        if (vehicle == null || this == NONE) {
            return false;
        }
        return switch (this) {
            case TRACKED -> vehicle instanceof TrackedVehicle;
            // 其余载具类型待对应多体控制器实装后逐一开启支持，避免不完整接管
            case WHEELED, HELICOPTER, FIXED_WING, DRONE, SHIP, STATIC_TURRET -> false;
            case NONE -> false;
        };
    }

    /** 宽松解析 JSON 或配置文件中的模型标识（兼容 SBW 别名与大小写）。 */
    public static VehiclePhysicsModel parse(@Nullable String raw, VehiclePhysicsModel fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "TRACKED", "TRACK", "TRACK_RUN" -> TRACKED;
            case "WHEELED", "WHEEL", "WHEEL_JOINT" -> WHEELED;
            case "HELICOPTER", "HELICOPTER_MULTIBODY" -> HELICOPTER;
            case "FIXED_WING", "FIXEDWING", "AIRCRAFT", "FIXED_WING_MULTIBODY" -> FIXED_WING;
            case "DRONE", "DRONE_MULTIBODY" -> DRONE;
            case "SHIP", "SHIP_MULTIBODY" -> SHIP;
            case "STATIC_TURRET", "STATICTURRET", "FIXED" -> STATIC_TURRET;
            case "NONE", "DISABLED", "OFF" -> NONE;
            default -> fallback;
        };
    }
}
