package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import io.kaguya.ywzjphys.api.VehicleModulesConfig;
import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;

/**
 * 1:1 复刻 Squad 装甲载具总血条 + 模块化载具血量机制（纯状态与分区受击/维修引擎，支持独立单元测试）：
 *
 * - **总车体血量（Hull HP）**：标准 MBT 3000 HP，归零即摧毁；
 * - **5 大独立功能模块**：
 *   1. {@link Module#ENGINE}（600 HP）：归零强制引擎熄火瘫痪并冒黑烟火花，受损 <50% 动力衰减至 65%；
 *   2. {@link Module#LEFT_TRACK}（450 HP）：归零左侧履带断履锁死（单断原地画圈，双断定身）；
 *   3. {@link Module#RIGHT_TRACK}（450 HP）：归零右侧履带断履锁死；
 *   4. {@link Module#TURRET}（650 HP）：归零炮塔环受损卡滞（转向速率降至 15%），受损 <50% 降至 60%；
 *   5. {@link Module#AMMO_RACK}（1000 HP）：归零触发 Squad 经典弹药架起火殉爆（Cook-off，持续 20 s 每秒扣 150 HP 总血，
 *      车外使用维修工具将弹药架修回 >25% 可成功灭火抢救！）。
 */
public final class VehicleModuleHealth {
    public enum Module {
        ENGINE,
        LEFT_TRACK,
        RIGHT_TRACK,
        TURRET,
        AMMO_RACK
    }

    public static final float DEFAULT_HULL_MAX_HP = 3000.0f;
    public static final float DEFAULT_ENGINE_MAX_HP = 600.0f;
    public static final float DEFAULT_TRACK_MAX_HP = 450.0f;
    public static final float DEFAULT_TURRET_MAX_HP = 650.0f;
    public static final float DEFAULT_AMMO_RACK_MAX_HP = 1000.0f;

    /** 弹药架起火后每秒扣除的总车体血量（3000 / 20 s = 150 HP/s，1:1 对齐 Squad ~20 s Cook-off 殉爆）。 */
    public static final float COOK_OFF_HULL_DPS = 150.0f;
    /** 瘫痪模块恢复可用所需的最低修复比例（Squad 经典 25% 恢复阈值）。 */
    public static final float MODULE_RECOVERY_RATIO = 0.25f;

    public static final int SEVERITY_HEALTHY = 0;  // > 70%（白）
    public static final int SEVERITY_DAMAGED = 1;  // 35% ~ 70%（黄）
    public static final int SEVERITY_CRITICAL = 2; // 1% ~ 35%（橙）
    public static final int SEVERITY_DESTROYED = 3;// 0%（红）

    public record DamageOutcome(
            float hullDamageApplied,
            @Nullable Module primaryModule,
            float primaryModuleDamage,
            boolean cookOffTriggeredNow
    ) {}

    private final VehicleModulesConfig profile;
    private final float hullMaxHp;
    private final float engineMaxHp;
    private final float leftTrackMaxHp;
    private final float rightTrackMaxHp;
    private final float turretMaxHp;
    private final float ammoRackMaxHp;
    private final float cookOffHullDps;
    private final float moduleRecoveryRatio;

    private float hullHp;
    private float engineHp;
    private float leftTrackHp;
    private float rightTrackHp;
    private float turretHp;
    private float ammoRackHp;

    private boolean engineDisabled;
    private boolean leftTrackDisabled;
    private boolean rightTrackDisabled;
    private boolean turretDisabled;
    private boolean cookingOff;

    public VehicleModuleHealth() {
        this(VehicleModulesConfig.DEFAULT, VehicleModulesConfig.DEFAULT.hullMaxHp());
    }

    public VehicleModuleHealth(VehicleModulesConfig profile, float effectiveHullMaxHp) {
        this.profile = profile == null ? VehicleModulesConfig.DEFAULT : profile;
        this.hullMaxHp = Math.max(100.0f, effectiveHullMaxHp > 0.0f ? effectiveHullMaxHp : this.profile.hullMaxHp());
        this.engineMaxHp = Math.max(50.0f, this.profile.engineMaxHp());
        this.leftTrackMaxHp = Math.max(50.0f, this.profile.leftTrackMaxHp());
        this.rightTrackMaxHp = Math.max(50.0f, this.profile.rightTrackMaxHp());
        this.turretMaxHp = Math.max(50.0f, this.profile.turretMaxHp());
        this.ammoRackMaxHp = Math.max(50.0f, this.profile.ammoRackMaxHp());
        this.cookOffHullDps = Math.max(0.0f, this.profile.cookOffHullDps());
        this.moduleRecoveryRatio = Math.max(0.05f, Math.min(0.95f, this.profile.moduleRecoveryRatio()));
        resetFull();
    }

