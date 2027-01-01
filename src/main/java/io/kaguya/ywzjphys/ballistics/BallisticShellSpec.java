package io.kaguya.ywzjphys.ballistics;

import com.google.gson.JsonObject;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.BallisticConfig;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.DensityFunction;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.RealisticTrajectory;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.TrajectoryResult;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.TrajectorySample;
import net.minecraft.world.phys.Vec3;

/**
 * 通用、数据驱动的弹药外弹道与终端穿深物理规格（零车型/零武器硬编码）。
 * <p>
 * 全面对接 {@link io.github.sweetzonzi.ballistics_framework.api.trajectory.RealisticTrajectory}：
 * <ul>
 *   <li>外弹道使用 SI 国际单位制二次空气阻力 + 重力半隐式欧拉积分（{@code dt = 0.05s} 或多子步）；</li>
 *   <li>每发炮弹同时保有物理真实气动外形（质量、横截面积、Cd、初速）与归零距标定角，保证弹着点与对应炮镜分划严丝合缝；</li>
 *   <li>终端穿深严格区分动能穿甲弹（APFSDS/APDS/MG 随飞行剩余速度比按 Lanz-Odermatt 规律衰减）与化学能弹（HEAT/HESH/HE 零距离衰减）。</li>
 * </ul>
 */
public final class BallisticShellSpec {
    public enum ShellType {
        APFSDS(true, false, 78.0f, 72.0f, 3.0f, 0.35f),
        APDS(true, false, 74.0f, 68.0f, 2.5f, 0.45f),
        HEAT(false, true, 82.0f, 76.0f, 0.5f, 0.0f),
        HESH(false, true, 76.0f, 70.0f, 0.0f, 0.0f),
        HE(false, true, 74.0f, 68.0f, 0.0f, 0.0f),
        COAX_AP(true, false, 72.0f, 65.0f, 2.0f, 0.50f);

        public final boolean kinetic;
        public final boolean chemical;
        public final float defaultAutoRicochetDeg;
        public final float defaultStartRicochetDeg;
        public final float defaultNormalizationDeg;
        /** 穿深与速度幂次：APFSDS 穿深大致 ~ (v/v0)^1.6，化学能为 0（不随飞行距离衰减）。 */
        public final float velocityPenExponent;

        ShellType(boolean kinetic, boolean chemical, float autoRico, float startRico, float normDeg, float velExp) {
            this.kinetic = kinetic;
            this.chemical = chemical;
            this.defaultAutoRicochetDeg = autoRico;
            this.defaultStartRicochetDeg = startRico;
            this.defaultNormalizationDeg = normDeg;
            this.velocityPenExponent = velExp;
        }

        public static ShellType parse(String raw) {
            if (raw == null || raw.isBlank()) return APFSDS;
            try {
                return ShellType.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return APFSDS;
            }
        }
    }

    public static final double STANDARD_GRAVITY = 9.80665;
    public static final float DEFAULT_OPTICS_BASE_FOV_DEG = 70.0f;

