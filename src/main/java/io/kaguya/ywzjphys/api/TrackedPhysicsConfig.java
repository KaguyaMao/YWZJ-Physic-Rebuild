package io.kaguya.ywzjphys.api;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.ramp.CompiledTerrain;
import cn.solarmoon.spark_core.physics.vehicle.ramp.TerrainEnvelope;
import cn.solarmoon.spark_core.physics.vehicle.ramp.TrackedTerrainDefinition;
import cn.solarmoon.spark_core.physics.vehicle.ramp.VehicleRampSettings;
import cn.solarmoon.spark_core.physics.vehicle.recoil.DerivedBarrelRecoil;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilFormula;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilSpec;
import cn.solarmoon.spark_core.physics.vehicle.suspension.SuspensionMode;
import cn.solarmoon.spark_core.physics.vehicle.suspension.WheelSuspensionParams;
import cn.solarmoon.spark_core.physics.vehicle.transmission.GearRatioSpec;
import cn.solarmoon.spark_core.physics.vehicle.transmission.GroundTransmissionConfig;
import cn.solarmoon.spark_core.physics.vehicle.turret.TurretServoConfig;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 履带式载具完整物理与连续包络履带数据配置模型（对应 {@code data/<ns>/ywzj_physic_rebuild/vehicles/<id>.json}）。
 * 1:1 复刻 SBW 质量闭环（WheelBeltMassFraction）、线性弹簧 1.8 Hz 悬挂、高速非对称油气回弹阻尼与完整变速箱参数；
 * 严守零硬编码与硬悬挂（RIGID）禁调约束。
 */
public final class TrackedPhysicsConfig {

    public record ChassisConfig(
            double massKg,
            Vec3d halfExtents,
            Vec3d comOffset,
            Vec3d inertiaDiag,
            double linearDamping,
            double angularDamping,
            List<Vec3d> hullConvexPoints,
            double wheelMassKg,
            double fixedRollerMassKg,
            double beltRunMassKg,
            double wheelBeltMassFraction
    ) {
        public ChassisConfig(
                double massKg,
                Vec3d halfExtents,
                Vec3d comOffset,
                Vec3d inertiaDiag,
                double linearDamping,
                double angularDamping,
                List<Vec3d> hullConvexPoints
        ) {
            this(massKg, halfExtents, comOffset, inertiaDiag, linearDamping, angularDamping, hullConvexPoints,
                    defaultWheelMassKg(massKg), defaultFixedRollerMassKg(massKg), defaultBeltRunMassKg(massKg), 0.5);
        }

        public static double defaultWheelMassKg(double totalMassKg) {
            return Math.max(250.0, Math.min(950.0, totalMassKg * 0.013));
        }

        public static double defaultFixedRollerMassKg(double totalMassKg) {
            return Math.max(180.0, Math.min(500.0, totalMassKg * 0.0072));
        }

        public static double defaultBeltRunMassKg(double totalMassKg) {
            return Math.max(1200.0, totalMassKg * 0.10);
        }
    }

    /**
     * 1:1 复刻 SBW `BarrelRecoil` 精简炮管驻退复进配置：
     * 只需填写无量纲系数字段（`recoil_factor`、`return_speed_factor`）与可选最大行程 `max_stroke_m`、骨骼名 `recoil_bone`，
     * 全部质量、弹簧刚度、非对称驻退/复进液压阻尼与预载力均由 {@link WeaponRecoilFormula#deriveBarrelRecoil} 自动闭合推导。
     */
    public record BarrelRecoilConfig(
            String recoilBone,
            double recoilFactor,
            double returnSpeedFactor,
            Double maxStrokeM
    ) {
        public static final BarrelRecoilConfig DEFAULT = new BarrelRecoilConfig("barrel_action", 1.0, 1.0, null);

        public DerivedBarrelRecoil derive(double vehicleMassKg) {
            return WeaponRecoilFormula.deriveBarrelRecoil(
                    vehicleMassKg,
                    recoilFactor,
                    returnSpeedFactor,
                    maxStrokeM,
                    null, null, null, null, null, null, null
            );
        }
    }

    public record TurretConfig(
            String turretBone,
            String barrelBone,
            String muzzleBone,
            Vec3d turretPivot,
            Vec3d barrelPivot,
            Vec3d muzzleOffset,
            Vec3d turretHalfExtents,
            Vec3d barrelHalfExtents,
            double turretMassKg,
            double barrelMassKg,
            TurretServoConfig servoConfig,
            BarrelRecoilConfig barrelRecoil
    ) {
        public TurretConfig(
                String turretBone,
                String barrelBone,
                String muzzleBone,
                Vec3d turretPivot,
                Vec3d barrelPivot,
                Vec3d muzzleOffset,
                Vec3d turretHalfExtents,
                Vec3d barrelHalfExtents,
                double turretMassKg,
                double barrelMassKg,
                TurretServoConfig servoConfig
        ) {
            this(turretBone, barrelBone, muzzleBone, turretPivot, barrelPivot, muzzleOffset,
                    turretHalfExtents, barrelHalfExtents, turretMassKg, barrelMassKg, servoConfig,
                    BarrelRecoilConfig.DEFAULT);
        }
    }

    public record FixedRollerConfig(String bone, Vec3d center, double radius) {}

