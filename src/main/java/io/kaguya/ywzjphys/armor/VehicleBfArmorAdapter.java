package io.kaguya.ywzjphys.armor;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import io.github.sweetzonzi.ballistics_framework.api.ArmorLevel;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageApi;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageContext;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageExtensionKey;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageExtensions;
import io.github.sweetzonzi.ballistics_framework.api.BFDamageHandler;
import io.github.sweetzonzi.ballistics_framework.api.BFHurtTarget;
import io.github.sweetzonzi.ballistics_framework.api.PenetrationResult;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.armor.ArmorPenetrationSolver.SolveReport;
import io.kaguya.ywzjphys.ballistics.BallisticShellRegistry;
import io.kaguya.ywzjphys.ballistics.BallisticShellSpec;
import io.kaguya.ywzjphys.ballistics.BallisticsTrajectoryBridge;
import io.kaguya.ywzjphys.network.ClientVehicleVfxEventPacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.weapon.AmmoEntity;
import org.ywzj.vehicle.entity.weapon.BulletEntity;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用、零车型硬编码的 {@code BallisticsFramework} 终点甲弹对抗协议适配器。
 * <p>
 * 负责将：
 * <ol>
 *   <li>Blockbench MCP 构建并导出的 3D 装甲/ERA/SLAT/内部模块模型（{@link VehicleArmorModel}）；</li>
 *   <li>{@link ArmorPenetrationSolver} 3D 旋转 OBB 多层穿透/跳弹/过口径/破片锥算法；</li>
 *   <li>{@code BallisticsFramework} 协议管线（{@link BFHurtTarget} / {@link BFDamageApi#hurt} / {@link BFDamageHandler}）；</li>
 *   <li>物理跳弹反射二次飞行、独立 ERA 块消耗位图、炮闩短暂瘫痪、精准断点断履与 Squad 像素风特效广播</li>
 * </ol>
 * 融合成一条严谨、线程安全、对非受管原版载具 100% 透明的通用底层管线！
 */
public final class VehicleBfArmorAdapter {
    private static final double TICK_SECONDS = 0.05;

    /** 自定义 BallisticsFramework 扩展键：携带弹药物理规格与单次命中 3D 求解缓存。 */
    public static final BFDamageExtensionKey<BallisticShellSpec> EXT_SHELL_SPEC =
            BFDamageExtensions.register(
                    new ResourceLocation(YwzjPhysicRebuildMod.MOD_ID, "shell_spec"),
                    BallisticShellSpec.class,
                    () -> null
            );

    public static final BFDamageExtensionKey<SolveReport> EXT_SOLVE_REPORT =
            BFDamageExtensions.register(
                    new ResourceLocation(YwzjPhysicRebuildMod.MOD_ID, "armor_solve_report"),
                    SolveReport.class,
                    SolveReport::miss
            );

    /** 每辆受管载具的独立 ERA 反应装甲块已消耗位图（entityId -> 64-bit mask）。 */
    private static final Map<Integer, Long> DESTROYED_ERA_MASKS = new ConcurrentHashMap<>();
    /** 每辆受管载具的炮闩瘫痪截止 gameTime tick（命中炮闩或直击炮管时短暂禁炮）。 */
    private static final Map<Integer, Long> BREECH_DISABLED_UNTIL = new ConcurrentHashMap<>();

    private VehicleBfArmorAdapter() {}

    public static void initExtensions() {
        // 触发静态初始化，确保自定义扩展键在 CommonSetup 时即完成注册
        BFDamageExtensions.init();
    }

    public static long getDestroyedEraMask(int entityId) {
        return DESTROYED_ERA_MASKS.getOrDefault(entityId, 0L);
    }

    public static void markEraDestroyed(int entityId, int eraBitIndex) {
        if (eraBitIndex >= 0 && eraBitIndex < 64) {
            DESTROYED_ERA_MASKS.merge(entityId, 1L << eraBitIndex, (a, b) -> a | b);
        }
    }

    public static void resetEraMask(int entityId) {
        DESTROYED_ERA_MASKS.remove(entityId);
    }

    public static void disableBreechForTicks(AbstractVehicle vehicle, int ticks) {
        if (vehicle == null || ticks <= 0) return;
        long until = vehicle.level().getGameTime() + ticks;
        BREECH_DISABLED_UNTIL.merge(vehicle.getId(), until, Math::max);
    }

    public static boolean isBreechDisabled(@Nullable AbstractVehicle vehicle) {
        if (vehicle == null) return false;
        Long until = BREECH_DISABLED_UNTIL.get(vehicle.getId());
        if (until == null) return false;
        if (vehicle.level().getGameTime() >= until) {
            BREECH_DISABLED_UNTIL.remove(vehicle.getId());
            return false;
        }
        return true;
    }

    public static void clearEntity(int entityId) {
        DESTROYED_ERA_MASKS.remove(entityId);
        BREECH_DISABLED_UNTIL.remove(entityId);
    }

    public static void clearAll() {
        DESTROYED_ERA_MASKS.clear();
        BREECH_DISABLED_UNTIL.clear();
    }

    /** 判断该载具是否托管并已加载 3D 装甲/部件模型。 */
    public static boolean hasManagedArmorModel(@Nullable AbstractVehicle vehicle) {
        if (vehicle == null || !YwzjPhysicsRegistry.isManaged(vehicle)) return false;
        return VehicleArmorRegistry.getForVehicle(vehicle.getVehicleId()).isPresent();
    }

    /**
     * 对一次命中执行 3D 装甲与部件穿透解算，并将结果缓存在当前 {@link BFDamageContext} 扩展中，
     * 确保同一条 {@link BFDamageApi#hurt} 管线的 {@code getRHA / modifyPenetration / resolvePenetration /
     * calculateFinalDamage / afterHurt} 全程共享同一次严格确定性 3D 射线求解！
     */
    public static SolveReport solveOrGetCached(AbstractVehicle vehicle, BFDamageContext ctx) {
        SolveReport cached = ctx.extensions().get(EXT_SOLVE_REPORT);
        if (cached != null && cached.hitAnything()) {
            return cached;
        }
        Optional<VehicleArmorModel> optModel = VehicleArmorRegistry.getForVehicle(vehicle.getVehicleId());
        if (optModel.isEmpty()) {
            return SolveReport.miss();
        }
        VehicleArmorModel model = optModel.get();
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
        Vec3d originWorld;
        Quatd hullRot;
        double turretYawRad;
        double barrelPitchRad;
        if (ctrl != null) {
            originWorld = ctrl.getEntityOriginWorld();
            hullRot = ctrl.getHullRotationWorld();
            turretYawRad = ctrl.getTurretYawRad();
            barrelPitchRad = ctrl.getBarrelPitchRad();
        } else {
            originWorld = new Vec3d(vehicle.getX(), vehicle.getY(), vehicle.getZ());
            hullRot = VehicleArmorModel.fromAxisAngle(0.0, 1.0, 0.0, Math.toRadians(-vehicle.getYRot()));
            turretYawRad = 0.0;
            barrelPitchRad = 0.0;
        }

        // 解析弹药规格：优先来自扩展 -> 其次根据上下文口径/穿深动态合成通用规格（完美兼容其他 BallisticsFramework 武器模组！）
        BallisticShellSpec spec = ctx.extensions().get(EXT_SHELL_SPEC);
        Vec3 vel = ctx.hitVelocity();
        double speedMs = vel.length();
        if (spec == null) {
            float cal = ctx.extensions().get(BFDamageExtensions.CALIBER);
            float mass = ctx.extensions().get(BFDamageExtensions.MASS);
            float pen = Math.max(1.0f, ctx.penetration());
            spec = new BallisticShellSpec(
                    "external:bf_projectile",
                    cal >= 75.0f ? BallisticShellSpec.ShellType.APFSDS : BallisticShellSpec.ShellType.COAX_AP,
                    cal,
                    Math.max(0.01f, mass),
                    (float) (Math.PI * Math.pow(cal * 0.0005, 2)),
                    0.28f,
                    (float) Math.max(120.0, speedMs > 1.0 ? speedMs : 750.0),
                    (float) BallisticShellSpec.STANDARD_GRAVITY,
                    300.0f,
                    pen,
                    0.0f, // 外部已给出当前穿深，不再二次衰减
                    72.0f, 78.0f, 2.5f,
                    Math.max(1.0f, ctx.baseDamage()),
                    cal >= 75.0f ? 1.0f : 0.35f,
                    22.0f, 10.0f, 0.564f, 0.25f
            );
        }

        Vec3 hitPoint = ctx.hitPoint();
        Vec3d rayDir;
        if (speedMs > 1.0e-3) {
            rayDir = new Vec3d(vel.x / speedMs, vel.y / speedMs, vel.z / speedMs);
        } else {
            // 兜底：无速度矢量时按从命中点指向车体中心的方向发射射线
            Vec3d toCenter = originWorld.plus(new Vec3d(0.0, 1.3, 0.0)).minus(new Vec3d(hitPoint.x, hitPoint.y, hitPoint.z));
            rayDir = toCenter.length() > 1.0e-3 ? toCenter.normalized() : new Vec3d(0.0, -1.0, 0.0);
        }

        // 将射线起点向来袭反方向回退 2.0 m，确保外层 SLAT 格栅与 ERA 盒在进入主车体前全部被准确求交
        Vec3d rayOrigin = new Vec3d(hitPoint.x, hitPoint.y, hitPoint.z).minus(rayDir.times(2.0));
        double roll = deterministicRoll(vehicle.getId(), vehicle.level().getGameTime(), hitPoint);

        SolveReport report = ArmorPenetrationSolver.solve(
                model, originWorld, hullRot, turretYawRad, barrelPitchRad,
                getDestroyedEraMask(vehicle.getId()),
                rayOrigin, rayDir, speedMs > 1.0 ? speedMs : spec.muzzleVelocityMs(),
                spec, roll
        );
        ctx.extensions().set(EXT_SOLVE_REPORT, report);
        return report;
    }

    // ==================== BFHurtTarget 完整协议委托实现 ====================

    public static ArmorLevel getArmorLevel(AbstractVehicle vehicle, BFDamageContext ctx) {
        return ArmorLevel.fromRha(getRHA(vehicle, ctx));
    }

    public static float getRHA(AbstractVehicle vehicle, BFDamageContext ctx) {
        if (!hasManagedArmorModel(vehicle)) return 0.0f;
        SolveReport report = solveOrGetCached(vehicle, ctx);
        return report.hitAnything() ? report.effectiveRhaMm() : 0.0f;
    }

    public static float modifyPenetration(AbstractVehicle vehicle, BFDamageContext ctx) {
        if (!hasManagedArmorModel(vehicle)) return ctx.penetration();
        SolveReport report = solveOrGetCached(vehicle, ctx);
        return report.hitAnything() ? report.remainingPenMm() : ctx.penetration();
    }

    public static PenetrationResult resolvePenetration(AbstractVehicle vehicle, BFDamageContext ctx) {
        if (!hasManagedArmorModel(vehicle)) return PenetrationResult.PENETRATED;
        SolveReport report = solveOrGetCached(vehicle, ctx);
        if (!report.hitAnything()) {
            // 擦过载具外接 AABB 空气缝隙，未碰到任何实体装甲与部件！
            return PenetrationResult.BLOCKED;
        }
        return report.outcome();
    }

    public static float calculateFinalDamage(AbstractVehicle vehicle, BFDamageContext ctx, PenetrationResult result) {
        if (!hasManagedArmorModel(vehicle)) return ctx.baseDamage();
        SolveReport report = solveOrGetCached(vehicle, ctx);
        if (!report.hitAnything()) return 0.0f;
        if (result == PenetrationResult.RICOCHET) return 0.0f;
        return Math.max(0.0f, report.hullDamage());
    }

    public static void afterHurt(AbstractVehicle vehicle, BFDamageContext ctx, PenetrationResult result, float finalDamage) {
        if (vehicle.level().isClientSide() || !hasManagedArmorModel(vehicle)) return;
        SolveReport report = solveOrGetCached(vehicle, ctx);
        if (!report.hitAnything()) return;

        // 1. 独立 ERA 反应装甲消耗与定向爆轰特效广播
        if (report.eraDetonated() && report.detonatedEraBit() >= 0) {
            markEraDestroyed(vehicle.getId(), report.detonatedEraBit());
            Vec3d ep = report.eraDetonationPos() != null ? report.eraDetonationPos() : toVec3d(ctx.hitPoint());
            Vec3d en = report.eraDetonationNormal() != null ? report.eraDetonationNormal() : new Vec3d(0.0, 1.0, 0.0);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.ERA_DETONATION_BLAST,
                    ep.getX(), ep.getY(), ep.getZ(),
                    (float) en.getX(), (float) en.getY(), (float) en.getZ(),
                    1.25f, report.effectiveRhaMm(), 0
            ));
        }

        // 2. 精确广播 Squad 甲弹对抗特效与对应原声音效（跳弹 / 未击穿 / 击穿 / 背甲过穿崩落）
        BallisticShellSpec spec = ctx.extensions().get(EXT_SHELL_SPEC);
        float caliberMm = spec != null ? spec.caliberMm() : ctx.extensions().get(BFDamageExtensions.CALIBER);
        boolean isChemical = spec != null && spec.shellType().chemical;
        float vfxScale = Math.max(0.55f, Math.min(2.0f, caliberMm >= 75.0f ? 1.15f : (caliberMm >= 20.0f ? 0.85f : 0.60f)));
        Vec3d hitPos = report.primaryHitWorld() != null ? report.primaryHitWorld() : toVec3d(ctx.hitPoint());
        Vec3d hitNorm = report.primaryNormalWorld() != null ? report.primaryNormalWorld() : new Vec3d(0.0, 1.0, 0.0);

        if (result == PenetrationResult.RICOCHET) {
            Vec3d ricoDir = report.ricochetDirWorld() != null ? report.ricochetDirWorld() : hitNorm;
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.RICOCHET_SPARKS,
                    hitPos.getX(), hitPos.getY(), hitPos.getZ(),
                    (float) ricoDir.getX(), (float) ricoDir.getY(), (float) ricoDir.getZ(),
                    vfxScale, caliberMm, 0
            ));
        } else if (result == PenetrationResult.BLOCKED) {
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.NON_PENETRATION_SPARKS,
                    hitPos.getX(), hitPos.getY(), hitPos.getZ(),
                    (float) hitNorm.getX(), (float) hitNorm.getY(), (float) hitNorm.getZ(),
                    vfxScale, caliberMm, isChemical ? 1 : 0
            ));
        } else {
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.PENETRATION_SPARKS,
                    hitPos.getX(), hitPos.getY(), hitPos.getZ(),
                    (float) hitNorm.getX(), (float) hitNorm.getY(), (float) hitNorm.getZ(),
                    vfxScale, caliberMm, isChemical ? 1 : 0
            ));
            if (report.overPenetrated() && report.exitWorldPos() != null && report.exitDirWorld() != null) {
                Vec3d ex = report.exitWorldPos();
                Vec3d ed = report.exitDirWorld();
                YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                        vehicle.getId(),
                        ClientVehicleVfxEventPacket.EventType.EXIT_SPALL_BURST,
                        ex.getX(), ex.getY(), ex.getZ(),
                        (float) ed.getX(), (float) ed.getY(), (float) ed.getZ(),
                        vfxScale * 0.95f, caliberMm, 0
                ));
            }
        }

        // 3. 精准应用 3D 破片锥内部部件模块毁伤（弹药架/发动机/炮塔环/炮闩/左右履带）
        TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(vehicle);
        if (ctrl != null) {
            ctrl.applyArmorSolveModules(report, finalDamage);
        }
        // 炮闩重创触发短暂禁炮（4 秒内需复原/重新装填）
        for (ArmorPenetrationSolver.ModuleHitDamage mh : report.moduleHits()) {
            if ("BREECH".equals(mh.moduleName()) && mh.damage() >= 220.0f) {
                disableBreechForTicks(vehicle, 80);
            }
        }
    }

    /**
     * 将原版非协议伤害转换为 {@link BFDamageContext}（供 {@link BFHurtTarget#createContextFromVanilla} 使用）。
     * 对未托管的原版载具返回 {@code null} 零侵入放行。
     */
    @Nullable
    public static BFDamageContext createContextFromVanilla(AbstractVehicle vehicle, DamageSource source, float amount) {
        if (!hasManagedArmorModel(vehicle) || source == null || amount <= 0.05f) {
            return null;
        }
        // 避免拦截火焰/虚空/窒息/维修等无几何来源的环境伤害
        Vec3 hitPos = source.getSourcePosition();
        Entity direct = source.getDirectEntity();
        if (hitPos == null && direct != null) hitPos = direct.position();
        if (hitPos == null) return null;

        Vec3 vel = direct != null ? direct.getDeltaMovement().scale(1.0 / TICK_SECONDS) : Vec3.ZERO;
        float caliber = 12.7f;
        float pen = Math.max(10.0f, amount * 0.7f);
        if (direct instanceof AmmoEntity ammo) {
            caliber = Math.max(7.62f, ammo.getCaliber());
            BallisticShellSpec spec = BallisticShellRegistry.get(ammo.getWeaponId()).orElse(null);
            if (spec != null) {
                pen = spec.computePenetrationAtSpeed(Math.max(1.0, vel.length()));
                BFDamageExtensions ext = new BFDamageExtensions();
                ext.set(EXT_SHELL_SPEC, spec);
                ext.set(BFDamageExtensions.CALIBER, spec.caliberMm());
                ext.set(BFDamageExtensions.MASS, spec.massKg());
                return BFDamageContext.builder()
                        .source(source)
                        .baseDamage(spec.baseDamage())
                        .hitVelocity(vel)
                        .hitPoint(hitPos)
                        .hitNormal(Vec3.ZERO)
                        .penetration(pen)
                        .extensions(ext)
                        .build();
            }
        }
        BFDamageExtensions ext = new BFDamageExtensions();
        ext.set(BFDamageExtensions.CALIBER, caliber);
        return BFDamageContext.builder()
                .source(source)
                .baseDamage(amount)
                .hitVelocity(vel)
                .hitPoint(hitPos)
                .hitNormal(Vec3.ZERO)
                .penetration(pen)
                .extensions(ext)
                .build();
    }

    // ==================== 投射物协议主动发起 + 真实物理跳弹/过穿续飞 ====================

    public enum ImpactFlowAction {
        /** 未命中受管装甲载具，交回 YWZJ 原生伤害逻辑。 */
        PASS_THROUGH,
        /** 命中并已由 BallisticsFramework 协议完整结算，销毁投射物。 */
        CONSUMED_DISCARD,
        /** 发生真实物理跳弹或背甲过穿（或擦空 AABB 缝隙），投射物继续飞行不得销毁！ */
        CONSUMED_KEEP_FLYING
    }

    /**
     * 当 YWZJ {@link AmmoEntity} 命中受管装甲载具时，主动构造完整 {@link BFDamageContext} 与
     * {@link TankShellDamageHandler} 通过 {@link BFDamageApi#hurt} 执行 3D 甲弹对抗。
     */
    public static ImpactFlowAction handleAmmoEntityImpact(
            AmmoEntity ammo,
            AbstractVehicle targetVehicle,
            DamageSource damageSource,
            Vec3 hitPos
    ) {
        if (ammo == null || targetVehicle == null || targetVehicle.level().isClientSide()) {
            return ImpactFlowAction.PASS_THROUGH;
        }
        if (!hasManagedArmorModel(targetVehicle)) {
            return ImpactFlowAction.PASS_THROUGH;
        }

        // 防同一发炮弹在跳弹/过穿反弹后的同一 tick 重复命中同一辆车
        BallisticsTrajectoryBridge.ProjectileState pState = BallisticsTrajectoryBridge.getState(ammo);
        long nowTick = targetVehicle.level().getGameTime();
        if (pState != null && pState.lastHitEntityId == targetVehicle.getId()
                && (nowTick - pState.lastHitGameTime) <= 2L) {
            return ImpactFlowAction.CONSUMED_KEEP_FLYING;
        }

        BallisticShellSpec spec = pState != null ? pState.spec
                : BallisticShellRegistry.get(ammo.getWeaponId()).orElseGet(() ->
                BallisticShellSpec.fallbackFromCaliber(
                        ammo.getWeaponId() != null ? ammo.getWeaponId().toString() : "ywzj:unknown",
                        ammo.getCaliber(),
                        (float) ammo.getDeltaMovement().length(),
                        ammo.damage
                ));
        if (pState == null && ammo instanceof BulletEntity bullet) {
            pState = BallisticsTrajectoryBridge.getOrCreateState(bullet, spec);
        }

        Vec3 velMs = ammo.getDeltaMovement().scale(1.0 / TICK_SECONDS);
        double speedMs = Math.max(10.0, velMs.length());
        float currentPen = spec.computePenetrationAtSpeed(speedMs);

        BFDamageExtensions ext = new BFDamageExtensions();
        ext.set(EXT_SHELL_SPEC, spec);
        ext.set(BFDamageExtensions.CALIBER, spec.caliberMm());
        ext.set(BFDamageExtensions.MASS, spec.massKg());
        ext.set(BFDamageExtensions.IMPULSE, (float) (spec.massKg() * speedMs * 0.35));

        TankShellDamageHandler handler = new TankShellDamageHandler(ammo, targetVehicle, pState, hitPos, speedMs);
        BFDamageContext ctx = BFDamageContext.builder()
                .source(damageSource)
                .baseDamage(spec.baseDamage())
                .hitVelocity(velMs)
                .hitPoint(hitPos)
                .hitNormal(Vec3.ZERO)
                .penetration(currentPen)
                .extensions(ext)
                .handler(handler)
                .build();

        BFDamageApi.hurt(targetVehicle, ctx);

        // 若射线擦过 AABB 空气缝隙未命中任何 3D 装甲块或发生了跳弹/过穿续飞，保留炮弹继续飞行！
        if (handler.keepFlying) {
            if (pState != null) {
                pState.lastHitEntityId = targetVehicle.getId();
                pState.lastHitGameTime = nowTick;
            }
            return ImpactFlowAction.CONSUMED_KEEP_FLYING;
        }
        return ImpactFlowAction.CONSUMED_DISCARD;
    }

    /** 坦克炮弹专用 BallisticsFramework 协议回调处理器：承载物理跳弹反射飞行与背甲过穿续飞！ */
    private static final class TankShellDamageHandler implements BFDamageHandler {
        private final AmmoEntity ammo;
        private final AbstractVehicle target;
        private final @Nullable BallisticsTrajectoryBridge.ProjectileState pState;
        private final Vec3 hitPos;
        private final double impactSpeedMs;
        boolean keepFlying = false;

        TankShellDamageHandler(
                AmmoEntity ammo,
                AbstractVehicle target,
                @Nullable BallisticsTrajectoryBridge.ProjectileState pState,
                Vec3 hitPos,
                double impactSpeedMs
        ) {
            this.ammo = ammo;
            this.target = target;
            this.pState = pState;
            this.hitPos = hitPos;
            this.impactSpeedMs = impactSpeedMs;
        }

        @Override
        public boolean isOvermatch(BFHurtTarget t, BFDamageContext ctx, PenetrationResult result) {
            SolveReport r = ctx.extensions().get(EXT_SOLVE_REPORT);
            return r != null && r.overmatch();
        }

        @Override
        public boolean isSpall(BFHurtTarget t, BFDamageContext ctx, PenetrationResult result) {
            SolveReport r = ctx.extensions().get(EXT_SOLVE_REPORT);
            return r != null && result == PenetrationResult.PENETRATED && !r.moduleHits().isEmpty();
        }

        @Override
        public void onBlocked(BFHurtTarget t, BFDamageContext ctx) {
            SolveReport r = ctx.extensions().get(EXT_SOLVE_REPORT);
            if (r == null || !r.hitAnything()) {
                // 假阳性 AABB 空气缝隙：炮弹原地继续飞，绝不凭空消失！
                this.keepFlying = true;
            }
        }

        @Override
        public void onRicochet(BFHurtTarget t, BFDamageContext ctx) {
            SolveReport r = ctx.extensions().get(EXT_SOLVE_REPORT);
            if (r == null || r.ricochetDirWorld() == null) return;
            int count = pState != null ? pState.ricochetCount : 0;
            if (count >= 2) return; // 最多允许连续 2 次物理跳弹，防止无限弹射

            Vec3d refl = r.ricochetDirWorld();
            Vec3d norm = r.primaryNormalWorld() != null ? r.primaryNormalWorld() : refl;
            Vec3d hp = r.primaryHitWorld() != null ? r.primaryHitWorld() : toVec3d(hitPos);
            double newSpeedMs = Math.max(80.0, impactSpeedMs * 0.48);

            // 将炮弹外移 0.30 m 脱离装甲表层并赋予镜面反射速度，曳光弹将在半空中划出真实炫酷跳弹弧线！
            Vec3d bouncePos = hp.plus(norm.times(0.30));
            Vec3 bounceVelTick = new Vec3(refl.getX(), refl.getY(), refl.getZ()).scale(newSpeedMs * TICK_SECONDS);
            ammo.setPos(bouncePos.getX(), bouncePos.getY(), bouncePos.getZ());
            ammo.setDeltaMovement(bounceVelTick);
            ammo.hurtMarked = true;
            if (pState != null) {
                pState.ricochetCount++;
            }
            this.keepFlying = true;
        }

        @Override
        public void onPenetrated(BFHurtTarget t, BFDamageContext ctx) {
            SolveReport r = ctx.extensions().get(EXT_SOLVE_REPORT);
            if (r == null || !r.overPenetrated() || r.exitWorldPos() == null || r.exitDirWorld() == null) return;
            int overCount = pState != null ? pState.overpenCount : 0;
            if (overCount >= 1) return;

            // 过穿薄甲：从背甲出射点以残余穿深比例速度继续飞出（可二次命中后方掩体或邻车！）
            float ratio = Math.max(0.25f, Math.min(0.75f, r.remainingPenMm() / Math.max(1.0f, r.initialPenMm())));
            double outSpeedMs = Math.max(100.0, impactSpeedMs * ratio);
            Vec3d ex = r.exitWorldPos().plus(r.exitDirWorld().times(0.35));
            Vec3 outVelTick = new Vec3(r.exitDirWorld().getX(), r.exitDirWorld().getY(), r.exitDirWorld().getZ())
                    .scale(outSpeedMs * TICK_SECONDS);
            ammo.setPos(ex.getX(), ex.getY(), ex.getZ());
            ammo.setDeltaMovement(outVelTick);
            ammo.hurtMarked = true;
            if (pState != null) {
                pState.overpenCount++;
            }
            this.keepFlying = true;
        }
    }

    private static double deterministicRoll(int entityId, long gameTime, Vec3 hitPos) {
        long h = entityId * 0x9E3779B97F4A7C15L ^ gameTime * 0xBF58476D1CE4E5B9L
                ^ Double.doubleToLongBits(Math.round(hitPos.x * 10.0) * 0.1)
                ^ (Double.doubleToLongBits(Math.round(hitPos.y * 10.0) * 0.1) << 7);
        h ^= (h >>> 30);
        h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27);
        return ((h >>> 11) & ((1L << 53) - 1)) / (double) (1L << 53);
    }

    private static Vec3d toVec3d(Vec3 v) {
        return new Vec3d(v.x, v.y, v.z);
    }
}