    private final String weaponId;
    private final ShellType shellType;
    private final float caliberMm;
    private final float massKg;
    private final float crossSectionM2;
    private final float dragCoefficient;
    /** 物理积分用出膛速度（m/s），直接与炮镜分划测距刻线联合标定。 */
    private final float muzzleVelocityMs;
    /** 重力加速度（m/s²），默认 9.80665 m/s²。 */
    private final float gravityMs2;
    /** 炮口归零距离（m），默认 300 m（在归零距离处弹道正好穿过炮镜中心零点）。 */
    private final float zeroRangeM;
    /** 0 米基准垂直 RHA 穿深（mm）。 */
    private final float penetration0mMm;
    /** 穿深对速度比衰减幂次（动能弹默认 1.6，化学能为 0）。 */
    private final float velocityPenPower;
    /** 跳弹起始角与必跳角（入射角，0°=垂直入射，90°=纯掠射）。 */
    private final float ricochetStartDeg;
    private final float autoRicochetDeg;
    /** 弹头转正角（度，穿甲杆与装甲接触时的向法线偏折）。 */
    private final float normalizationDeg;
    /** 击穿后的基准车体伤害（与 Squad 3000 HP 主战坦克生态严格平衡）。 */
    private final float baseDamage;
    /** 击穿后破片锥强度倍率（APFSDS/HESH/HEAT 高后效，小口径低后效）。 */
    private final float spallPower;
    /** 破片锥半顶角（度）。 */
    private final float spallHalfAngleDeg;
    /** 标定所对应的炮镜参考放大倍率（用于焦面严格锁定）。 */
    private final float calibratedZoom;
    /** 标定所对应的炮镜贴图缩放因子 reticleScale。 */
    private final float calibratedReticleScale;
    /** 光学瞄准镜相对炮管耳轴中心的高差（m，用于近距视差归零）。 */
    private final float sightHeightAboveBoreM;

    private final BallisticConfig bfConfig;
    private final double zeroElevationRad;

    public BallisticShellSpec(
            String weaponId,
            ShellType shellType,
            float caliberMm,
            float massKg,
            float crossSectionM2,
            float dragCoefficient,
            float muzzleVelocityMs,
            float gravityMs2,
            float zeroRangeM,
            float penetration0mMm,
            float velocityPenPower,
            float ricochetStartDeg,
            float autoRicochetDeg,
            float normalizationDeg,
            float baseDamage,
            float spallPower,
            float spallHalfAngleDeg,
            float calibratedZoom,
            float calibratedReticleScale,
            float sightHeightAboveBoreM
    ) {
        this.weaponId = weaponId;
        this.shellType = shellType != null ? shellType : ShellType.APFSDS;
        this.caliberMm = Math.max(5.0f, caliberMm);
        this.massKg = Math.max(0.005f, massKg);
        this.crossSectionM2 = Math.max(1.0e-5f, crossSectionM2);
        this.dragCoefficient = Math.max(0.0f, dragCoefficient);
        this.muzzleVelocityMs = Math.max(30.0f, muzzleVelocityMs);
        this.gravityMs2 = gravityMs2 > 0.0f ? gravityMs2 : (float) STANDARD_GRAVITY;
        this.zeroRangeM = Math.max(0.0f, zeroRangeM);
        this.penetration0mMm = Math.max(1.0f, penetration0mMm);
        this.velocityPenPower = this.shellType.chemical ? 0.0f : Math.max(0.0f, velocityPenPower);
        this.ricochetStartDeg = ricochetStartDeg > 0.0f ? ricochetStartDeg : this.shellType.defaultStartRicochetDeg;
        this.autoRicochetDeg = autoRicochetDeg > 0.0f ? autoRicochetDeg : this.shellType.defaultAutoRicochetDeg;
        this.normalizationDeg = normalizationDeg >= 0.0f ? normalizationDeg : this.shellType.defaultNormalizationDeg;
        this.baseDamage = Math.max(1.0f, baseDamage);
        this.spallPower = Math.max(0.1f, spallPower);
        this.spallHalfAngleDeg = Math.max(6.0f, Math.min(45.0f, spallHalfAngleDeg));
        this.calibratedZoom = Math.max(1.0f, calibratedZoom);
        this.calibratedReticleScale = Math.max(0.1f, calibratedReticleScale);
        this.sightHeightAboveBoreM = sightHeightAboveBoreM;
        this.bfConfig = new BallisticConfig(
                this.dragCoefficient,
                this.massKg,
                this.crossSectionM2,
                this.gravityMs2,
                0.025f, // 40 Hz 精细子步积分（每 MC tick 两步，高精度零漂移）
                400     // 最长 10 秒模拟（覆盖 > 3500 m 弹道）
        );
        this.zeroElevationRad = computeZeroElevationRadInternal();
    }