    /**
     * 单侧履带无缝循环滚动参数（直接对齐模型导出侧 {@code uv_scroll.json} 规范，支持左右独立节距与图集步率）。
     */
    public record TrackUvScrollSideConfig(
            int plateCount,
            double restM,
            double pitchM,
            double periodM,
            double uPerM,
            double uPerPlate,
            double uPerPeriod
    ) {
        public static final TrackUvScrollSideConfig DISABLED = new TrackUvScrollSideConfig(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        public boolean isValid() {
            return Double.isFinite(uPerM) && uPerM != 0.0 && Double.isFinite(uPerPeriod) && uPerPeriod > 0.0;
        }

        /**
         * 严格实现 {@code positive_mod(distance_m * u_per_m, u_per_period)}，返回始终落在 {@code [0, u_per_period)} 的归一化偏移量。
         * 正里程（模型 +Z 前进）使下支重段履带向模型 -Z 移动，负里程倒车自动反向无跳变。
         */
        public double computePhaseOffset(double distanceM) {
            if (!isValid() || !Double.isFinite(distanceM)) {
                return 0.0;
            }
            double raw = (distanceM * uPerM) % uPerPeriod;
            if (raw < 0.0) {
                raw += uPerPeriod;
            }
            if (raw >= uPerPeriod - 1e-12) {
                raw = 0.0;
            }
            return raw;
        }
    }

    /**
     * 履带动画驱动模式：
     * - {@code GEOMETRY_SCROLL}（默认）：战雷 Hot Tracks 级真 3D 闭合履带整圈循环推进，3D 踏板/板缝/卡轮导向齿与贴图作为一个实体整体沿闭环转动；
     * - {@code UV_SCROLL}：保留几何位置不变，仅按 {@code uv_scroll} 参数在图集周期带内滚动 UV（适用于无凹凸光滑履带带）；
     * - {@code NONE}：禁用履带滚动动画。
     */
    public enum TrackAnimationMode {
        GEOMETRY_SCROLL,
        UV_SCROLL,
        NONE
    }

    /**
     * 履带动画配置（零硬编码数据驱动，支持真 3D 实体滚动与 U/V 轴无缝纹理滚动双模式）。
     */
    public record TrackUvScrollConfig(
            boolean enabled,
            TrackAnimationMode animationMode,
            String axis,
            boolean vFixed,
            TrackUvScrollSideConfig left,
            TrackUvScrollSideConfig right
    ) {
        public static final TrackUvScrollConfig DISABLED = new TrackUvScrollConfig(
                false, TrackAnimationMode.GEOMETRY_SCROLL, "U", true,
                TrackUvScrollSideConfig.DISABLED, TrackUvScrollSideConfig.DISABLED
        );

        public TrackUvScrollConfig(
                boolean enabled,
                String axis,
                boolean vFixed,
                TrackUvScrollSideConfig left,
                TrackUvScrollSideConfig right
        ) {
            this(enabled, enabled ? TrackAnimationMode.GEOMETRY_SCROLL : TrackAnimationMode.NONE, axis, vFixed, left, right);
        }

        public TrackUvScrollSideConfig side(boolean leftSide) {
            return leftSide ? left : right;
        }

        public boolean usesGeometryScroll() {
            return animationMode == TrackAnimationMode.GEOMETRY_SCROLL;
        }

        public boolean usesUvScroll() {
            return enabled && animationMode == TrackAnimationMode.UV_SCROLL;
        }

        public float computeUOffset(boolean leftSide, double distanceM) {
            if (!usesUvScroll() || !"U".equalsIgnoreCase(axis)) {
                return 0.0f;
            }
            return (float) side(leftSide).computePhaseOffset(distanceM);
        }

        public float computeVOffset(boolean leftSide, double distanceM) {
            if (!usesUvScroll() || vFixed || !"V".equalsIgnoreCase(axis)) {
                return 0.0f;
            }
            return (float) side(leftSide).computePhaseOffset(distanceM);
        }
    }

    public record TrackBeltConfig(
            String renderMode,
            ResourceLocation modelResource,
            ResourceLocation trackTexture,
            double padThicknessM,
            double trackHalfWidthM,
            double textureRepeatLengthM,
            List<String> leftSourceBones,
            List<String> rightSourceBones,
            List<FixedRollerConfig> leftFixedRollers,
            List<FixedRollerConfig> rightFixedRollers,
            List<Vec3d> leftSupportRollers,
            List<Vec3d> rightSupportRollers,
            double restSagM,
            double maxSagM,
            TrackUvScrollConfig uvScroll
    ) {
        public TrackBeltConfig(
                String renderMode,
                ResourceLocation modelResource,
                ResourceLocation trackTexture,
                double padThicknessM,
                double trackHalfWidthM,
                double textureRepeatLengthM,
                List<String> leftSourceBones,
                List<String> rightSourceBones,
                List<FixedRollerConfig> leftFixedRollers,
                List<FixedRollerConfig> rightFixedRollers,
                List<Vec3d> leftSupportRollers,
                List<Vec3d> rightSupportRollers,
                double restSagM,
                double maxSagM
        ) {
            this(renderMode, modelResource, trackTexture, padThicknessM, trackHalfWidthM, textureRepeatLengthM,
                    leftSourceBones, rightSourceBones, leftFixedRollers, rightFixedRollers,
                    leftSupportRollers, rightSupportRollers, restSagM, maxSagM, TrackUvScrollConfig.DISABLED);
        }

        public TrackBeltConfig(
                String renderMode,
                ResourceLocation modelResource,
                ResourceLocation trackTexture,
                double padThicknessM,
                double trackHalfWidthM,
                double textureRepeatLengthM,
                List<String> leftSourceBones,
                List<String> rightSourceBones,
                List<FixedRollerConfig> leftFixedRollers,
                List<FixedRollerConfig> rightFixedRollers
        ) {
            this(renderMode, modelResource, trackTexture, padThicknessM, trackHalfWidthM, textureRepeatLengthM,
                    leftSourceBones, rightSourceBones, leftFixedRollers, rightFixedRollers,
                    List.of(), List.of(), 0.03, 0.15, TrackUvScrollConfig.DISABLED);
        }
    }

    public record WheelConfig(
            String id,
            boolean leftSide,
            SuspensionMode suspensionMode,
            WheelSuspensionParams suspensionParams,
            Vec3d center,
            double radius,
            double extraReboundDampingNsPerM
    ) {
        public WheelConfig(
                String id,
                boolean leftSide,
                SuspensionMode suspensionMode,
                WheelSuspensionParams suspensionParams,
                Vec3d center,
                double radius
        ) {
            this(id, leftSide, suspensionMode, suspensionParams, center, radius,
                    suspensionMode == SuspensionMode.RIGID ? 0.0 : suspensionParams.getDampingNsPerM() * 0.62);
        }
    }

    private static final Gson TERRAIN_JSON = new Gson();
    private final CompiledTerrain terrain;
    private final boolean enabled;
    private final VehiclePhysicsModel physicsModel;
    private final ResourceLocation vehicleId;
    private final ChassisConfig chassis;
    private final GroundTransmissionConfig transmission;
    private final double longitudinalFriction;
    private final double maxTotalDriveForceN;
    private final TurretConfig turret;
    private final double recoilFactor;
    private final Map<String, WeaponRecoilSpec> weaponsRecoil;
    private final TrackBeltConfig trackBelt;
    private final List<WheelConfig> wheels;
    private final VehicleModulesConfig modules;
    private final VehicleHudConfig hud;
    private final SecondaryPhysicsConfig secondaryPhysics;
    private final List<SuspensionLinkageConfig> suspensionLinkages;

    public TrackedPhysicsConfig(
            boolean enabled,
            ResourceLocation vehicleId,
            ChassisConfig chassis,
            GroundTransmissionConfig transmission,
            TurretConfig turret,
            Map<String, WeaponRecoilSpec> weaponsRecoil,
            TrackBeltConfig trackBelt,
            List<WheelConfig> wheels
    ) {
        this(enabled, enabled ? VehiclePhysicsModel.TRACKED : VehiclePhysicsModel.NONE,
                vehicleId, chassis, transmission, 2.5, 0.0, turret, 1.0, weaponsRecoil,
                trackBelt, wheels, new CompiledTerrain(),
                VehicleModulesConfig.deriveFromChassis(chassis), VehicleHudConfig.defaultFor(vehicleId),
                SecondaryPhysicsConfig.EMPTY, List.of());
    }

    private TrackedPhysicsConfig(
            boolean enabled,
            VehiclePhysicsModel physicsModel,
            ResourceLocation vehicleId,
            ChassisConfig chassis,
            GroundTransmissionConfig transmission,
            double longitudinalFriction,
            double maxTotalDriveForceN,
            TurretConfig turret,
            double recoilFactor,
            Map<String, WeaponRecoilSpec> weaponsRecoil,
            TrackBeltConfig trackBelt,
            List<WheelConfig> wheels,
            CompiledTerrain terrain,
            VehicleModulesConfig modules,
            VehicleHudConfig hud,
            SecondaryPhysicsConfig secondaryPhysics,
            List<SuspensionLinkageConfig> suspensionLinkages
    ) {
        this.terrain = terrain;
        this.enabled = enabled && physicsModel.isEnabled();
        this.physicsModel = enabled ? physicsModel : VehiclePhysicsModel.NONE;
        this.vehicleId = vehicleId;
        this.chassis = chassis;
        this.transmission = transmission;
        this.longitudinalFriction = longitudinalFriction;
        this.maxTotalDriveForceN = maxTotalDriveForceN;
        this.turret = turret;
        this.recoilFactor = Double.isFinite(recoilFactor) ? Math.max(0.0, recoilFactor) : 1.0;
        this.weaponsRecoil = Collections.unmodifiableMap(new LinkedHashMap<>(weaponsRecoil));
        this.trackBelt = trackBelt;
        this.wheels = List.copyOf(wheels);
        this.modules = modules == null ? VehicleModulesConfig.deriveFromChassis(chassis) : modules;
        this.hud = hud == null ? VehicleHudConfig.defaultFor(vehicleId) : hud;
        this.secondaryPhysics = secondaryPhysics == null ? SecondaryPhysicsConfig.EMPTY : secondaryPhysics;
        this.suspensionLinkages = suspensionLinkages == null ? List.of() : List.copyOf(suspensionLinkages);
    }

    public CompiledTerrain terrain() { return terrain; }

    /** Conservative running-gear extents relative to the solver's centre of mass (MC right-handed frame). */
    public TerrainEnvelope terrainEnvelope() {
        // 严格对齐 TrackedVehicleController 的 MC 坐标系（翻转 X）与实际裁剪质心 hullCenterMc，
        // 避免 RampGate 车辆排除盒错位误裁沟侧/车身侧方自动斜坡！
        Vec3d hullCenterMc = io.kaguya.ywzjphys.runtime.TrackedVehicleController.computeWheelBoundedHullObb(chassis, this)[0];
        class Bounds {
            double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
            double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;

            void include(Vec3d centerBedrock, double radius, double lower, double upper) {
                Vec3d p = io.kaguya.ywzjphys.runtime.TrackedVehicleController.toMcLocal(centerBedrock).minus(hullCenterMc);
                double halfWidth = Math.max(trackBelt.trackHalfWidthM(), radius);
                minX = Math.min(minX, p.getX() - halfWidth);
                maxX = Math.max(maxX, p.getX() + halfWidth);
                minY = Math.min(minY, p.getY() - radius + lower);
                maxY = Math.max(maxY, p.getY() + radius + upper);
                minZ = Math.min(minZ, p.getZ() - radius);
                maxZ = Math.max(maxZ, p.getZ() + radius);
            }
        }
        Bounds bounds = new Bounds();
        for (WheelConfig wheel : wheels) {
            WheelSuspensionParams params = wheel.suspensionParams();
            boolean rigid = wheel.suspensionMode() == SuspensionMode.RIGID;
            bounds.include(wheel.center(), params.getWheelRadiusM(),
                    rigid ? 0.0 : params.getLowerLimitM(), rigid ? 0.0 : params.getUpperLimitM());
        }
        for (List<FixedRollerConfig> side : List.of(trackBelt.leftFixedRollers(), trackBelt.rightFixedRollers())) {
            for (FixedRollerConfig roller : side) {
                bounds.include(roller.center(), roller.radius() + trackBelt.padThicknessM(), 0.0, 0.0);
            }
        }
        if (!Double.isFinite(bounds.minX)) {
            return new TerrainEnvelope(-1.8, 1.8, -1.2, 0.8, -3.6, 3.6);
        }
        return new TerrainEnvelope(bounds.minX, bounds.maxX, bounds.minY, bounds.maxY, bounds.minZ, bounds.maxZ);
    }

    public boolean isEnabled() { return enabled; }
    public VehiclePhysicsModel physicsModel() { return physicsModel; }
    public ResourceLocation vehicleId() { return vehicleId; }
    public ChassisConfig chassis() { return chassis; }
    public GroundTransmissionConfig transmission() { return transmission; }
    public double longitudinalFriction() { return longitudinalFriction; }
    public double maxTotalDriveForceN() { return maxTotalDriveForceN; }
    public TurretConfig turret() { return turret; }
    public double recoilFactor() { return recoilFactor; }
    public Map<String, WeaponRecoilSpec> weaponsRecoil() { return weaponsRecoil; }
    public TrackBeltConfig trackBelt() { return trackBelt; }
    public List<WheelConfig> wheels() { return wheels; }
    public VehicleModulesConfig modules() { return modules; }
    public VehicleHudConfig hud() { return hud; }
    public SecondaryPhysicsConfig secondaryPhysics() { return secondaryPhysics; }
    public List<SuspensionLinkageConfig> suspensionLinkages() { return suspensionLinkages; }

    public WeaponRecoilSpec getWeaponRecoil(ResourceLocation weaponId) {
        if (weaponId == null) return null;
        return weaponsRecoil.get(weaponId.toString());
    }

    public static TrackedPhysicsConfig fromJson(ResourceLocation fallbackId, JsonObject root) {
        boolean enabled = !root.has("enabled") || root.get("enabled").getAsBoolean();
        ResourceLocation vehicleId = root.has("vehicle_id")
                ? new ResourceLocation(root.get("vehicle_id").getAsString())
                : fallbackId;

        JsonObject c = root.getAsJsonObject("chassis");
        double totalMassKg = getDouble(c, "mass_kg", 48_000.0);
        List<Vec3d> convexPts = getVec3List(c, "hull_convex_points");
        ChassisConfig chassis = new ChassisConfig(
                totalMassKg,
                getVec3(c, "half_extents", new Vec3d(1.7, 0.65, 3.5)),
                getVec3(c, "com_offset", new Vec3d(0.0, 0.85, 0.0)),
                getVec3(c, "inertia_diag", new Vec3d(60_000.0, 95_000.0, 35_000.0)),
                getDouble(c, "linear_damping", 0.02),
                getDouble(c, "angular_damping", 0.15),
                convexPts,
                getDouble(c, "wheel_mass_kg", ChassisConfig.defaultWheelMassKg(totalMassKg)),
                getDouble(c, "fixed_roller_mass_kg", ChassisConfig.defaultFixedRollerMassKg(totalMassKg)),
                getDouble(c, "belt_run_mass_kg", ChassisConfig.defaultBeltRunMassKg(totalMassKg)),
                Math.max(0.0, Math.min(1.0, getDouble(c, "wheel_belt_mass_fraction", 0.5)))
        );

        JsonObject txJson = root.getAsJsonObject("transmission");
        GroundTransmissionConfig transmission = parseTransmission(txJson, chassis.massKg());
        double longitudinalFriction = Math.max(0.5, Math.min(4.0, getDouble(txJson, "longitudinal_friction", 2.5)));
        double maxTotalDriveForceN = Math.max(0.0, getDouble(txJson, "max_total_drive_force_n", 0.0));

        JsonObject tur = root.getAsJsonObject("turret");
        TurretServoConfig servo = new TurretServoConfig(
                Math.toRadians(getDouble(tur, "yaw_max_speed_deg", 36.0)),
                Math.toRadians(getDouble(tur, "pitch_max_speed_deg", 20.0)),
                Math.toRadians(getDouble(tur, "pitch_min_deg", -10.0)),
                Math.toRadians(getDouble(tur, "pitch_max_deg", 20.0)),
                180_000.0, 24_000.0, 220_000.0,
                120_000.0, 16_000.0, 140_000.0,
                getBoolean(tur, "stabilizer_enabled", true),
                Math.toRadians(4.0)
        );
        BarrelRecoilConfig barrelRecoil = BarrelRecoilConfig.DEFAULT;
        if (tur != null && tur.has("barrel_recoil") && tur.get("barrel_recoil").isJsonObject()) {
            JsonObject br = tur.getAsJsonObject("barrel_recoil");
            String recoilBone = getString(br, "recoil_bone", "barrel_action");
            double brFactor = br.has("recoil_factor")
                    ? getDouble(br, "recoil_factor", 1.0)
                    : getDouble(br, "recoil_coefficient", 1.0);
            double returnFactor = getDouble(br, "return_speed_factor", 1.0);
            Double maxStroke = br.has("max_stroke_m") ? getDouble(br, "max_stroke_m", 0.45) : null;
            barrelRecoil = new BarrelRecoilConfig(recoilBone, Math.max(0.0, brFactor), returnFactor, maxStroke);
        }
        TurretConfig turret = new TurretConfig(
                getString(tur, "turret_bone", "turret"),
                getString(tur, "barrel_bone", "barrel"),
                getString(tur, "muzzle_bone", "muzzle"),
                getVec3(tur, "turret_pivot", new Vec3d(0.0, 1.5, 0.0)),
                getVec3(tur, "barrel_pivot", new Vec3d(0.0, 1.8, 1.2)),
                getVec3(tur, "muzzle_offset", new Vec3d(0.0, 0.0, 4.5)),
                getVec3(tur, "turret_half_extents", new Vec3d(1.6, 0.75, 2.0)),
                getVec3(tur, "barrel_half_extents", new Vec3d(0.25, 0.25, 2.2)),
                getDouble(tur, "turret_mass_kg", 12_000.0),
                getDouble(tur, "barrel_mass_kg", 2_200.0),
                servo,
                barrelRecoil
        );

        double vehicleRecoilFactor = root.has("recoil_factor")
                ? getDouble(root, "recoil_factor", 1.0)
                : getDouble(root, "recoil_coefficient", 1.0);

        Map<String, WeaponRecoilSpec> recoilMap = new LinkedHashMap<>();
        if (root.has("weapons_recoil") && root.get("weapons_recoil").isJsonObject()) {
            JsonObject wr = root.getAsJsonObject("weapons_recoil");
            for (Map.Entry<String, JsonElement> entry : wr.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject wo = entry.getValue().getAsJsonObject();
                String keyLower = entry.getKey().toLowerCase(Locale.ROOT);
                double factor = wo.has("recoil_factor")
                        ? getDouble(wo, "recoil_factor", 1.0)
                        : getDouble(wo, "recoil_coefficient", 1.0);
                double defaultCaliber = inferCaliberFromKey(keyLower);
                double caliber = getDouble(wo, "caliber_mm", defaultCaliber);
                double defaultVel = inferVelocityFromCaliber(caliber, keyLower);
                double muzzleVel = getDouble(wo, "muzzle_velocity_ms", defaultVel);
                double projMass = getDouble(wo, "projectile_mass_kg", -1.0);
                double gas = wo.has("propellant_gas_factor")
                        ? getDouble(wo, "propellant_gas_factor", 1.30)
                        : getDouble(wo, "gas_multiplier", 1.30);
                double maxImpulse = getDouble(wo, "max_impulse_ns", WeaponRecoilFormula.MAX_SHOT_IMPULSE_NS);
                boolean defaultSlide = caliber >= 50.0 && !keyLower.contains("smoke") && !keyLower.contains("grenade");
                boolean drivesSlide = getBoolean(wo, "drives_barrel_slide", defaultSlide);
                double muzzleEnergyKj = getDouble(wo, "muzzle_energy_kj", -1.0);
                recoilMap.put(entry.getKey(), new WeaponRecoilSpec(
                        factor, caliber, muzzleVel, projMass, gas, maxImpulse, drivesSlide, muzzleEnergyKj
                ));
            }
        }

        JsonObject beltJson = root.getAsJsonObject("track_belt");
        TrackBeltConfig belt = parseTrackBelt(beltJson, vehicleId);
        Double contactY = beltJson != null && beltJson.has("ground_contact_y_m")
                ? beltJson.get("ground_contact_y_m").getAsDouble() : null;
        if (contactY != null && !Double.isFinite(contactY)) {
            throw new IllegalArgumentException("Non-finite track ground height for " + vehicleId);
        }
        CompiledTerrain base = root.has("terrain") ? CompiledTerrain.Companion.compile(
                TERRAIN_JSON.fromJson(root.get("terrain"), TrackedTerrainDefinition.class)) : new CompiledTerrain();
        VehicleRampSettings overrides = TERRAIN_JSON.fromJson(root.get("bullet_ramps"), VehicleRampSettings.class);
        CompiledTerrain terrain = base.forVehicle(overrides, true);

        List<WheelConfig> wheels = new ArrayList<>();
        if (root.has("wheels") && root.get("wheels").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("wheels")) {
                JsonObject wo = el.getAsJsonObject();
                String id = getString(wo, "id", "wheel_" + wheels.size());
                boolean leftSide = "LEFT".equalsIgnoreCase(getString(wo, "side", "LEFT"));
                String typeRaw = getString(wo, "type", "TORSION_BAR").toUpperCase(Locale.ROOT);
                SuspensionMode mode = switch (typeRaw) {
                    case "RIGID" -> SuspensionMode.RIGID;
                    case "COIL_SPRING" -> SuspensionMode.COIL_SPRING;
                    default -> SuspensionMode.INDEPENDENT_TORSION;
                };
                if (mode == SuspensionMode.RIGID && (wo.has("stiffness_override") || wo.has("damping_override"))) {
                    throw new IllegalArgumentException(
                            "Vehicle " + vehicleId + " wheel " + id + " is RIGID suspension and forbids tuning overrides.");
                }
                double radius = getDouble(wo, "radius", 0.34);
                Vec3d center = getVec3(wo, "center", Vec3d.Companion.getZERO());
                // The visual wheel remains bare. Its physical ground contact includes the loaded belt.
                double contactRadius = contactY == null ? radius : Math.max(radius, center.getY() - contactY);
                double damping = getDouble(wo, "damping", 38_000.0);
                double extraRebound = mode == SuspensionMode.RIGID
                        ? 0.0
                        : getDouble(wo, "rebound_damping_extra", damping * 0.62);
                WheelSuspensionParams params = new WheelSuspensionParams(
                        getDouble(wo, "stiffness", 400_000.0),
                        damping,
                        getDouble(wo, "rest_position", 0.0),
                        getDouble(wo, "lower_limit", -0.24),
                        getDouble(wo, "upper_limit", 0.18),
                        getDouble(wo, "max_force", 450_000.0),
                        contactRadius
                );
                wheels.add(new WheelConfig(id, leftSide, mode, params, center, radius, extraRebound));
            }
        }

        VehiclePhysicsModel defaultModel = enabled ? VehiclePhysicsModel.TRACKED : VehiclePhysicsModel.NONE;
        VehiclePhysicsModel physicsModel = VehiclePhysicsModel.parse(
                getString(root, "physics_model", null), defaultModel);
        VehicleModulesConfig modules = VehicleModulesConfig.fromJson(
                root.has("modules") && root.get("modules").isJsonObject() ? root.getAsJsonObject("modules") : null,
                chassis
        );
        VehicleHudConfig hud = VehicleHudConfig.fromJson(
                root.has("hud") && root.get("hud").isJsonObject() ? root.getAsJsonObject("hud") : null,
                vehicleId
        );
        SecondaryPhysicsConfig secondaryPhysics = SecondaryPhysicsConfig.fromJson(
                root.has("secondary_physics") && root.get("secondary_physics").isJsonObject()
                        ? root.getAsJsonObject("secondary_physics")
                        : null
        );
        List<SuspensionLinkageConfig> suspensionLinkages = SuspensionLinkageConfig.listFromJson(
                root.has("suspension_linkages") && root.get("suspension_linkages").isJsonArray()
                        ? root.getAsJsonArray("suspension_linkages")
                        : null
        );

        return new TrackedPhysicsConfig(
                enabled, physicsModel, vehicleId, chassis, transmission, longitudinalFriction, maxTotalDriveForceN,
                turret, vehicleRecoilFactor, recoilMap, belt, wheels, terrain, modules, hud, secondaryPhysics,
                suspensionLinkages
        );
    }

