package io.kaguya.ywzjphys.client.vfx;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.api.VehicleHudConfig;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import io.kaguya.ywzjphys.runtime.VehicleEngineState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GHPC 风格全地形行驶扬尘、抛泥/雪块、原地中心转向切土、涉水压浪与柴油/燃机排气管尾气中央控制器（零车型硬编码）。
 *
 * <p>性能与视觉架构：
 * <ul>
 *   <li>严守 {@link VehicleVfxBudgetManager} 百车百帧三档距离分档与全局单 tick 配额（{@code <= 18 spawns/tick}），
 *       远距 {@code > 80 m} 零粒子、零车辙印、零地形查询；</li>
 *   <li>全部履带左右后缘、前导轮涉水点与动力舱排气管口坐标均由 {@link TrackedPhysicsConfig} 自动派生；</li>
 *   <li>联动 {@link TrackMarkGroundRenderer} 输出单 DrawCall 动态贴地像素履带车辙印（自动适配 MC 原版方块与 Esterrin 微地形）。</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class VehicleDriveVfxController {
    /** 缓存每款载具配置的纯几何派生锚点（以实体脚底局部坐标系为基准，每车型仅算 1 次）。 */
    public record DerivedAnchors(
            double trackHalfX,
            double trackWidthM,
            double rearWheelZ,
            double frontWheelZ,
            double midRearZ,
            double trackBottomY,
            double exhaustX,
            double exhaustY,
            double exhaustZ,
            boolean turbineStyle,
            byte trackPatternStyle
    ) {}

    /** 单辆车零 GC 客户端行驶特效状态。 */
    private static final class PerVehicleDriveState {
        final VehicleVfxBudgetManager.SurfaceSample leftSurface = new VehicleVfxBudgetManager.SurfaceSample();
        final VehicleVfxBudgetManager.SurfaceSample rightSurface = new VehicleVfxBudgetManager.SurfaceSample();
        long nextDustTick = 0L;
        long nextClodTick = 0L;
        long nextPivotTick = 0L;
        long nextWaterTick = 0L;
        long nextExhaustTick = 0L;
        boolean sideToggle = false;

        byte lastEngineState = VehicleEngineState.STATE_OFF;
        double prevSpeedMps = 0.0;
        double prevYawRad = 0.0;
        boolean hasPrevKinematics = false;

        // YWZJ 原生 TrackParticle 双轨落印里程追踪（替代自研履带印，支持前进、倒车与原地转向）
        boolean hasLeftNativeStamp = false;
        double lastLeftNativeX, lastLeftNativeY, lastLeftNativeZ, lastLeftNativeYaw;
        boolean hasRightNativeStamp = false;
        double lastRightNativeX, lastRightNativeY, lastRightNativeZ, lastRightNativeYaw;
    }

    private static volatile boolean ywzjSpawnTracksResolved = false;
    private static volatile @Nullable Method ywzjSpawnTracksMethod = null;
    private static final double NATIVE_TRACK_STEP_DIST_SQ = 0.85 * 0.85;
    private static final double NATIVE_TRACK_YAW_STEP_RAD = Math.toRadians(12.0);

    private static final Map<ResourceLocation, DerivedAnchors> ANCHOR_CACHE = new ConcurrentHashMap<>();
    private static final Map<Integer, PerVehicleDriveState> DRIVE_STATES = new ConcurrentHashMap<>();

    // 预分配每 tick 扫描临时数组（稳态 0 GC）
    private static int[] scanIds = new int[128];
    private static double[] scanDistSq = new double[128];
    private static boolean[] scanEligible = new boolean[128];
    private static VehicleVfxBudgetManager.LodTier[] scanTiers = new VehicleVfxBudgetManager.LodTier[128];
    private static TrackedVehicle[] scanVehicles = new TrackedVehicle[128];
    private static ClientTrackedStateStore.ClientTrackEntry[] scanEntries = new ClientTrackedStateStore.ClientTrackEntry[128];
    private static TrackedPhysicsConfig[] scanConfigs = new TrackedPhysicsConfig[128];
    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private static long clientTickCounter = 0L;
    private static ClientLevel lastLevel = null;

    private VehicleDriveVfxController() {}

    /** 从通用物理配置推导履带前后接地端、宽度与排气管口（零车型硬编码）。 */
    public static DerivedAnchors getOrDeriveAnchors(TrackedPhysicsConfig cfg) {
        return ANCHOR_CACHE.computeIfAbsent(cfg.vehicleId(), id -> deriveAnchors(cfg));
    }

    public static DerivedAnchors deriveAnchors(TrackedPhysicsConfig cfg) {
        Vec3d halfExt = cfg.chassis().halfExtents();
        double halfX = Math.max(1.1, halfExt.getX());
        double halfY = Math.max(0.5, halfExt.getY());
        double halfZ = Math.max(2.0, halfExt.getZ());

        double sumAbsX = 0.0;
        int xCount = 0;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        double minBottomY = Double.POSITIVE_INFINITY;

        List<TrackedPhysicsConfig.WheelConfig> wheels = cfg.wheels();
        if (wheels != null && !wheels.isEmpty()) {
            for (TrackedPhysicsConfig.WheelConfig w : wheels) {
                Vec3d mcPos = TrackedVehicleController.toMcLocal(w.center());
                double r = w.suspensionParams() != null ? w.suspensionParams().getWheelRadiusM() : 0.35;
                sumAbsX += Math.abs(mcPos.getX());
                xCount++;
                if (mcPos.getZ() < minZ) minZ = mcPos.getZ();
                if (mcPos.getZ() > maxZ) maxZ = mcPos.getZ();
                double bot = mcPos.getY() - r;
                if (bot < minBottomY) minBottomY = bot;
            }
        }

        double trackHalfX = xCount > 0 ? (sumAbsX / xCount) : (halfX * 0.84);
        double trackWidthM = Math.max(0.48, Math.min(0.82, cfg.trackBelt().trackHalfWidthM() * 2.0));
        double rearZ = Double.isFinite(minZ) ? minZ : -halfZ * 0.78;
        double frontZ = Double.isFinite(maxZ) ? maxZ : halfZ * 0.78;
        double midRearZ = rearZ * 0.42;
        double bottomY = Double.isFinite(minBottomY) ? Math.max(-0.1, minBottomY) : 0.02;

        boolean turbine = isTurbinePowerpack(cfg);
        byte patternStyle = resolveTrackPatternStyle(cfg);
        double deckY = cfg.chassis().comOffset().getY() + halfY * 0.55;
        double engineRearZ = Math.min(-halfZ * 0.82, cfg.modules().engineMaxZ() - 0.55);
        // 燃气轮机位于车尾正中格栅，柴油机位于车尾外侧排气管
        double exhaustX = turbine ? 0.0 : (trackHalfX * 0.86);
        double exhaustY = turbine ? (deckY - 0.18) : (deckY - 0.10);
        double exhaustZ = turbine ? (-halfZ - 0.12) : engineRearZ;

        return new DerivedAnchors(
                trackHalfX, trackWidthM, rearZ, frontZ, midRearZ, bottomY,
                exhaustX, exhaustY, exhaustZ, turbine, patternStyle
        );
    }

    /**
     * 零车型硬编码履带板花纹样式自动推导：
     * 西式火控/双胶块宽履带使用双排挂胶块压暗遮罩（STYLE_WESTERN_DUAL_PAD），
     * 苏系/中系单销多齿履带使用通长横向齿筋压暗遮罩（STYLE_EASTERN_GROUSER）。
     */
    public static byte resolveTrackPatternStyle(TrackedPhysicsConfig cfg) {
        if (cfg == null) return TrackMarkGroundRenderer.STYLE_WESTERN_DUAL_PAD;
        VehicleHudConfig hud = cfg.hud();
        if (hud != null && hud.optics() != null) {
            VehicleHudConfig.GunnerStyle gs = hud.optics().gunnerStyle();
            if (gs == VehicleHudConfig.GunnerStyle.RUSSIAN_SOSNA || gs == VehicleHudConfig.GunnerStyle.ZTZ99_PLA) {
                return TrackMarkGroundRenderer.STYLE_EASTERN_GROUSER;
            }
            if (gs == VehicleHudConfig.GunnerStyle.ABRAMS_GPS
                    || gs == VehicleHudConfig.GunnerStyle.LEOPARD2_EMES15
                    || gs == VehicleHudConfig.GunnerStyle.FV4034_TOGS) {
                return TrackMarkGroundRenderer.STYLE_WESTERN_DUAL_PAD;
            }
        }
        // 通用兜底：依据真实履带板宽度区分（宽橡胶双块 >= 0.60m vs 窄金属单销 < 0.60m）
        return (cfg.trackBelt().trackHalfWidthM() * 2.0 >= 0.60)
                ? TrackMarkGroundRenderer.STYLE_WESTERN_DUAL_PAD
                : TrackMarkGroundRenderer.STYLE_EASTERN_GROUSER;
    }

    /** 根据真实地表材质计算原方块纹理的纯压暗深度（0 色彩覆盖，仅控制变暗程度）。 */
    public static float computeSurfaceDarkenAlpha(VehicleVfxBudgetManager.SurfaceSample surf) {
        if (surf == null) return 0.34f;
        float base = switch (surf.kind) {
            case SOIL_GRASS -> surf.rainingWet ? 0.46f : 0.36f;
            case SNOW_ICE -> 0.42f;
            case SAND -> surf.rainingWet ? 0.40f : 0.33f;
            case GRAVEL -> 0.28f;
            case HARD_ROAD -> 0.26f;
            case WATER -> 0.0f;
        };
        return base;
    }

    /** 零车型硬编码燃气轮机动力包识别（基于火控/动力包特征及资源标签）。 */
    public static boolean isTurbinePowerpack(TrackedPhysicsConfig cfg) {
        if (cfg == null) return false;
        ResourceLocation vid = cfg.vehicleId();
        if (vid != null) {
            String p = vid.getPath().toLowerCase(Locale.ROOT);
            if (p.contains("turbine") || p.contains("agt1500") || p.contains("gtd")) {
                return true;
            }
        }
        VehicleHudConfig hud = cfg.hud();
        if (hud != null && hud.optics() != null
                && hud.optics().gunnerStyle() == VehicleHudConfig.GunnerStyle.ABRAMS_GPS) {
            return true;
        }
        return false;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.isPaused()) return;
        if (level != lastLevel) {
            clearAll();
            lastLevel = level;
        }

        clientTickCounter++;
        long nowTick = clientTickCounter;
        long nowMs = System.currentTimeMillis();
        VehicleVfxBudgetManager budget = VehicleVfxBudgetManager.INSTANCE;
        budget.beginTick(nowTick);

        Map<Integer, ClientTrackedStateStore.ClientTrackEntry> activeEntries =
                ClientTrackedStateStore.INSTANCE.getActiveEntries();
        if (activeEntries.isEmpty()) return;

        Vec3 camPos = mc.gameRenderer != null && mc.gameRenderer.getMainCamera() != null
                ? mc.gameRenderer.getMainCamera().getPosition()
                : (mc.player != null ? mc.player.position() : Vec3.ZERO);

        int count = 0;
        for (Map.Entry<Integer, ClientTrackedStateStore.ClientTrackEntry> kv : activeEntries.entrySet()) {
            int entityId = kv.getKey();
            ClientTrackedStateStore.ClientTrackEntry entry = kv.getValue();
            Entity e = level.getEntity(entityId);
            if (!(e instanceof TrackedVehicle tv) || tv.isRemoved() || tv.isDestroyed() || entry.hullHp <= 0.0f) {
                continue;
            }
            if (!YwzjPhysicsRegistry.isManaged(tv)) continue;
            TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(tv.getVehicleId()).orElse(null);
            if (cfg == null || !cfg.isEnabled()) continue;

            ensureScanCapacity(count + 1);
            double dx = tv.getX() - camPos.x;
            double dy = tv.getY() - camPos.y;
            double dz = tv.getZ() - camPos.z;
            double d2 = dx * dx + dy * dy + dz * dz;

            boolean engineActive = entry.engineState == VehicleEngineState.STATE_RUNNING
                    || entry.engineState == VehicleEngineState.STATE_STARTING;
            double approxSpeed = Math.max(Math.abs(entry.leftTrackSpeedMps), Math.abs(entry.rightTrackSpeedMps));
            boolean eligible = (approxSpeed >= 0.45 || engineActive) && d2 <= VehicleVfxBudgetManager.MID_DIST_SQ;

            scanIds[count] = entityId;
            scanDistSq[count] = d2;
            scanEligible[count] = eligible;
            scanVehicles[count] = tv;
            scanEntries[count] = entry;
            scanConfigs[count] = cfg;
            count++;
        }

        if (count > 0) {
            budget.assignLodTiers(scanDistSq, scanEligible, count, scanTiers);
            VehicleVfxBackend backend = VehicleVfxBackend.Holder.get();

            for (int i = 0; i < count; i++) {
                VehicleVfxBudgetManager.LodTier tier = scanTiers[i];
                if (tier == VehicleVfxBudgetManager.LodTier.TIER_C_CULLED) continue;
                tickVehicleDriveVfx(
                        level, backend, budget,
                        scanIds[i], scanVehicles[i], scanEntries[i], scanConfigs[i],
                        tier, scanDistSq[i], nowTick, nowMs
                );
            }
            // 清空引用避免持留实体
            for (int i = 0; i < count; i++) {
                scanVehicles[i] = null;
                scanEntries[i] = null;
                scanConfigs[i] = null;
            }
        }

        // 定期清理已卸载实体状态（每 40 ticks 1 次）
        if ((nowTick & 31L) == 0L && !DRIVE_STATES.isEmpty()) {
            Iterator<Integer> it = DRIVE_STATES.keySet().iterator();
            while (it.hasNext()) {
                int id = it.next();
                Entity e = level.getEntity(id);
                if (e == null || e.isRemoved()) {
                    it.remove();
                    TrackMarkGroundRenderer.removeVehicle(id);
                }
            }
        }
    }

    private static void tickVehicleDriveVfx(
            ClientLevel level,
            VehicleVfxBackend backend,
            VehicleVfxBudgetManager budget,
            int entityId,
            TrackedVehicle vehicle,
            ClientTrackedStateStore.ClientTrackEntry entry,
            TrackedPhysicsConfig cfg,
            VehicleVfxBudgetManager.LodTier tier,
            double distSq,
            long nowTick,
            long nowMs
    ) {
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(entityId);
        Vec3d origin = snap != null ? snap.getPosition() : new Vec3d(vehicle.getX(), vehicle.getY(), vehicle.getZ());
        Quatd rot = snap != null ? snap.getRotation() : Quatd.Companion.getIDENTITY();
        Vec3d linVel = snap != null ? snap.getLinearVelocity()
                : new Vec3d(vehicle.getDeltaMovement().x * 20.0, vehicle.getDeltaMovement().y * 20.0, vehicle.getDeltaMovement().z * 20.0);

        double horizSpeed = Math.hypot(linVel.getX(), linVel.getZ());
        double vL = entry.leftTrackSpeedMps;
        double vR = entry.rightTrackSpeedMps;
        double trackDiff = Math.abs(vL - vR);
        double trackSpeedMax = Math.max(Math.abs(vL), Math.abs(vR));
        double effectiveSpeed = Math.max(horizSpeed, trackSpeedMax * 0.85);

        Vec3d fwd = rot.rotate(Vec3d.Companion.getUNIT_Z());
        Vec3d right = rot.rotate(Vec3d.Companion.getUNIT_X());
        Vec3d up = rot.rotate(Vec3d.Companion.getUNIT_Y());
        double yawRad = Math.atan2(-fwd.getX(), fwd.getZ());

        PerVehicleDriveState st = DRIVE_STATES.computeIfAbsent(entityId, id -> new PerVehicleDriveState());
        double accelMps2 = 0.0;
        double decelMps2 = 0.0;
        double yawRateRadPerSec = 0.0;
        if (st.hasPrevKinematics) {
            double dv = horizSpeed - st.prevSpeedMps;
            accelMps2 = Math.max(0.0, dv * 20.0);
            decelMps2 = Math.max(0.0, -dv * 20.0);
            yawRateRadPerSec = Math.abs(wrapRad(yawRad - st.prevYawRad)) * 20.0;
        }
        st.prevSpeedMps = horizSpeed;
        st.prevYawRad = yawRad;
        st.hasPrevKinematics = true;

        DerivedAnchors anc = getOrDeriveAnchors(cfg);

        // 左右履带中后接地采样点（MC 局部系：+X 左侧，-X 右侧）
        Vec3d leftStampWorld = toWorld(origin, rot, anc.trackHalfX(), anc.trackBottomY(), anc.midRearZ());
        Vec3d rightStampWorld = toWorld(origin, rot, -anc.trackHalfX(), anc.trackBottomY(), anc.midRearZ());

        VehicleVfxBudgetManager.sampleSurfaceCached(
                level, leftStampWorld.getX(), leftStampWorld.getY(), leftStampWorld.getZ(),
                nowTick, SCRATCH_POS, st.leftSurface
        );
        VehicleVfxBudgetManager.sampleSurfaceCached(
                level, rightStampWorld.getX(), rightStampWorld.getY(), rightStampWorld.getZ(),
                nowTick, SCRATCH_POS, st.rightSurface
        );

        boolean grounded = entry.wheelGroundedMask != 0
                || (st.leftSurface.hasValidGround && Math.abs(leftStampWorld.getY() - st.leftSurface.surfaceY) < 1.1)
                || (st.rightSurface.hasValidGround && Math.abs(rightStampWorld.getY() - st.rightSurface.surfaceY) < 1.1);
        boolean nearTier = (tier == VehicleVfxBudgetManager.LodTier.TIER_A_NEAR);

        // 1) 直接调用 YWZJ 原生自带履带印（ParticleUtil.spawnTracks -> AllParticleTypes.TRACK）
        if (nearTier && grounded && (effectiveSpeed >= 0.30 || trackDiff >= 0.65)) {
            float ywzjTrackScalar = (float) Math.max(0.28, Math.min(0.60, anc.trackWidthM() * 0.62));
            float yawDeg = (float) Math.toDegrees(yawRad);
            if (!entry.isLeftTrackDisabled() && st.leftSurface.hasValidGround
                    && st.leftSurface.kind != VehicleVfxBudgetManager.SurfaceKind.WATER) {
                trySpawnYwzjNativeTrack(level, st, true,
                        leftStampWorld.getX(), st.leftSurface.surfaceY + 0.05, leftStampWorld.getZ(),
                        yawRad, yawDeg, ywzjTrackScalar);
            }
            if (!entry.isRightTrackDisabled() && st.rightSurface.hasValidGround
                    && st.rightSurface.kind != VehicleVfxBudgetManager.SurfaceKind.WATER) {
                trySpawnYwzjNativeTrack(level, st, false,
                        rightStampWorld.getX(), st.rightSurface.surfaceY + 0.05, rightStampWorld.getZ(),
                        yawRad, yawDeg, ywzjTrackScalar);
            }
        }

        // 2) 涉水压浪水花（优先判定：任一侧触水即彻底抑制干尘！）
        boolean inWater = st.leftSurface.kind == VehicleVfxBudgetManager.SurfaceKind.WATER
                || st.rightSurface.kind == VehicleVfxBudgetManager.SurfaceKind.WATER;
        if (inWater && (effectiveSpeed >= 0.8 || trackDiff >= 1.2)) {
            if (nearTier && nowTick >= st.nextWaterTick) {
                int interval = Math.max(2, (int) Math.round(7.0 - Math.min(5.0, effectiveSpeed * 0.55)));
                st.nextWaterTick = nowTick + interval;
                double waterY = st.leftSurface.kind == VehicleVfxBudgetManager.SurfaceKind.WATER
                        ? st.leftSurface.waterSurfaceY : st.rightSurface.waterSurfaceY;
                float scale = (float) Math.max(0.65, Math.min(1.65, 0.65 + effectiveSpeed * 0.10));

                // 左右前导轮外侧斜喷像素水花（借鉴 Q.M.P leopard2a6 [08-09]）
                if (budget.tryConsumeDriveBudget()) {
                    Vec3d bowL = toWorld(origin, rot, anc.trackHalfX() + 0.24, anc.trackBottomY() + 0.15, anc.frontWheelZ() * 0.88);
                    Vec3 posL = new Vec3(bowL.getX(), waterY + 0.08, bowL.getZ());
                    Quaternionf qL = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) (right.getX() * 0.65 - fwd.getX() * 0.22),
                            0.72f,
                            (float) (right.getZ() * 0.65 - fwd.getZ() * 0.22));
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_WATER_SPLASH,
                            posL, qL, scale, 0.94f, 0.98f, 1.0f, 1.0f, false);
                }
                if (budget.tryConsumeDriveBudget()) {
                    Vec3d bowR = toWorld(origin, rot, -(anc.trackHalfX() + 0.24), anc.trackBottomY() + 0.15, anc.frontWheelZ() * 0.88);
                    Vec3 posR = new Vec3(bowR.getX(), waterY + 0.08, bowR.getZ());
                    Quaternionf qR = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) (-right.getX() * 0.65 - fwd.getX() * 0.22),
                            0.72f,
                            (float) (-right.getZ() * 0.65 - fwd.getZ() * 0.22));
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_WATER_SPLASH,
                            posR, qR, scale, 0.94f, 0.98f, 1.0f, 1.0f, false);
                }
            }
        } else if (grounded) {
            // 3) 旱地全地形行驶双股卷尘 + 抛泥/雪块 + 原地中心转向切土浓尘
            boolean leftActive = !entry.isLeftTrackDisabled();
            boolean rightActive = !entry.isRightTrackDisabled();
            VehicleVfxBudgetManager.SurfaceSample primarySurf = st.leftSurface.hasValidGround ? st.leftSurface : st.rightSurface;
            boolean pivotTurn = trackDiff >= 2.0 || yawRateRadPerSec >= 0.38;

            // 3A) 双股履带后缘贴地卷尘（Tier A 正常频，Tier B 1/3 降频仅主体尘）
            if (effectiveSpeed >= primarySurf.kind.dustMinSpeedMps && nowTick >= st.nextDustTick) {
                float rainFactor = primarySurf.rainingWet ? 1.85f : 1.0f;
                int baseInterval = Math.max(2, (int) Math.round((7.2 - Math.min(5.0, effectiveSpeed * 0.34)) * rainFactor));
                st.nextDustTick = nowTick + (nearTier ? baseInterval : baseInterval * 3L);

                float dustScale = (float) Math.max(0.60, Math.min(1.85, 0.55 + effectiveSpeed * 0.085));
                if (primarySurf.kind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD) {
                    dustScale *= 0.72f;
                }
                double rearAnchorZ = (vL + vR) >= -0.3 ? (anc.rearWheelZ() - 0.18) : (anc.frontWheelZ() + 0.18);
                double dirSign = (vL + vR) >= -0.3 ? -1.0 : 1.0;

                // 方向斜向后上方低矮压平（GHPC 招牌贴地低尘带）
                Quaternionf dustRot = VehicleVfxClientDispatcher.rotationFromUpDir(
                        (float) (fwd.getX() * dirSign * 0.72),
                        0.48f,
                        (float) (fwd.getZ() * dirSign * 0.72)
                );

                // 低速或 Tier B 交替发射左右股，高速 Tier A 双股同发
                boolean emitBoth = nearTier && effectiveSpeed >= 5.0;
                st.sideToggle = !st.sideToggle;
                if ((emitBoth || st.sideToggle) && leftActive && budget.tryConsumeDriveBudget()) {
                    Vec3d pL = toWorld(origin, rot, anc.trackHalfX(), anc.trackBottomY() + 0.18, rearAnchorZ);
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_TRACK_DUST,
                            new Vec3(pL.getX(), Math.max(pL.getY(), st.leftSurface.surfaceY + 0.14), pL.getZ()),
                            dustRot, dustScale,
                            st.leftSurface.dustR, st.leftSurface.dustG, st.leftSurface.dustB,
                            st.leftSurface.dustAlphaScale, false);
                }
                if ((emitBoth || !st.sideToggle) && rightActive && budget.tryConsumeDriveBudget()) {
                    Vec3d pR = toWorld(origin, rot, -anc.trackHalfX(), anc.trackBottomY() + 0.18, rearAnchorZ);
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_TRACK_DUST,
                            new Vec3(pR.getX(), Math.max(pR.getY(), st.rightSurface.surfaceY + 0.14), pR.getZ()),
                            dustRot, dustScale,
                            st.rightSurface.dustR, st.rightSurface.dustG, st.rightSurface.dustB,
                            st.rightSurface.dustAlphaScale, false);
                }
            }

            // 3B) 履带抛泥块 / 碎雪块 / 碎砾石（仅 Tier A，且非硬质公路）
            if (nearTier && primarySurf.kind != VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD
                    && (effectiveSpeed >= primarySurf.kind.clodMinSpeedMps || accelMps2 >= 2.2)
                    && nowTick >= st.nextClodTick) {
                st.nextClodTick = nowTick + Math.max(3, 8 - (int) Math.min(5, effectiveSpeed * 0.4));
                boolean useLeft = st.sideToggle ? leftActive : !rightActive;
                double sideX = useLeft ? anc.trackHalfX() : -anc.trackHalfX();
                VehicleVfxBudgetManager.SurfaceSample s = useLeft ? st.leftSurface : st.rightSurface;
                if (budget.tryConsumeDriveBudget()) {
                    Vec3d p = toWorld(origin, rot, sideX, anc.trackBottomY() + 0.24, anc.rearWheelZ() - 0.12);
                    Quaternionf qClod = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) (-fwd.getX() * 0.78), 0.62f, (float) (-fwd.getZ() * 0.78));
                    float clodScale = (float) Math.max(0.75, Math.min(1.45, 0.7 + effectiveSpeed * 0.06));
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_TRACK_CLODS,
                            new Vec3(p.getX(), Math.max(p.getY(), s.surfaceY + 0.20), p.getZ()),
                            qClod, clodScale, s.rutR, s.rutG, s.rutB, 1.0f, false);
                }
            }

            // 3C) 原地中心转向 / 甩尾切土浓尘（仅 Tier A，含低矮侧向滚尘 + 碎土块）
            if (nearTier && pivotTurn && nowTick >= st.nextPivotTick) {
                st.nextPivotTick = nowTick + 4L;
                float pivotScale = (float) Math.max(0.75, Math.min(1.55, 0.65 + trackDiff * 0.16));
                if (primarySurf.kind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD) {
                    pivotScale *= 0.65f;
                }
                if (leftActive && budget.tryConsumeDriveBudget()) {
                    Vec3d pL = toWorld(origin, rot, anc.trackHalfX() + 0.16, anc.trackBottomY() + 0.16, anc.midRearZ());
                    Quaternionf qOutL = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) (right.getX() * 0.85), 0.35f, (float) (right.getZ() * 0.85));
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_PIVOT_DUST,
                            new Vec3(pL.getX(), Math.max(pL.getY(), st.leftSurface.surfaceY + 0.14), pL.getZ()),
                            qOutL, pivotScale,
                            st.leftSurface.dustR, st.leftSurface.dustG, st.leftSurface.dustB,
                            st.leftSurface.dustAlphaScale, false);
                }
                if (rightActive && budget.tryConsumeDriveBudget()) {
                    Vec3d pR = toWorld(origin, rot, -(anc.trackHalfX() + 0.16), anc.trackBottomY() + 0.16, anc.midRearZ());
                    Quaternionf qOutR = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) (-right.getX() * 0.85), 0.35f, (float) (-right.getZ() * 0.85));
                    backend.spawn(level, VehicleVfxClientDispatcher.VFX_DRIVE_PIVOT_DUST,
                            new Vec3(pR.getX(), Math.max(pR.getY(), st.rightSurface.surfaceY + 0.14), pR.getZ()),
                            qOutR, pivotScale,
                            st.rightSurface.dustR, st.rightSurface.dustG, st.rightSurface.dustB,
                            st.rightSurface.dustAlphaScale, false);
                }
            }
        }

        // 4) 排气管尾气：柴油机冷启/重载加速深炭蓝黑烟 vs 燃气轮机透明热雾（仅 Tier A，且引擎完好未走重损黑烟）
        byte engState = entry.engineState;
        boolean justStarted = (engState == VehicleEngineState.STATE_STARTING)
                && (st.lastEngineState != VehicleEngineState.STATE_STARTING);
        st.lastEngineState = engState;

        if (nearTier && entry.enginePct >= 65 && !entry.isEngineDisabled()) {
            boolean starting = (engState == VehicleEngineState.STATE_STARTING);
            boolean running = (engState == VehicleEngineState.STATE_RUNNING);
            boolean heavyLoad = running && (entry.rpmNormalized >= 0.62f || accelMps2 >= 1.8 || trackDiff >= 2.2);
            boolean closeIdle = running && distSq <= (26.0 * 26.0);

            if ((justStarted || starting || heavyLoad || closeIdle) && (justStarted || nowTick >= st.nextExhaustTick)) {
                int interval;
                float exScale;
                float exAlpha;
                if (justStarted || starting) {
                    interval = 5;
                    exScale = anc.turbineStyle() ? 0.85f : 1.35f;
                    exAlpha = anc.turbineStyle() ? 0.65f : 1.0f;
                } else if (heavyLoad) {
                    interval = anc.turbineStyle() ? 8 : 5;
                    exScale = anc.turbineStyle() ? 0.90f : 1.08f;
                    exAlpha = anc.turbineStyle() ? 0.55f : 0.90f;
                } else {
                    interval = anc.turbineStyle() ? 18 : 14;
                    exScale = 0.68f;
                    exAlpha = anc.turbineStyle() ? 0.35f : 0.48f;
                }
                st.nextExhaustTick = nowTick + interval;

                if (budget.tryConsumeDriveBudget()) {
                    Vec3d exWorld = toWorld(origin, rot, anc.exhaustX(), anc.exhaustY(), anc.exhaustZ());
                    Vec3d dirVec = anc.turbineStyle()
                            ? new Vec3d(-fwd.getX() * 0.90, 0.25, -fwd.getZ() * 0.90)
                            : new Vec3d(-fwd.getX() * 0.55 + right.getX() * 0.55, 0.52, -fwd.getZ() * 0.55 + right.getZ() * 0.55);
                    Quaternionf exRot = VehicleVfxClientDispatcher.rotationFromUpDir(
                            (float) dirVec.getX(), (float) dirVec.getY(), (float) dirVec.getZ());
                    ResourceLocation fx = anc.turbineStyle()
                            ? VehicleVfxClientDispatcher.VFX_EXHAUST_TURBINE
                            : VehicleVfxClientDispatcher.VFX_EXHAUST_DIESEL;
                    backend.spawn(level, fx, new Vec3(exWorld.getX(), exWorld.getY(), exWorld.getZ()),
                            exRot, exScale, 1.0f, 1.0f, 1.0f, exAlpha, false);
                }
            }
        }
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        clearAll();
    }

    public static void removeEntity(int entityId) {
        DRIVE_STATES.remove(entityId);
    }

    public static void clearAll() {
        DRIVE_STATES.clear();
        lastLevel = null;
    }

    private static void ensureScanCapacity(int needed) {
        if (scanIds.length >= needed) return;
        int cap = scanIds.length;
        while (cap < needed) cap <<= 1;
        scanIds = new int[cap];
        scanDistSq = new double[cap];
        scanEligible = new boolean[cap];
        scanTiers = new VehicleVfxBudgetManager.LodTier[cap];
        scanVehicles = new TrackedVehicle[cap];
        scanEntries = new ClientTrackedStateStore.ClientTrackEntry[cap];
        scanConfigs = new TrackedPhysicsConfig[cap];
    }

    private static void trySpawnYwzjNativeTrack(
            ClientLevel level,
            PerVehicleDriveState st,
            boolean leftSide,
            double x, double y, double z,
            double yawRad,
            float yawDeg,
            float trackScalar
    ) {
        boolean hasLast = leftSide ? st.hasLeftNativeStamp : st.hasRightNativeStamp;
        double px = leftSide ? st.lastLeftNativeX : st.lastRightNativeX;
        double py = leftSide ? st.lastLeftNativeY : st.lastRightNativeY;
        double pz = leftSide ? st.lastLeftNativeZ : st.lastRightNativeZ;
        double pYaw = leftSide ? st.lastLeftNativeYaw : st.lastRightNativeYaw;
        double dx = x - px;
        double dy = y - py;
        double dz = z - pz;
        double distSq = dx * dx + dy * dy + dz * dz;
        double dYaw = Math.abs(wrapRad(yawRad - pYaw));

        if (!hasLast || distSq > 16.0) {
            recordNativeStamp(st, leftSide, x, y, z, yawRad);
            return;
        }
        if (distSq < NATIVE_TRACK_STEP_DIST_SQ && dYaw < NATIVE_TRACK_YAW_STEP_RAD) {
            return;
        }
        recordNativeStamp(st, leftSide, x, y, z, yawRad);
        invokeYwzjSpawnTracks(level, trackScalar, yawDeg, new Vec3(x, y, z));
    }

    private static void recordNativeStamp(PerVehicleDriveState st, boolean leftSide, double x, double y, double z, double yawRad) {
        if (leftSide) {
            st.hasLeftNativeStamp = true;
            st.lastLeftNativeX = x; st.lastLeftNativeY = y; st.lastLeftNativeZ = z; st.lastLeftNativeYaw = yawRad;
        } else {
            st.hasRightNativeStamp = true;
            st.lastRightNativeX = x; st.lastRightNativeY = y; st.lastRightNativeZ = z; st.lastRightNativeYaw = yawRad;
        }
    }

    private static void invokeYwzjSpawnTracks(ClientLevel level, float trackScalar, float yawDeg, Vec3 pos) {
        if (!ywzjSpawnTracksResolved) {
            ywzjSpawnTracksResolved = true;
            try {
                Class<?> pu = Class.forName("org.ywzj.vehicle.util.ParticleUtil");
                Method m = pu.getMethod("spawnTracks", Level.class, float.class, float.class, Vec3[].class);
                m.setAccessible(true);
                ywzjSpawnTracksMethod = m;
            } catch (Throwable ignored) {
                ywzjSpawnTracksMethod = null;
            }
        }
        Method m = ywzjSpawnTracksMethod;
        if (m == null) return;
        try {
            m.invoke(null, level, trackScalar, yawDeg, new Vec3[]{pos});
        } catch (Throwable ignored) {}
    }

    private static Vec3d toWorld(Vec3d origin, Quatd rot, double lx, double ly, double lz) {
        return origin.plus(rot.rotate(new Vec3d(lx, ly, lz)));
    }

    private static double wrapRad(double rad) {
        double w = rad % (Math.PI * 2.0);
        if (w > Math.PI) w -= Math.PI * 2.0;
        if (w <= -Math.PI) w += Math.PI * 2.0;
        return w;
    }
}