    public String weaponId() { return weaponId; }
    public ShellType shellType() { return shellType; }
    public float caliberMm() { return caliberMm; }
    public float massKg() { return massKg; }
    public float crossSectionM2() { return crossSectionM2; }
    public float dragCoefficient() { return dragCoefficient; }
    public float muzzleVelocityMs() { return muzzleVelocityMs; }
    public float gravityMs2() { return gravityMs2; }
    public float zeroRangeM() { return zeroRangeM; }
    public float penetration0mMm() { return penetration0mMm; }
    public float velocityPenPower() { return velocityPenPower; }
    public float ricochetStartDeg() { return ricochetStartDeg; }
    public float autoRicochetDeg() { return autoRicochetDeg; }
    public float normalizationDeg() { return normalizationDeg; }
    public float baseDamage() { return baseDamage; }
    public float spallPower() { return spallPower; }
    public float spallHalfAngleDeg() { return spallHalfAngleDeg; }
    public float calibratedZoom() { return calibratedZoom; }
    public float calibratedReticleScale() { return calibratedReticleScale; }
    public float sightHeightAboveBoreM() { return sightHeightAboveBoreM; }
    public BallisticConfig ballisticConfig() { return bfConfig; }
    public double zeroElevationRad() { return zeroElevationRad; }

    /**
     * 使用 BallisticsFramework 的 {@link RealisticTrajectory} 严格按二次空气阻力 + 重力前向积分，
     * 求解该炮弹在水平距离 {@code rangeM} 处的精确落高（相对于水平发射轴，向下为负）。
     */
    public double simulateDropMetersAtRange(double rangeM, double launchElevationRad, DensityFunction density) {
        if (rangeM <= 0.1) return 0.0;
        double vx = muzzleVelocityMs * Math.cos(launchElevationRad);
        double vy = muzzleVelocityMs * Math.sin(launchElevationRad);
        TrajectoryResult res = RealisticTrajectory.forwardSolve(
                Vec3.ZERO, new Vec3(0.0, vy, vx), bfConfig,
                density != null ? density : DensityFunction.SEA_LEVEL
        );
        TrajectorySample prev = null;
        for (TrajectorySample s : res.samples()) {
            double z = s.position().z;
            if (z >= rangeM) {
                if (prev == null) return s.position().y;
                double dz = z - prev.position().z;
                double t = dz > 1e-6 ? (rangeM - prev.position().z) / dz : 1.0;
                return prev.position().y + (s.position().y - prev.position().y) * t;
            }
            prev = s;
        }
        return prev != null ? prev.position().y : 0.0;
    }

    /**
     * 求解在归零距离 {@code zeroRangeM} 处精确抵消重力下坠 + 瞄具高度视差所需的炮管仰角（弧度）。
     */
    private double computeZeroElevationRadInternal() {
        if (zeroRangeM <= 1.0f) return 0.0;
        double targetY = sightHeightAboveBoreM;
        double lo = -0.02, hi = 0.12;
        for (int i = 0; i < 18; i++) {
            double mid = 0.5 * (lo + hi);
            double y = simulateDropMetersAtRange(zeroRangeM, mid, DensityFunction.SEA_LEVEL);
            if (y < targetY) lo = mid;
            else hi = mid;
        }
        return 0.5 * (lo + hi);
    }

    /**
     * 计算在任意目标距离 {@code rangeM} 处，当炮管处于归零基准仰角水平射击时，
     * 弹着点相对炮镜中心十字的向下密位俯仰角（弧度，正值表示在中心下方）。
     */
    public double computeReticleDropAngleRad(double rangeM) {
        if (rangeM <= 1.0) return 0.0;
        double yAtRange = simulateDropMetersAtRange(rangeM, zeroElevationRad, DensityFunction.SEA_LEVEL);
        // 光学视线在高度 sightHeightAboveBoreM 水平延伸，故落点相对视线的下坠量为 (sightHeight - yAtRange)
        double dropBelowSight = sightHeightAboveBoreM - yAtRange;
        return Math.atan2(dropBelowSight, rangeM);
    }