    public VehicleModuleHealth(
            float hullMaxHp,
            float engineMaxHp,
            float leftTrackMaxHp,
            float rightTrackMaxHp,
            float turretMaxHp,
            float ammoRackMaxHp
    ) {
        this(new VehicleModulesConfig(
                hullMaxHp, engineMaxHp, leftTrackMaxHp, rightTrackMaxHp, turretMaxHp, ammoRackMaxHp,
                COOK_OFF_HULL_DPS, MODULE_RECOVERY_RATIO,
                VehicleModulesConfig.DEFAULT.trackMaxY(),
                VehicleModulesConfig.DEFAULT.trackMinAbsX(),
                VehicleModulesConfig.DEFAULT.turretMinY(),
                VehicleModulesConfig.DEFAULT.engineMaxZ(),
                VehicleModulesConfig.DEFAULT.turretBustleAmmoRack(),
                VehicleModulesConfig.DEFAULT.bustleMaxZ(),
                VehicleModulesConfig.DEFAULT.bustleMaxAbsX(),
                VehicleModulesConfig.DEFAULT.bustleAmmoDamageMultiplier(),
                VehicleModulesConfig.DEFAULT.hullAmmoMaxAbsZ(),
                VehicleModulesConfig.DEFAULT.hullAmmoMinY(),
                VehicleModulesConfig.DEFAULT.hullAmmoMaxAbsX(),
                VehicleModulesConfig.DEFAULT.hullAmmoDamageMultiplier()
        ), hullMaxHp);
    }

    public void resetFull() {
        this.hullHp = hullMaxHp;
        this.engineHp = engineMaxHp;
        this.leftTrackHp = leftTrackMaxHp;
        this.rightTrackHp = rightTrackMaxHp;
        this.turretHp = turretMaxHp;
        this.ammoRackHp = ammoRackMaxHp;
        this.engineDisabled = false;
        this.leftTrackDisabled = false;
        this.rightTrackDisabled = false;
        this.turretDisabled = false;
        this.cookingOff = false;
    }

    /** 将外部实体血量变动同步到总车体血量（防止插件/指令直接 setHealth 产生脱节）。 */
    public void syncHullHealthFromEntity(float entityHealth, float entityMaxHealth) {
        if (entityMaxHealth <= 1.0f || !Float.isFinite(entityHealth)) return;
        float ratio = Math.max(0.0f, Math.min(1.0f, entityHealth / entityMaxHealth));
        this.hullHp = ratio * this.hullMaxHp;
        if (this.hullHp <= 0.0f) {
            this.cookingOff = false;
        }
    }

    /**
     * 按当前载具绑定的数据驱动 {@link VehicleModulesConfig} 局部装甲分区规则结算一次受击伤害。
     *
     * @param localHitPos 命中点在载具底盘局部坐标系中的位置（单位：米，+X 右 / +Y 上 / +Z 车头）；若为 null 则视为无定位通用伤
     * @param rawDamage   原始伤害值
     * @param explosive   是否为高爆/破片溅射伤害
     */
    public DamageOutcome applyLocalizedDamage(
            @Nullable Vec3d localHitPos,
            float rawDamage,
            boolean explosive
    ) {
        return applyLocalizedDamageInternal(localHitPos, rawDamage, explosive, this.profile);
    }

    /**
     * 兼容旧版调用签名的重载：仅覆盖炮塔尾舱弹药架标志与主/副弹药架倍率，其余参数继续由数据驱动配置决定。
     */
    public DamageOutcome applyLocalizedDamage(
            @Nullable Vec3d localHitPos,
            float rawDamage,
            boolean explosive,
            boolean turretBustleAmmoRack
    ) {
        VehicleModulesConfig effective = new VehicleModulesConfig(
                profile.hullMaxHp(), profile.engineMaxHp(), profile.leftTrackMaxHp(),
                profile.rightTrackMaxHp(), profile.turretMaxHp(), profile.ammoRackMaxHp(),
                profile.cookOffHullDps(), profile.moduleRecoveryRatio(),
                profile.trackMaxY(), profile.trackMinAbsX(), profile.turretMinY(), profile.engineMaxZ(),
                turretBustleAmmoRack,
                profile.bustleMaxZ(), profile.bustleMaxAbsX(), profile.bustleAmmoDamageMultiplier(),
                profile.hullAmmoMaxAbsZ(), profile.hullAmmoMinY(), profile.hullAmmoMaxAbsX(),
                turretBustleAmmoRack ? 0.65 : 1.05
        );
        return applyLocalizedDamageInternal(localHitPos, rawDamage, explosive, effective);
    }