    private static double inferCaliberFromKey(String keyLower) {
        if (keyLower.contains("762") || keyLower.contains("7.62") || keyLower.contains("coax") || keyLower.contains("pkt") || keyLower.contains("m240")) {
            return 7.62;
        }
        if (keyLower.contains("12.7") || keyLower.contains("127") || keyLower.contains("50cal")) {
            return 12.7;
        }
        if (keyLower.contains("smoke") || keyLower.contains("grenade")) {
            return 81.0;
        }
        if (keyLower.contains("125mm") || keyLower.contains("2a46")) {
            return 125.0;
        }
        return 120.0;
    }

    private static double inferVelocityFromCaliber(double caliberMm, String keyLower) {
        if (keyLower.contains("smoke") || keyLower.contains("grenade")) {
            return 35.0;
        }
        if (caliberMm >= 100.0) {
            return (keyLower.contains("heat") || keyLower.contains("_he")) ? 1150.0 : 1650.0;
        }
        if (caliberMm >= 20.0) {
            return 960.0;
        }
        return 850.0;
    }

    private static GroundTransmissionConfig parseTransmission(JsonObject tx, double massKg) {
        if (tx == null) return new GroundTransmissionConfig();
        double massTonnes = Math.max(1.0, massKg / 1000.0);
        double defaultKwPerTonne = massTonnes <= 20.0 ? 48.0 : (massTonnes <= 60.0 ? 45.0 : 42.0);
        double powerKw = getDouble(tx, "engine_power_kw", massTonnes * defaultKwPerTonne);
        double maxFwdKmh = getDouble(tx, "max_forward_speed_kmh", 72.0);
        double maxRevKmh = getDouble(tx, "max_reverse_speed_kmh", 36.0);
        boolean pivot = getBoolean(tx, "dual_flow_pivot_turn", true);
        // 1:1 对齐 SBW GroundTransmissionResolver.resolve：20t 以下 4.8，50t 以下 4.1，重坦 3.6~3.8 m/s
        double defaultPivotSpeed = massKg <= 20_000.0 ? 4.8 : (massKg <= 50_000.0 ? 4.1 : 3.7);
        double pivotSpeed = getDouble(tx, "pivot_speed_mps", defaultPivotSpeed);

        double serviceBrakeN = Math.max(massKg * 7.5, getDouble(tx, "service_brake_force_n", massKg * 9.0));
        double rollingRes = getDouble(tx, "rolling_resistance", 0.020);
        double converterRatio = getDouble(tx, "torque_converter_ratio", 1.90);
        double driveWheelRadius = getDouble(tx, "drive_wheel_radius_m", 0.36);

        List<Double> rawFwdRatios = getDoubleList(tx, "forward_gears");
        List<GearRatioSpec> fwd = buildGearTable(rawFwdRatios, maxFwdKmh, true);
        // 1:1 补齐 SBW GroundTransmissionConfig.kt L297-325 倒挡速比自动反推校核：
        // 若显式倒挡速比过高（如 T-72B3 reverse_gears=[5.20] 导致 12.2 km/h 就撞 2400 rpm 红线断油），
        // 按最高倒挡红线正好对应 1.03 * maxRevMps 自动等比例缩放，彻底根除倒车先猛窜超冲再断油回落！
        double redlineRpm = 2400.0;
        double topFwdRatio = fwd.isEmpty() ? 0.88 : Math.max(0.2, fwd.get(fwd.size() - 1).getTorqueMultiplier());
        double maxFwdMps = Math.max(1.0, maxFwdKmh / 3.6);
        double maxRevMps = Math.max(1.0, maxRevKmh / 3.6);
        double finalDrive = Math.max(0.5, Math.min(60.0,
                (redlineRpm * 2.0 * Math.PI / 60.0) / (((maxFwdMps * 1.03) / driveWheelRadius) * topFwdRatio)));
        double revTopRatio = Math.max(topFwdRatio * 0.65, Math.min(30.0,
                (redlineRpm * 2.0 * Math.PI / 60.0) / (((maxRevMps * 1.03) / driveWheelRadius) * finalDrive)));

        List<Double> rawRevRatios = getDoubleList(tx, "reverse_gears");
        List<Double> calibratedRevRatios = calibrateReverseRatios(rawRevRatios, revTopRatio);
        List<GearRatioSpec> rev = buildGearTable(calibratedRevRatios, maxRevKmh, false);

        return new GroundTransmissionConfig(
                powerKw, 750.0, redlineRpm, 0.85, pivot, pivotSpeed, serviceBrakeN, rollingRes, fwd, rev,
                converterRatio, driveWheelRadius, 3.6, 0.09, 0.25
        );
    }