    /**
     * 将给定炮镜分划贴图（1024×1024）上某刻线距中心向下的像素偏移 {@code dyPx}
     * 换算为在标定参考视场（70° FOV / calibratedZoom）下的真实密位俯仰角（弧度）。
     */
    public double reticlePixelToDropAngleRad(double dyPx) {
        double tanHalfBase = Math.tan(Math.toRadians(DEFAULT_OPTICS_BASE_FOV_DEG * 0.5));
        double normHalfScreen = (dyPx / 1024.0) * (4.0 * 0.82 * calibratedReticleScale);
        return Math.atan(normHalfScreen * tanHalfBase / calibratedZoom);
    }

    /**
     * 计算炮弹以当前瞬时速度 {@code currentSpeedMs} 命中时的真实有效穿深（mm RHA）：
     * - 动能弹（APFSDS / APDS / 机枪弹）：按 Lanz-Odermatt 速度衰减律 {@code pen0 * (v / v0)^p}；
     * - 化学能弹（HEAT / HESH / HE）：破甲射流/碎甲能量由炸药爆速决定，与距离及飞行速度无关！
     */
    public float computePenetrationAtSpeed(double currentSpeedMs) {
        if (shellType.chemical || velocityPenPower <= 1e-4f) {
            return penetration0mMm;
        }
        double ratio = Math.max(0.15, Math.min(1.15, currentSpeedMs / Math.max(1.0, muzzleVelocityMs)));
        return (float) (penetration0mMm * Math.pow(ratio, velocityPenPower));
    }

    /**
     * 在任意 MC 实弹飞行 tick（{@code dtSeconds = 0.05s}）中，执行与 {@link RealisticTrajectory} 数学完全一致的
     * 二次空气阻力 + 重力多子步半隐式欧拉积分，确保真实飞行炮弹与 BallisticsFramework 离线轨迹解算 0.000 m 零漂移！
     *
     * @param posWorld 当前世界坐标（m）
     * @param velMs    当前速度矢量（m/s）
     * @param dtSeconds 本帧时间步长（通常 0.05 s）
     * @param density  大气密度函数（默认 {@link DensityFunction#MC_OVERWORLD}）
     * @param inWater  是否入水（入水大幅增加流体阻力）
     * @return 长度为 2 的数组 {@code [nextPosWorld, nextVelMs]}
     */
    public Vec3[] stepProjectileSI(Vec3 posWorld, Vec3 velMs, double dtSeconds, DensityFunction density, boolean inWater) {
        int subSteps = 2;
        double h = dtSeconds / subSteps;
        double px = posWorld.x, py = posWorld.y, pz = posWorld.z;
        double vx = velMs.x, vy = velMs.y, vz = velMs.z;
        DensityFunction df = density != null ? density : DensityFunction.MC_OVERWORLD;
        double dragFactorBase = 0.5 * dragCoefficient * crossSectionM2 / massKg;
        if (inWater) {
            dragFactorBase *= 35.0; // 水下高密度流体迅速减速
        }
        double gEff = inWater ? gravityMs2 * 0.6 : gravityMs2;

        for (int i = 0; i < subSteps; i++) {
            double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
            double rho = df.getDensity(px, py, pz);
            double k = rho * dragFactorBase * speed;
            // 数值稳定性守卫：单步阻力减速不超过当前速度的 60%
            double maxK = 0.6 / h;
            if (k > maxK) k = maxK;

            double ax = -k * vx;
            double ay = -gEff - k * vy;
            double az = -k * vz;

            vx += ax * h;
            vy += ay * h;
            vz += az * h;
            px += vx * h;
            py += vy * h;
            pz += vz * h;
        }
        return new Vec3[]{ new Vec3(px, py, pz), new Vec3(vx, vy, vz) };
    }