    private DamageOutcome applyLocalizedDamageInternal(
            @Nullable Vec3d localHitPos,
            float rawDamage,
            boolean explosive,
            VehicleModulesConfig cfg
    ) {
        if (!Float.isFinite(rawDamage) || rawDamage <= 0.0f) {
            return new DamageOutcome(0.0f, null, 0.0f, false);
        }
        boolean wasCooking = this.cookingOff;
        Module primary = null;
        float primaryDmg = 0.0f;
        float hullDmg;

        if (localHitPos == null) {
            hullDmg = rawDamage;
            if (explosive) {
                float splash = rawDamage * 0.22f;
                damageModuleInternal(Module.LEFT_TRACK, splash);
                damageModuleInternal(Module.RIGHT_TRACK, splash);
                damageModuleInternal(Module.TURRET, splash * 0.6f);
            }
        } else {
            double lx = localHitPos.getX();
            double ly = localHitPos.getY();
            double lz = localHitPos.getZ();

            // 1. 两侧行走机构/履带区
            if (ly <= cfg.trackMaxY() && Math.abs(lx) >= cfg.trackMinAbsX()) {
                primary = lx < 0.0 ? Module.LEFT_TRACK : Module.RIGHT_TRACK;
                primaryDmg = rawDamage * (explosive ? 1.15f : 0.95f);
                damageModuleInternal(primary, primaryDmg);
                hullDmg = rawDamage * 0.30f;
            }
            // 2. 炮塔/炮架区（可选炮塔尾舱弹药架）
            else if (ly >= cfg.turretMinY()) {
                primary = Module.TURRET;
                primaryDmg = rawDamage * 0.85f;
                damageModuleInternal(Module.TURRET, primaryDmg);
                if (cfg.turretBustleAmmoRack() && lz <= cfg.bustleMaxZ() && Math.abs(lx) <= cfg.bustleMaxAbsX()) {
                    float ammoDmg = (float) (rawDamage * cfg.bustleAmmoDamageMultiplier());
                    damageModuleInternal(Module.AMMO_RACK, ammoDmg);
                    primary = Module.AMMO_RACK;
                    primaryDmg = ammoDmg;
                }
                hullDmg = rawDamage * 0.85f;
            }
            // 3. 车尾动力舱引擎区
            else if (lz <= cfg.engineMaxZ()) {
                primary = Module.ENGINE;
                primaryDmg = rawDamage * 0.95f;
                damageModuleInternal(Module.ENGINE, primaryDmg);
                hullDmg = rawDamage * 0.90f;
            }
            // 4. 车体中段弹药仓区
            else if (Math.abs(lz) <= cfg.hullAmmoMaxAbsZ()
                    && ly >= cfg.hullAmmoMinY()
                    && Math.abs(lx) <= cfg.hullAmmoMaxAbsX()) {
                primary = Module.AMMO_RACK;
                primaryDmg = (float) (rawDamage * cfg.hullAmmoDamageMultiplier());
                damageModuleInternal(Module.AMMO_RACK, primaryDmg);
                hullDmg = rawDamage * 0.95f;
            }
            // 5. 车体首上/首下装甲区
            else {
                hullDmg = rawDamage;
                if (explosive) {
                    damageModuleInternal(lx < 0.0 ? Module.LEFT_TRACK : Module.RIGHT_TRACK, rawDamage * 0.35f);
                }
            }
        }

        hullHp = Math.max(0.0f, hullHp - hullDmg);
        boolean triggeredNow = !wasCooking && this.cookingOff;
        return new DamageOutcome(hullDmg, primary, primaryDmg, triggeredNow);
    }

    /** 显式对指定模块施加伤害（供精确测试与特殊事件调用）。 */
    public void damageModule(Module module, float amount) {
        if (!Float.isFinite(amount) || amount <= 0.0f) return;
        damageModuleInternal(module, amount);
    }