    private static List<Double> calibrateReverseRatios(List<Double> rawRevRatios, double revTopRatio) {
        if (rawRevRatios == null || rawRevRatios.isEmpty()) {
            return List.of(revTopRatio);
        }
        List<Double> sorted = new ArrayList<>();
        for (Double r : rawRevRatios) {
            if (r != null && Double.isFinite(r) && r > 0.05) sorted.add(r);
        }
        if (sorted.isEmpty()) {
            return List.of(revTopRatio);
        }
        sorted.sort((a, b) -> Double.compare(b, a));
        double last = sorted.get(sorted.size() - 1);
        if (last > revTopRatio * 1.05) {
            double scale = revTopRatio / last;
            List<Double> scaled = new ArrayList<>(sorted.size());
            for (double r : sorted) {
                scaled.add(Math.max(0.1, r * scale));
            }
            return scaled;
        }
        return sorted;
    }

    private static List<GearRatioSpec> buildGearTable(List<Double> customRatios, double maxKmh, boolean forward) {
        if (customRatios != null && !customRatios.isEmpty()) {
            List<Double> sorted = new ArrayList<>();
            for (Double r : customRatios) {
                if (r != null && Double.isFinite(r) && r > 0.05) sorted.add(r);
            }
            if (!sorted.isEmpty()) {
                sorted.sort((a, b) -> Double.compare(b, a));
                double topRatio = sorted.get(sorted.size() - 1);
                List<GearRatioSpec> out = new ArrayList<>(sorted.size());
                for (int i = 0; i < sorted.size(); i++) {
                    double ratio = sorted.get(i);
                    double gearMaxKmh = Math.min(maxKmh, maxKmh * (topRatio / ratio));
                    if (i == sorted.size() - 1) gearMaxKmh = maxKmh;
                    int gearIndex = forward ? (i + 1) : -(i + 1);
                    out.add(new GearRatioSpec(gearIndex, Math.max(2.0, gearMaxKmh), ratio));
                }
                return List.copyOf(out);
            }
        }
        if (forward) {
            return List.of(
                    new GearRatioSpec(1, maxKmh * 0.21, 4.90),
                    new GearRatioSpec(2, maxKmh * 0.36, 3.35),
                    new GearRatioSpec(3, maxKmh * 0.54, 2.32),
                    new GearRatioSpec(4, maxKmh * 0.72, 1.65),
                    new GearRatioSpec(5, maxKmh * 0.87, 1.20),
                    new GearRatioSpec(6, maxKmh, 0.88)
            );
        }
        return maxKmh <= 20.0
                ? List.of(new GearRatioSpec(-1, maxKmh, 5.20))
                : List.of(
                        new GearRatioSpec(-1, maxKmh * 0.48, 3.80),
                        new GearRatioSpec(-2, maxKmh, 1.95)
                );
    }