    /** 通用 JSON 反序列化，供所有数据包自由声明任意弹种的物理外弹道、穿深与炮镜标定参数。 */
    public static BallisticShellSpec fromJson(String weaponId, JsonObject o) {
        ShellType type = ShellType.parse(getStr(o, "shell_type", "APFSDS"));
        float cal = getFloat(o, "caliber_mm", 120.0f);
        float mass = getFloat(o, "mass_kg", type == ShellType.APFSDS ? 5.0f : 14.0f);
        float area = getFloat(o, "cross_section_m2",
                type == ShellType.APFSDS ? 0.00057f : (float) (Math.PI * Math.pow(cal * 0.0005, 2)));
        float cd = getFloat(o, "drag_coefficient", 0.30f);
        float v0 = getFloat(o, "muzzle_velocity_ms", 800.0f);
        float g = getFloat(o, "gravity_ms2", (float) STANDARD_GRAVITY);
        float zeroR = getFloat(o, "zero_range_m", 300.0f);
        float pen0 = getFloat(o, "penetration_0m_mm", 620.0f);
        float velPow = getFloat(o, "velocity_pen_power", type.chemical ? 0.0f : 1.6f);
        float ricoStart = getFloat(o, "ricochet_start_deg", type.defaultStartRicochetDeg);
        float autoRico = getFloat(o, "auto_ricochet_deg", type.defaultAutoRicochetDeg);
        float normDeg = getFloat(o, "normalization_deg", type.defaultNormalizationDeg);
        float baseDmg = getFloat(o, "base_damage", 900.0f);
        float spallPow = getFloat(o, "spall_power", 1.0f);
        float spallAng = getFloat(o, "spall_half_angle_deg", 22.0f);
        float calZoom = getFloat(o, "calibrated_zoom", 12.0f);
        float calScale = getFloat(o, "calibrated_reticle_scale", 0.564f);
        float sightH = getFloat(o, "sight_height_above_bore_m", 0.32f);
        return new BallisticShellSpec(
                weaponId, type, cal, mass, area, cd, v0, g, zeroR, pen0, velPow,
                ricoStart, autoRico, normDeg, baseDmg, spallPow, spallAng,
                calZoom, calScale, sightH
        );
    }

    private static String getStr(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }

    private static float getFloat(JsonObject o, String k, float def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsFloat() : def;
    }

    /** 构造通用的未知武器兜底规格（避免任何硬编码崩溃）。 */
    public static BallisticShellSpec fallbackFromCaliber(String weaponId, float caliberMm, float rawVelocityBlocksPerTick, float rawDamage) {
        float cal = Math.max(7.62f, caliberMm);
        float vMs = Math.max(120.0f, rawVelocityBlocksPerTick * 20.0f);
        ShellType type = cal >= 90.0f ? ShellType.APFSDS : ShellType.COAX_AP;
        float mass = cal >= 90.0f ? 5.0f : (cal >= 20.0f ? 0.25f : 0.01f);
        float area = (float) (Math.PI * Math.pow((cal * 0.0005), 2));
        float pen = cal >= 115.0f ? 620.0f : (cal >= 25.0f ? 85.0f : (cal >= 12.0f ? 28.0f : 12.0f));
        return new BallisticShellSpec(
                weaponId, type, cal, mass, area, 0.28f, vMs,
                (float) STANDARD_GRAVITY, 300.0f, pen, type.velocityPenExponent,
                type.defaultStartRicochetDeg, type.defaultAutoRicochetDeg, type.defaultNormalizationDeg,
                Math.max(10.0f, rawDamage), cal >= 90.0f ? 1.0f : 0.25f, 22.0f,
                10.0f, 0.564f, 0.28f
        );
    }
}