    private void damageModuleInternal(Module module, float amount) {
        switch (module) {
            case ENGINE -> {
                engineHp = Math.max(0.0f, engineHp - amount);
                if (engineHp <= 0.0f) engineDisabled = true;
            }
            case LEFT_TRACK -> {
                leftTrackHp = Math.max(0.0f, leftTrackHp - amount);
                if (leftTrackHp <= 0.0f) leftTrackDisabled = true;
            }
            case RIGHT_TRACK -> {
                rightTrackHp = Math.max(0.0f, rightTrackHp - amount);
                if (rightTrackHp <= 0.0f) rightTrackDisabled = true;
            }
            case TURRET -> {
                turretHp = Math.max(0.0f, turretHp - amount);
                if (turretHp <= 0.0f) turretDisabled = true;
            }
            case AMMO_RACK -> {
                ammoRackHp = Math.max(0.0f, ammoRackHp - amount);
                if (ammoRackHp <= 0.0f && hullHp > 0.0f) {
                    cookingOff = true;
                }
            }
        }
    }

    /**
     * 每 20 Hz 服务端 tick 推进弹药架殉爆燃烧（Cook-off）。
     * 返回本 tick 应额外扣除的实体总血量（若未起火则返回 0）。
     */
    public float stepCookOffTick(double dtSeconds) {
        if (!cookingOff || hullHp <= 0.0f || dtSeconds <= 0.0) {
            return 0.0f;
        }
        float dmg = (float) (cookOffHullDps * dtSeconds);
        hullHp = Math.max(0.0f, hullHp - dmg);
        if (hullHp <= 0.0f) {
            cookingOff = false;
        }
        return dmg;
    }

    /**
     * 车外维修工具单次修复：严格对齐 Squad 维修优先级：
     * 1. 若弹药架正在起火殉爆，优先灭火并修复弹药架至恢复阈值；
     * 2. 修复全部瘫痪/受损模块（过 25% 自动解除瘫痪）；
     * 3. 同步恢复车体总血量。
     *
     * @return 本次实际回复的总车体血量（用于同步到实体 health）
     */
    public float applyRepair(float amount) {
        if (!Float.isFinite(amount) || amount <= 0.0f) return 0.0f;
        float modHeal = amount * 0.75f;
        if (cookingOff || ammoRackHp < ammoRackMaxHp) {
            ammoRackHp = Math.min(ammoRackMaxHp, ammoRackHp + modHeal * 1.4f);
            if (ammoRackHp >= ammoRackMaxHp * moduleRecoveryRatio) {
                cookingOff = false;
            }
        }
        if (leftTrackHp < leftTrackMaxHp) {
            leftTrackHp = Math.min(leftTrackMaxHp, leftTrackHp + modHeal);
            if (leftTrackHp >= leftTrackMaxHp * moduleRecoveryRatio) leftTrackDisabled = false;
        }
        if (rightTrackHp < rightTrackMaxHp) {
            rightTrackHp = Math.min(rightTrackMaxHp, rightTrackHp + modHeal);
            if (rightTrackHp >= rightTrackMaxHp * moduleRecoveryRatio) rightTrackDisabled = false;
        }
        if (engineHp < engineMaxHp) {
            engineHp = Math.min(engineMaxHp, engineHp + modHeal);
            if (engineHp >= engineMaxHp * moduleRecoveryRatio) engineDisabled = false;
        }
        if (turretHp < turretMaxHp) {
            turretHp = Math.min(turretMaxHp, turretHp + modHeal);
            if (turretHp >= turretMaxHp * moduleRecoveryRatio) turretDisabled = false;
        }
        float before = hullHp;
        hullHp = Math.min(hullMaxHp, hullHp + amount);
        return hullHp - before;
    }

    public boolean needsRepair() {
        return cookingOff
                || hullHp < hullMaxHp - 0.5f
                || engineHp < engineMaxHp - 0.5f
                || leftTrackHp < leftTrackMaxHp - 0.5f
                || rightTrackHp < rightTrackMaxHp - 0.5f
                || turretHp < turretMaxHp - 0.5f
                || ammoRackHp < ammoRackMaxHp - 0.5f;
    }

    // ---- 物理与战斗惩罚查询 ----

    public boolean isEngineDisabled() { return engineDisabled || engineHp <= 0.0f; }
    public boolean isLeftTrackDisabled() { return leftTrackDisabled || leftTrackHp <= 0.0f; }
    public boolean isRightTrackDisabled() { return rightTrackDisabled || rightTrackHp <= 0.0f; }
    public boolean isTurretDisabled() { return turretDisabled || turretHp <= 0.0f; }
    public boolean isCookingOff() { return cookingOff; }

    public double getEnginePowerScale() {
        if (isEngineDisabled()) return 0.0;
        float ratio = engineHp / engineMaxHp;
        if (ratio < 0.35f) return 0.50;
        if (ratio < 0.70f) return 0.75;
        return 1.0;
    }

