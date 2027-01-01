package io.kaguya.ywzjphys.api;

import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

/**
 * 通用载具模块化血量与局部装甲分区配置（对应物理 JSON 中的 {@code "modules"} 段）。
 *
 * 所有装甲受击分区边界、模块最大生命值、炮塔尾舱/车体中央弹药架倍率与殉爆参数均由数据驱动，
 * 未填写时自动依据底盘尺寸 {@code chassis.half_extents} 推导出合理默认分区，绝不硬编码特定车型。
 */
public record VehicleModulesConfig(
        float hullMaxHp,
        float engineMaxHp,
        float leftTrackMaxHp,
        float rightTrackMaxHp,
        float turretMaxHp,
        float ammoRackMaxHp,
        float cookOffHullDps,
        float moduleRecoveryRatio,
        double trackMaxY,
        double trackMinAbsX,
        double turretMinY,
        double engineMaxZ,
        boolean turretBustleAmmoRack,
        double bustleMaxZ,
        double bustleMaxAbsX,
        double bustleAmmoDamageMultiplier,
        double hullAmmoMaxAbsZ,
        double hullAmmoMinY,
        double hullAmmoMaxAbsX,
        double hullAmmoDamageMultiplier
) {
    public static final float DEFAULT_HULL_MAX_HP = 3000.0f;
    public static final float DEFAULT_ENGINE_MAX_HP = 600.0f;
    public static final float DEFAULT_TRACK_MAX_HP = 450.0f;
    public static final float DEFAULT_TURRET_MAX_HP = 650.0f;
    public static final float DEFAULT_AMMO_RACK_MAX_HP = 1000.0f;
    public static final float DEFAULT_COOK_OFF_HULL_DPS = 150.0f;
    public static final float DEFAULT_MODULE_RECOVERY_RATIO = 0.25f;

    /** 通用默认配置（适用于未显式声明 {@code "modules"} 的标准装甲履带载具）。 */
    public static final VehicleModulesConfig DEFAULT = new VehicleModulesConfig(
            DEFAULT_HULL_MAX_HP,
            DEFAULT_ENGINE_MAX_HP,
            DEFAULT_TRACK_MAX_HP,
            DEFAULT_TRACK_MAX_HP,
            DEFAULT_TURRET_MAX_HP,
            DEFAULT_AMMO_RACK_MAX_HP,
            DEFAULT_COOK_OFF_HULL_DPS,
            DEFAULT_MODULE_RECOVERY_RATIO,
            1.31,
            1.05,
            1.77,
            -1.54,
            false,
            -1.43,
            1.54,
            0.90,
            1.43,
            0.46,
            1.31,
            1.05
    );

    /** 兼容旧版未配置 JSON 时按底盘几何尺寸自适应推导通用分区边界。 */
    public static VehicleModulesConfig deriveFromChassis(@Nullable TrackedPhysicsConfig.ChassisConfig chassis) {
        if (chassis == null) {
            return DEFAULT;
        }
        double halfX = Math.max(0.8, chassis.halfExtents().getX());
        double halfY = Math.max(0.3, chassis.halfExtents().getY());
        double halfZ = Math.max(1.2, chassis.halfExtents().getZ());
        double hullTopY = chassis.comOffset().getY() + halfY;
        double trackMaxY = Math.max(0.9, hullTopY * 0.78);
        double trackMinAbsX = Math.max(0.6, halfX * 0.68);
        double turretMinY = Math.max(trackMaxY + 0.25, hullTopY + 0.05);
        double engineMaxZ = -Math.max(1.0, halfZ * 0.45);
        double hullAmmoMaxAbsZ = Math.max(0.8, halfZ * 0.42);
        double hullAmmoMaxAbsX = Math.max(0.7, halfX * 0.85);
        return new VehicleModulesConfig(
                DEFAULT_HULL_MAX_HP,
                DEFAULT_ENGINE_MAX_HP,
                DEFAULT_TRACK_MAX_HP,
                DEFAULT_TRACK_MAX_HP,
                DEFAULT_TURRET_MAX_HP,
                DEFAULT_AMMO_RACK_MAX_HP,
                DEFAULT_COOK_OFF_HULL_DPS,
                DEFAULT_MODULE_RECOVERY_RATIO,
                trackMaxY,
                trackMinAbsX,
                turretMinY,
                engineMaxZ,
                false,
                -Math.max(0.9, halfZ * 0.40),
                Math.max(0.9, halfX * 0.95),
                0.90,
                hullAmmoMaxAbsZ,
                0.45,
                hullAmmoMaxAbsX,
                0.95
        );
    }

    public static VehicleModulesConfig fromJson(
            @Nullable JsonObject obj,
            @Nullable TrackedPhysicsConfig.ChassisConfig chassis
    ) {
        VehicleModulesConfig base = deriveFromChassis(chassis);
        if (obj == null) {
            return base;
        }
        float trackDefault = getFloat(obj, "track_max_hp", base.leftTrackMaxHp);
        return new VehicleModulesConfig(
                Math.max(100.0f, getFloat(obj, "hull_max_hp", base.hullMaxHp)),
                Math.max(50.0f, getFloat(obj, "engine_max_hp", base.engineMaxHp)),
                Math.max(50.0f, getFloat(obj, "left_track_max_hp", trackDefault)),
                Math.max(50.0f, getFloat(obj, "right_track_max_hp", trackDefault)),
                Math.max(50.0f, getFloat(obj, "turret_max_hp", base.turretMaxHp)),
                Math.max(50.0f, getFloat(obj, "ammo_rack_max_hp", base.ammoRackMaxHp)),
                Math.max(0.0f, getFloat(obj, "cook_off_hull_dps", base.cookOffHullDps)),
                Math.max(0.05f, Math.min(0.95f, getFloat(obj, "module_recovery_ratio", base.moduleRecoveryRatio))),
                getDouble(obj, "track_max_y", base.trackMaxY),
                getDouble(obj, "track_min_abs_x", base.trackMinAbsX),
                getDouble(obj, "turret_min_y", base.turretMinY),
                getDouble(obj, "engine_max_z", base.engineMaxZ),
                getBoolean(obj, "turret_bustle_ammo_rack", base.turretBustleAmmoRack),
                getDouble(obj, "bustle_max_z", base.bustleMaxZ),
                getDouble(obj, "bustle_max_abs_x", base.bustleMaxAbsX),
                getDouble(obj, "bustle_ammo_damage_multiplier", base.bustleAmmoDamageMultiplier),
                getDouble(obj, "hull_ammo_max_abs_z", base.hullAmmoMaxAbsZ),
                getDouble(obj, "hull_ammo_min_y", base.hullAmmoMinY),
                getDouble(obj, "hull_ammo_max_abs_x", base.hullAmmoMaxAbsX),
                getDouble(obj, "hull_ammo_damage_multiplier", base.hullAmmoDamageMultiplier)
        );
    }

    private static float getFloat(JsonObject o, String key, float def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsFloat() : def;
    }

    private static double getDouble(JsonObject o, String key, double def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsDouble() : def;
    }

    private static boolean getBoolean(JsonObject o, String key, boolean def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsBoolean() : def;
    }
}