    private static TrackBeltConfig parseTrackBelt(JsonObject tb, ResourceLocation vehicleId) {
        ResourceLocation defaultModel = new ResourceLocation(
                vehicleId.getNamespace(), "models/bedrock/entity/" + vehicleId.getPath() + ".json");
        ResourceLocation defaultTex = new ResourceLocation(
                vehicleId.getNamespace(), "textures/entity/" + vehicleId.getPath() + "_track.png");
        if (tb == null) {
            return new TrackBeltConfig(
                    "CONTINUOUS_ENVELOPE_MESH", defaultModel, defaultTex,
                    0.045, 0.30, 0.64, List.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), 0.03, 0.15
            );
        }
        return new TrackBeltConfig(
                getString(tb, "render_mode", "CONTINUOUS_ENVELOPE_MESH"),
                tb.has("model_resource") ? new ResourceLocation(tb.get("model_resource").getAsString()) : defaultModel,
                tb.has("track_texture") ? new ResourceLocation(tb.get("track_texture").getAsString()) : defaultTex,
                getDouble(tb, "pad_thickness_m", 0.045),
                getDouble(tb, "track_half_width_m", 0.30),
                getDouble(tb, "texture_repeat_length_m", 0.64),
                getStringList(tb, "left_source_bones"),
                getStringList(tb, "right_source_bones"),
                getFixedRollers(tb, "left_fixed_rollers"),
                getFixedRollers(tb, "right_fixed_rollers"),
                getVec3List(tb, "left_support_rollers"),
                getVec3List(tb, "right_support_rollers"),
                getDouble(tb, "rest_sag_m", 0.03),
                getDouble(tb, "max_sag_m", 0.15),
                parseTrackUvScroll(tb.has("uv_scroll") && tb.get("uv_scroll").isJsonObject()
                        ? tb.getAsJsonObject("uv_scroll") : null)
        );
    }

    private static TrackUvScrollConfig parseTrackUvScroll(JsonObject uv) {
        if (uv == null) {
            return TrackUvScrollConfig.DISABLED;
        }
        boolean enabled = !uv.has("enabled") || uv.get("enabled").getAsBoolean();
        String modeRaw = getString(uv, "animation_mode", enabled ? "GEOMETRY_SCROLL" : "NONE").toUpperCase(Locale.ROOT);
        TrackAnimationMode mode = switch (modeRaw) {
            case "UV_SCROLL", "UV_ONLY" -> TrackAnimationMode.UV_SCROLL;
            case "NONE", "OFF", "DISABLED" -> TrackAnimationMode.NONE;
            default -> TrackAnimationMode.GEOMETRY_SCROLL;
        };
        if (!enabled) {
            mode = TrackAnimationMode.NONE;
        }
        String axis = getString(uv, "axis", "U").toUpperCase(Locale.ROOT);
        boolean vFixed = getBoolean(uv, "v_fixed", "U".equals(axis));
        TrackUvScrollSideConfig left = parseTrackUvScrollSide(
                uv.has("left") && uv.get("left").isJsonObject() ? uv.getAsJsonObject("left") : null);
        TrackUvScrollSideConfig right = parseTrackUvScrollSide(
                uv.has("right") && uv.get("right").isJsonObject() ? uv.getAsJsonObject("right") : null);
        if (!left.isValid() && right.isValid()) {
            left = right;
        } else if (!right.isValid() && left.isValid()) {
            right = left;
        }
        return new TrackUvScrollConfig(enabled, mode, axis, vFixed, left, right);
    }

    private static TrackUvScrollSideConfig parseTrackUvScrollSide(JsonObject side) {
        if (side == null) {
            return TrackUvScrollSideConfig.DISABLED;
        }
        int plateCount = (int) Math.round(getDouble(side, "plate_count", 0.0));
        double restM = getDouble(side, "rest_m", 0.0);
        double pitchM = getDouble(side, "pitch_m", 0.0);
        double periodM = getDouble(side, "period_m", 0.0);
        double uPerPlate = getDouble(side, "u_per_plate", 0.0);
        double uPerPeriod = getDouble(side, "u_per_period", 0.0);
        double uPerM = getDouble(side, "u_per_m",
                (periodM > 1e-9 && uPerPeriod > 0.0) ? (uPerPeriod / periodM) : 0.0);
        return new TrackUvScrollSideConfig(plateCount, restM, pitchM, periodM, uPerM, uPerPlate, uPerPeriod);
    }

    private static List<FixedRollerConfig> getFixedRollers(JsonObject obj, String key) {
        List<FixedRollerConfig> out = new ArrayList<>();
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return out;
        for (JsonElement el : obj.getAsJsonArray(key)) {
            JsonObject o = el.getAsJsonObject();
            out.add(new FixedRollerConfig(
                    getString(o, "bone", ""),
                    getVec3(o, "center", Vec3d.Companion.getZERO()),
                    getDouble(o, "radius", 0.35)
            ));
        }
        return out;
    }

    private static List<String> getStringList(JsonObject obj, String key) {
        List<String> out = new ArrayList<>();
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return out;
        for (JsonElement el : obj.getAsJsonArray(key)) out.add(el.getAsString());
        return out;
    }

    private static List<Double> getDoubleList(JsonObject obj, String key) {
        List<Double> out = new ArrayList<>();
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return out;
        for (JsonElement el : obj.getAsJsonArray(key)) {
            if (el.isJsonPrimitive()) out.add(el.getAsDouble());
        }
        return out;
    }

    private static List<Vec3d> getVec3List(JsonObject obj, String key) {
        List<Vec3d> out = new ArrayList<>();
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return out;
        for (JsonElement el : obj.getAsJsonArray(key)) {
            if (!el.isJsonArray()) continue;
            JsonArray arr = el.getAsJsonArray();
            if (arr.size() >= 3) {
                out.add(new Vec3d(arr.get(0).getAsDouble(), arr.get(1).getAsDouble(), arr.get(2).getAsDouble()));
            }
        }
        return List.copyOf(out);
    }

    private static Vec3d getVec3(JsonObject obj, String key, Vec3d def) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return def;
        JsonArray arr = obj.getAsJsonArray(key);
        if (arr.size() < 3) return def;
        return new Vec3d(arr.get(0).getAsDouble(), arr.get(1).getAsDouble(), arr.get(2).getAsDouble());
    }

    private static double getDouble(JsonObject obj, String key, double def) {
        return (obj != null && obj.has(key)) ? obj.get(key).getAsDouble() : def;
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean def) {
        return (obj != null && obj.has(key)) ? obj.get(key).getAsBoolean() : def;
    }

    private static String getString(JsonObject obj, String key, String def) {
        return (obj != null && obj.has(key)) ? obj.get(key).getAsString() : def;
    }
}