    public double getTurretTraverseScale() {
        if (isTurretDisabled()) return 0.15;
        float ratio = turretHp / turretMaxHp;
        if (ratio < 0.35f) return 0.45;
        if (ratio < 0.70f) return 0.75;
        return 1.0;
    }

    // ---- 数值读取 & 百分比（供紧凑网络同步与 Squad UI 绘制） ----

    public float getHullHp() { return hullHp; }
    public float getHullMaxHp() { return hullMaxHp; }
    public float getEngineHp() { return engineHp; }
    public float getLeftTrackHp() { return leftTrackHp; }
    public float getRightTrackHp() { return rightTrackHp; }
    public float getTurretHp() { return turretHp; }
    public float getAmmoRackHp() { return ammoRackHp; }

    public byte getEnginePct() { return toPctByte(engineHp, engineMaxHp); }
    public byte getLeftTrackPct() { return toPctByte(leftTrackHp, leftTrackMaxHp); }
    public byte getRightTrackPct() { return toPctByte(rightTrackHp, rightTrackMaxHp); }
    public byte getTurretPct() { return toPctByte(turretHp, turretMaxHp); }
    public byte getAmmoRackPct() { return toPctByte(ammoRackHp, ammoRackMaxHp); }

    public byte packStatusFlags(boolean stabilizerOn) {
        int f = 0;
        if (cookingOff) f |= 1;
        if (isLeftTrackDisabled()) f |= 2;
        if (isRightTrackDisabled()) f |= 4;
        if (isEngineDisabled()) f |= 8;
        if (isTurretDisabled()) f |= 16;
        if (stabilizerOn) f |= 32;
        return (byte) f;
    }

    public static int severityForPct(int pct, boolean disabledFlag) {
        if (disabledFlag || pct <= 0) return SEVERITY_DESTROYED;
        if (pct <= 35) return SEVERITY_CRITICAL;
        if (pct <= 70) return SEVERITY_DAMAGED;
        return SEVERITY_HEALTHY;
    }

    private static byte toPctByte(float hp, float maxHp) {
        if (maxHp <= 0.0f) return 0;
        return (byte) Math.max(0, Math.min(100, Math.round((hp / maxHp) * 100.0f)));
    }

    // ---- NBT 持久化 ----

    public CompoundTag saveNbt() {
        CompoundTag tag = new CompoundTag();
        tag.putFloat("HullHp", hullHp);
        tag.putFloat("EngineHp", engineHp);
        tag.putFloat("LeftTrackHp", leftTrackHp);
        tag.putFloat("RightTrackHp", rightTrackHp);
        tag.putFloat("TurretHp", turretHp);
        tag.putFloat("AmmoRackHp", ammoRackHp);
        tag.putBoolean("EngineDisabled", engineDisabled);
        tag.putBoolean("LeftTrackDisabled", leftTrackDisabled);
        tag.putBoolean("RightTrackDisabled", rightTrackDisabled);
        tag.putBoolean("TurretDisabled", turretDisabled);
        tag.putBoolean("CookingOff", cookingOff);
        return tag;
    }

    public void loadNbt(@Nullable CompoundTag tag) {
        if (tag == null) return;
        if (tag.contains("HullHp")) hullHp = Math.max(0.0f, Math.min(hullMaxHp, tag.getFloat("HullHp")));
        if (tag.contains("EngineHp")) engineHp = Math.max(0.0f, Math.min(engineMaxHp, tag.getFloat("EngineHp")));
        if (tag.contains("LeftTrackHp")) leftTrackHp = Math.max(0.0f, Math.min(leftTrackMaxHp, tag.getFloat("LeftTrackHp")));
        if (tag.contains("RightTrackHp")) rightTrackHp = Math.max(0.0f, Math.min(rightTrackMaxHp, tag.getFloat("RightTrackHp")));
        if (tag.contains("TurretHp")) turretHp = Math.max(0.0f, Math.min(turretMaxHp, tag.getFloat("TurretHp")));
        if (tag.contains("AmmoRackHp")) ammoRackHp = Math.max(0.0f, Math.min(ammoRackMaxHp, tag.getFloat("AmmoRackHp")));
        engineDisabled = tag.getBoolean("EngineDisabled") || engineHp <= 0.0f;
        leftTrackDisabled = tag.getBoolean("LeftTrackDisabled") || leftTrackHp <= 0.0f;
        rightTrackDisabled = tag.getBoolean("RightTrackDisabled") || rightTrackHp <= 0.0f;
        turretDisabled = tag.getBoolean("TurretDisabled") || turretHp <= 0.0f;
        cookingOff = tag.getBoolean("CookingOff") && hullHp > 0.0f;
    }
}
