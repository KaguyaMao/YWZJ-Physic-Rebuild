package io.kaguya.ywzjphys.client.vfx;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Transformd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.align.BedrockBoneObbAligner;
import cn.solarmoon.spark_core.physics.vehicle.belt.BeltCurveSample;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.client.ContinuousTrackMeshRenderer;
import io.kaguya.ywzjphys.client.WeldedTrackBeltModel;
import io.kaguya.ywzjphys.network.ClientBrokenTrackPosePacket;
import io.kaguya.ywzjphys.network.ClientVehicleVfxEventPacket;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用载具客户端特效、精准断点物理断履与殉爆飞塔中央调度器（零车型硬编码）。
 *
 * 1. 统一消费 {@link ClientVehicleVfxEventPacket}，经由 {@link VehicleVfxBackend} 触发跨平台 LumenFX JSON v1 像素风特效；
 * 2. 按实体维护持续态特效句柄（弹药架 20s 喷火柱、引擎轻/重度黑烟与火花、非殉爆阵亡闷燃黑烟、飞塔燃烧拖尾），
 *    随车体实时位姿平滑追踪并在修复/卸载/切维时零泄露关闭；
 * 3. 管理左右精准断点 {@link BrokenTrackChainSimulator} 与殉爆 {@link FlyingTurretSimulator}，
 *    并在开炮扬尘时自动采样炮口及车底真实 MC 方块材质以动态着色马赫杆扬尘环！
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class VehicleVfxClientDispatcher {
    public static final ResourceLocation VFX_PENETRATION = rl("vehicle/penetration_sparks");
    public static final ResourceLocation VFX_RICOCHET = rl("vehicle/ricochet_sparks");
    public static final ResourceLocation VFX_NON_PENETRATION = rl("vehicle/non_penetration_sparks");
    public static final ResourceLocation VFX_ERA_DETONATION = rl("vehicle/era_detonation_blast");
    public static final ResourceLocation VFX_EXIT_SPALL = rl("vehicle/exit_spall_burst");
    public static final ResourceLocation VFX_TRACK_BREAK = rl("vehicle/track_break_sparks");

    /** 惰性持有 MC SoundEvent，避免纯离线单元测试加载本类静态工具方法时触发原版 Registries 初始化。 */
    private static final class ImpactSounds {
        static final SoundEvent PENETRATION = SoundEvent.createVariableRangeEvent(rl("impact.armor_penetration"));
        static final SoundEvent RICOCHET = SoundEvent.createVariableRangeEvent(rl("impact.armor_ricochet"));
        static final SoundEvent NONPEN = SoundEvent.createVariableRangeEvent(rl("impact.armor_nonpen"));
        static final SoundEvent ERA_BLAST = SoundEvent.createVariableRangeEvent(rl("impact.armor_era_blast"));
    }
    public static final ResourceLocation VFX_AMMO_COOKOFF = rl("vehicle/ammo_cookoff_flame");
    public static final ResourceLocation VFX_AMMO_DETONATION = rl("vehicle/ammo_detonation_blast");
    public static final ResourceLocation VFX_HULL_KILL_WRECK = rl("vehicle/hull_kill_wreck_smoke");
    public static final ResourceLocation VFX_ENGINE_DAMAGED = rl("vehicle/engine_damaged_smoke");
    public static final ResourceLocation VFX_ENGINE_DISABLED = rl("vehicle/engine_disabled_smoke");
    public static final ResourceLocation VFX_MUZZLE_DUST = rl("vehicle/muzzle_ground_dust");
    public static final ResourceLocation VFX_MUZZLE_HULL_SHOCK_DUST = rl("vehicle/muzzle_hull_shock_dust");
    public static final ResourceLocation VFX_MUZZLE_DOWNRANGE_WAKE = rl("vehicle/muzzle_downrange_wake");
    public static final ResourceLocation VFX_MUZZLE_FLASH = rl("vehicle/muzzle_flash_blast");
    public static final ResourceLocation VFX_MUZZLE_FLASH_APFSDS = rl("vehicle/muzzle_flash_apfsds");
    public static final ResourceLocation VFX_MUZZLE_BORE_SMOKE = rl("vehicle/muzzle_bore_smoke");
    public static final ResourceLocation VFX_MG_MUZZLE_FLASH = rl("vehicle/mg_muzzle_flash");
    public static final ResourceLocation VFX_SMOKE_LAUNCHER_POP = rl("vehicle/smoke_launcher_pop");
    public static final ResourceLocation VFX_DRIVE_TRACK_DUST = rl("vehicle/drive_track_dust");
    public static final ResourceLocation VFX_DRIVE_TRACK_CLODS = rl("vehicle/drive_track_clods");
    public static final ResourceLocation VFX_DRIVE_PIVOT_DUST = rl("vehicle/drive_pivot_dust");
    public static final ResourceLocation VFX_DRIVE_WATER_SPLASH = rl("vehicle/drive_water_splash");
    public static final ResourceLocation VFX_EXHAUST_DIESEL = rl("vehicle/exhaust_diesel_smoke");
    public static final ResourceLocation VFX_EXHAUST_TURBINE = rl("vehicle/exhaust_turbine_haze");

    /** 发射端距离剔除与高频撞击火花/机枪枪口焰节流，确保百车混战时高帧率零过绘；同时放宽至 280 m 覆盖开镜坦克远距对炮！ */
    public static final double VFX_SPARK_CULL_DIST_SQ = 280.0 * 280.0;
    public static final double VFX_PERSISTENT_CULL_DIST_SQ = 180.0 * 180.0;
    public static final double VFX_WAKE_NEAR_DIST_SQ = 48.0 * 48.0;
    public static final double VFX_WAKE_MID_DIST_SQ = 96.0 * 96.0;
    public static final double WAKE_MAX_HEIGHT_ABOVE_GROUND_M = 4.6;
    /** 开炮后炮口抽烟机持续余烟跟随炮管口的时长（毫秒，还原 GHPC 约 3.2 秒持续抽烟余烟丝）。 */
    public static final long MUZZLE_BORE_SMOKE_DURATION_MS = 3200L;
    private static final long SPARK_THROTTLE_NANOS = 70_000_000L; // 70 ms
    private static final long MG_THROTTLE_NANOS = 65_000_000L; // 65 ms

    /** 动态炮管口实时世界位姿（精准融合车体 6-DOF + 炮塔旋转 + 炮管俯仰 + 炮管驻退复进）。 */
    public record LiveMuzzlePose(Vec3 worldPos, Vec3 forwardDir, Quaternionf orientFromUp) {}

    /**
     * 精确计算当前帧动态炮管口尖端世界坐标与朝向（纯静态可单测）：
     * 与服务端 {@link TrackedVehicleController} 同源采用 {@link BedrockBoneObbAligner}，并实时扣减
     * {@code snap.getBarrelRecoilM()} 炮管驻退行程，确保抽烟机余烟源头 0 mm 死死固定在炮管口！
     */
    public static LiveMuzzlePose computeLiveMuzzlePose(TrackedPhysicsConfig cfg, VehicleRenderSnapshot snap) {
        Vec3d hullCenterMc = TrackedVehicleController.computeWheelBoundedHullObb(cfg.chassis(), cfg)[0];
        Quatd hullRot = snap.getRotation();
        Vec3d hullCenterWorld = snap.getPosition().plus(hullRot.rotate(hullCenterMc));
        TrackedPhysicsConfig.TurretConfig tc = cfg.turret();
        Vec3d mcMuzzle = TrackedVehicleController.toMcLocal(tc.muzzleOffset());
        double recoilM = Math.max(0.0, snap.getBarrelRecoilM());
        Vec3d recoiledMuzzleOffset = new Vec3d(
                mcMuzzle.getX(),
                mcMuzzle.getY(),
                Math.max(0.20, mcMuzzle.getZ() - recoilM)
        );
        Transformd muzzleTf = BedrockBoneObbAligner.INSTANCE.computeBarrelAndMuzzleTransform(
                new Transformd(hullCenterWorld, hullRot),
                TrackedVehicleController.toMcLocal(tc.turretPivot()).minus(hullCenterMc),
                snap.getTurretYawRad(),
                TrackedVehicleController.toMcLocal(tc.barrelPivot()).minus(TrackedVehicleController.toMcLocal(tc.turretPivot())),
                snap.getBarrelPitchRad(),
                recoiledMuzzleOffset
        ).getSecond();
        Vec3d mp = muzzleTf.getPosition();
        Vec3d fwd = muzzleTf.getRotation().rotate(Vec3d.Companion.getUNIT_Z()).normalized();
        Vec3 worldPos = new Vec3(mp.getX(), mp.getY(), mp.getZ());
        Vec3 forwardDir = new Vec3(fwd.getX(), fwd.getY(), fwd.getZ());
        Quaternionf orient = rotationFromUpDir((float) fwd.getX(), (float) fwd.getY(), (float) fwd.getZ());
        return new LiveMuzzlePose(worldPos, forwardDir, orient);
    }

    /** 炮管前方弹道高速气流卷尘/卷雪有界待发队列（最多 48 段，百车齐射零膨胀、0 GC 复用）。 */
    private static final int MAX_PENDING_WAKE_NODES = 48;
    private static final class PendingWakeNode {
        boolean active;
        long triggerAtMs;
        double x, y, z;
        float dirX, dirY, dirZ;
        float scale;
        float r, g, b, a;
        boolean waterMode;
    }
    private static final PendingWakeNode[] PENDING_WAKE_POOL = new PendingWakeNode[MAX_PENDING_WAKE_NODES];
    static {
        for (int i = 0; i < MAX_PENDING_WAKE_NODES; i++) {
            PENDING_WAKE_POOL[i] = new PendingWakeNode();
        }
    }
    private static int pendingWakeCursor = 0;

    /**
     * GHPC 炮管前方弹道高速气流（马赫锥/炮口前冲激波）掠地卷尘/卷雪物理衰减模型（纯静态可单测）：
     * - 弹道已钻入前方地形/山体（{@code heightAboveGroundM < -0.5}）或仰射离地过高（{@code > 4.6 m}）返回 {@code 0}；
     * - 平射/低空贴地掠飞（{@code 0..2.2 m}）最强，随掠地高度升高与距炮口拉远平滑衰减，APFSDS 穿透波前更长更猛。
     */
    public static float computeDownrangeWakeFactor(
            double distFromMuzzleM,
            double heightAboveGroundM,
            boolean isApfsds
    ) {
        if (!Double.isFinite(distFromMuzzleM) || !Double.isFinite(heightAboveGroundM)) return 0.0f;
        if (heightAboveGroundM < -0.5 || heightAboveGroundM > WAKE_MAX_HEIGHT_ABOVE_GROUND_M) return 0.0f;
        double maxRangeM = isApfsds ? 28.0 : 19.0;
        if (distFromMuzzleM < 0.5 || distFromMuzzleM > maxRangeM) return 0.0f;

        double hClamped = Math.max(0.0, heightAboveGroundM);
        double heightGain = Math.max(0.22, 1.0 - (hClamped / WAKE_MAX_HEIGHT_ABOVE_GROUND_M) * 0.78);
        double distDecay = Math.max(0.30, 1.0 - (distFromMuzzleM / maxRangeM) * 0.62);
        double ammoBoost = isApfsds ? 1.12 : 0.94;
        return (float) Math.min(1.25, heightGain * distDecay * ammoBoost);
    }

    private static ResourceLocation rl(String path) {
        return new ResourceLocation(YwzjPhysicRebuildMod.MOD_ID, path);
    }

    public static final class EntityVfxState {
        public @Nullable BrokenTrackChainSimulator leftBrokenTrack;
        public @Nullable BrokenTrackChainSimulator rightBrokenTrack;
        public @Nullable FlyingTurretSimulator flyingTurret;
        public boolean turretBlownOff = false;
        public boolean nonCookOffKilled = false;

        public @Nullable VehicleVfxBackend.Handle cookOffHandle;
        public @Nullable VehicleVfxBackend.Handle engineHandle;
        public int engineHandleTier = 0; // 0=none, 1=damaged grey, 2=disabled black+sparks
        public @Nullable VehicleVfxBackend.Handle wreckHandle;
        public @Nullable VehicleVfxBackend.Handle flyingTurretTrailHandle;
        public @Nullable VehicleVfxBackend.Handle muzzleSmokeHandle;
        public long muzzleSmokeUntilMs = 0L;
        public long lastStepNanos = 0L;
        public long lastSparkNanos = 0L;
        public long lastMgNanos = 0L;

        public void closeAllHandles() {
            closeSafe(cookOffHandle); cookOffHandle = null;
            closeSafe(engineHandle); engineHandle = null; engineHandleTier = 0;
            closeSafe(wreckHandle); wreckHandle = null;
            closeSafe(flyingTurretTrailHandle); flyingTurretTrailHandle = null;
            closeSafe(muzzleSmokeHandle); muzzleSmokeHandle = null; muzzleSmokeUntilMs = 0L;
        }
    }

    private static final Map<Integer, EntityVfxState> STATES = new ConcurrentHashMap<>();

    private VehicleVfxClientDispatcher() {}

    public static EntityVfxState getOrCreateState(int entityId) {
        return STATES.computeIfAbsent(entityId, id -> new EntityVfxState());
    }

    @Nullable
    public static EntityVfxState getState(int entityId) {
        return STATES.get(entityId);
    }

    public static void handlePacket(ClientVehicleVfxEventPacket pkt) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || pkt == null) return;

        VehicleVfxBackend backend = VehicleVfxBackend.Holder.get();
        Vec3 pos = new Vec3(pkt.posX, pkt.posY, pkt.posZ);
        Quaternionf orient = rotationFromUpDir(pkt.dirX, pkt.dirY, pkt.dirZ);
        Entity entity = level.getEntity(pkt.entityId);
        EntityVfxState st = getOrCreateState(pkt.entityId);

        switch (pkt.eventType) {
            case PENETRATION_SPARKS -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) return;
                if (pkt.extraFloat < 50.0f && shouldThrottleSpark(st)) return;
                float scale = Math.max(0.65f, pkt.intensity);
                backend.spawn(level, VFX_PENETRATION, pos, orient, scale, 1f, 1f, 1f, 1f, false);
                playImpactSound(level, pos, ImpactSounds.PENETRATION, Math.min(2.6f, 1.45f * scale), 0.94f, 0.12f);
            }
            case RICOCHET_SPARKS -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) return;
                if (pkt.extraFloat < 50.0f && shouldThrottleSpark(st)) return;
                float scale = Math.max(0.65f, pkt.intensity);
                backend.spawn(level, VFX_RICOCHET, pos, orient, scale, 1f, 1f, 1f, 1f, false);
                playImpactSound(level, pos, ImpactSounds.RICOCHET, Math.min(2.4f, 1.35f * scale), 0.96f, 0.14f);
            }
            case NON_PENETRATION_SPARKS -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) return;
                if (pkt.extraFloat < 50.0f && shouldThrottleSpark(st)) return;
                float scale = Math.max(0.65f, pkt.intensity);
                backend.spawn(level, VFX_NON_PENETRATION, pos, orient, scale, 1f, 1f, 1f, 1f, false);
                playImpactSound(level, pos, ImpactSounds.NONPEN, Math.min(2.2f, 1.25f * scale), 0.92f, 0.12f);
            }
            case ERA_DETONATION_BLAST -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) return;
                backend.spawn(level, VFX_ERA_DETONATION, pos, orient, Math.max(0.95f, pkt.intensity), 1f, 1f, 1f, 1f, false);
                playImpactSound(level, pos, ImpactSounds.ERA_BLAST, 2.6f, 0.96f, 0.10f);
            }
            case EXIT_SPALL_BURST -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) return;
                backend.spawn(level, VFX_EXIT_SPALL, pos, orient, pkt.intensity, 1f, 1f, 1f, 1f, false);
            }
            case TRACK_BREAK -> {
                boolean left = (pkt.extraInt == 0);
                if (!isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ)) {
                    backend.spawn(level, VFX_TRACK_BREAK, pos, orient, pkt.intensity, 1f, 1f, 1f, 1f, false);
                }
                if (entity instanceof TrackedVehicle tv) {
                    spawnBrokenTrackSimulator(tv, st, left, pkt.extraFloat);
                }
            }
            case TRACK_REPAIR -> {
                boolean left = (pkt.extraInt == 0);
                if (left) st.leftBrokenTrack = null;
                else st.rightBrokenTrack = null;
            }
            case AMMO_COOK_OFF_START -> {
                if (st.cookOffHandle == null || !st.cookOffHandle.isAlive()) {
                    st.cookOffHandle = backend.spawn(level, VFX_AMMO_COOKOFF, pos, null, pkt.intensity, 1f, 1f, 1f, 1f, true);
                }
            }
            case AMMO_DETONATION_TOSS -> {
                closeSafe(st.cookOffHandle); st.cookOffHandle = null;
                closeSafe(st.engineHandle); st.engineHandle = null; st.engineHandleTier = 0;
                st.turretBlownOff = true;
                st.nonCookOffKilled = false;
                backend.spawn(level, VFX_AMMO_DETONATION, pos, null, Math.max(1.0f, pkt.intensity), 1f, 1f, 1f, 1f, false);
                if (st.wreckHandle == null || !st.wreckHandle.isAlive()) {
                    st.wreckHandle = backend.spawn(level, VFX_HULL_KILL_WRECK, pos, null, 1.15f, 1f, 1f, 1f, 1f, true);
                }
                if (entity instanceof AbstractVehicle av) {
                    TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(av.getVehicleId()).orElse(null);
                    float pivotY = cfg != null ? (float) cfg.turret().turretPivot().getY() : 1.75f;
                    float radiusM = cfg != null ? (float) Math.max(0.85, cfg.chassis().halfExtents().getX() * 0.72) : 1.05f;
                    VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(av.getId());
                    Quaternionf initQ = new Quaternionf();
                    Vec3 inheritedVel = av.getDeltaMovement().scale(20.0);
                    if (snap != null) {
                        Quatd q = snap.getRotation();
                        initQ.set((float) q.getX(), (float) q.getY(), (float) q.getZ(), (float) q.getW());
                        initQ.rotateY(snap.getTurretYawRad());
                        inheritedVel = new Vec3(snap.getLinearVelocity().getX(), snap.getLinearVelocity().getY(), snap.getLinearVelocity().getZ());
                    }
                    st.flyingTurret = new FlyingTurretSimulator(pos, initQ, inheritedVel, pivotY, radiusM, pkt.extraInt);
                    closeSafe(st.flyingTurretTrailHandle);
                    st.flyingTurretTrailHandle = backend.spawn(level, VFX_ENGINE_DISABLED, pos, null, 0.85f, 1f, 0.7f, 0.45f, 1f, true);
                }
            }
            case HULL_KILL_NON_COOKOFF -> {
                closeSafe(st.cookOffHandle); st.cookOffHandle = null;
                closeSafe(st.engineHandle); st.engineHandle = null; st.engineHandleTier = 0;
                st.turretBlownOff = false;
                st.nonCookOffKilled = true;
                backend.spawn(level, VFX_PENETRATION, pos, null, 1.4f, 1f, 0.8f, 0.5f, 1f, false);
                if (st.wreckHandle == null || !st.wreckHandle.isAlive()) {
                    st.wreckHandle = backend.spawn(level, VFX_HULL_KILL_WRECK, pos, null, 1.0f, 1f, 1f, 1f, 1f, true);
                }
            }
            case ENGINE_DAMAGE_BURST -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ) || shouldThrottleSpark(st)) return;
                backend.spawn(level, VFX_PENETRATION, pos, orient, 0.85f * pkt.intensity, 1f, 0.82f, 0.55f, 1f, false);
            }
            case MUZZLE_BLAST_DUST -> {
                if (isTooFar(mc, pos, VFX_PERSISTENT_CULL_DIST_SQ)) return;
                if (!VehicleVfxBudgetManager.INSTANCE.tryConsumeFireBudget()) return;
                float scale = Math.max(0.75f, Math.min(2.2f, pkt.intensity));
                VehicleVfxBudgetManager.WeaponVfxClass wClass = VehicleVfxBudgetManager.WeaponVfxClass.byCode(pkt.extraInt & 0x3);
                boolean isApfsds = (wClass != VehicleVfxBudgetManager.WeaponVfxClass.MAIN_HE_HEAT);

                // 优先读取当前帧实时动态炮口位姿，确保开火闪光与绑定余烟源头 0 mm 精准贴合炮管口
                Vec3 liveMuzzlePos = pos;
                Quaternionf liveMuzzleOrient = orient;
                if (entity instanceof TrackedVehicle tv) {
                    TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(tv.getVehicleId()).orElse(null);
                    VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(tv.getId());
                    if (cfg != null && snap != null) {
                        LiveMuzzlePose lmp = computeLiveMuzzlePose(cfg, snap);
                        liveMuzzlePos = lmp.worldPos();
                        liveMuzzleOrient = lmp.orientFromUp();
                    }
                }

                // 1) 主炮瞬态炮口焰（APFSDS 炽白金星芒+火药星 vs HEAT/HE/HESH 饱满暖金火球）
                ResourceLocation flashFx = isApfsds ? VFX_MUZZLE_FLASH_APFSDS : VFX_MUZZLE_FLASH;
                backend.spawn(level, flashFx, liveMuzzlePos, liveMuzzleOrient, scale, 1.0f, 1.0f, 1.0f, 1.0f, false);

                // 2) 固定源头在动态炮管口的 3.2 秒持续抽烟机余烟（跟随炮塔转动、炮管俯仰、车身移动与炮管驻退复进！）
                long nowMs = System.currentTimeMillis();
                st.muzzleSmokeUntilMs = nowMs + MUZZLE_BORE_SMOKE_DURATION_MS;
                if (st.muzzleSmokeHandle == null || !st.muzzleSmokeHandle.isAlive()) {
                    st.muzzleSmokeHandle = backend.spawn(
                            level, VFX_MUZZLE_BORE_SMOKE, liveMuzzlePos, liveMuzzleOrient,
                            Math.max(0.85f, Math.min(1.35f, scale)), 1.0f, 1.0f, 1.0f, 1.0f, true
                    );
                } else {
                    st.muzzleSmokeHandle.setPose(liveMuzzlePos, liveMuzzleOrient, Math.max(0.85f, Math.min(1.35f, scale)));
                }

                // 3) 炮口正下方近端贴地马赫杆冲尘 + 全车体四周与表面震荡波扬尘环（还原电影/战地级全车激波包裹感）
                VehicleVfxBudgetManager.SurfaceSample surf = new VehicleVfxBudgetManager.SurfaceSample();
                BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
                VehicleVfxBudgetManager.sampleSurfaceCached(
                        level, pos.x, pos.y - 1.5, pos.z,
                        VehicleVfxBudgetManager.INSTANCE.getCurrentTick(), scratch, surf
                );
                if (surf.kind == VehicleVfxBudgetManager.SurfaceKind.WATER) {
                    Vec3 waterPos = new Vec3(pos.x, surf.waterSurfaceY + 0.12, pos.z);
                    backend.spawn(level, VFX_DRIVE_WATER_SPLASH, waterPos, null, scale * 1.45f, 0.94f, 0.98f, 1.0f, 1.0f, false);
                } else {
                    float dustScale = isApfsds ? scale * 1.15f : scale;
                    float alphaScale = surf.kind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD
                            ? 0.40f
                            : (surf.kind == VehicleVfxBudgetManager.SurfaceKind.SNOW_ICE ? 1.15f : surf.dustAlphaScale);
                    Vec3 groundPos = surf.hasValidGround
                            ? new Vec3(pos.x, surf.surfaceY + 0.08, pos.z)
                            : findGroundPointBelow(level, pos, 4.5);
                    backend.spawn(level, VFX_MUZZLE_DUST, groundPos, null, dustScale,
                            surf.dustR, surf.dustG, surf.dustB, alphaScale, false);
                }

                // 3.5) 全车体四周 360° 贴地 + 车身表面震荡波扬尘（按车体真实尺寸与车底地表自适应，远景 > 96m 自动略过守住百车百帧）
                if (entity instanceof AbstractVehicle av && !isTooFar(mc, pos, VFX_WAKE_MID_DIST_SQ)) {
                    spawnHullShockwaveDust(level, backend, av, scale, scratch);
                }

                // 4) GHPC 招牌：炮管前方 2.2–22.8 m 沿高速炮弹弹道投影线的连贯链式气流扬起与飘散路径！
                scheduleDownrangeProjectileWake(mc, level, backend, pos, pkt.dirX, pkt.dirY, pkt.dirZ, scale, isApfsds);
            }
            case MG_MUZZLE_FLASH -> {
                if (isTooFar(mc, pos, VFX_SPARK_CULL_DIST_SQ) || shouldThrottleMg(st)) return;
                if (!VehicleVfxBudgetManager.INSTANCE.tryConsumeFireBudget()) return;
                float mgScale = Math.max(0.70f, Math.min(1.50f, pkt.intensity));
                backend.spawn(level, VFX_MG_MUZZLE_FLASH, pos, orient, mgScale, 1.0f, 1.0f, 1.0f, 1.0f, false);
            }
            case SMOKE_LAUNCHER_POP -> {
                if (isTooFar(mc, pos, VFX_PERSISTENT_CULL_DIST_SQ)) return;
                if (!VehicleVfxBudgetManager.INSTANCE.tryConsumeFireBudget()) return;
                float smokeScale = Math.max(0.85f, Math.min(1.60f, pkt.intensity));
                backend.spawn(level, VFX_SMOKE_LAUNCHER_POP, pos, orient, smokeScale, 1.0f, 1.0f, 1.0f, 1.0f, false);
            }
        }
    }

    /** 接收服务端 20 Hz 真实 Rapier 物理体断履链位姿包，直接驱动客户端 3D 履带网格与 F6 物理刚体盒。 */
    public static void handleBrokenTrackPose(ClientBrokenTrackPosePacket pkt) {
        if (pkt == null) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        EntityVfxState st = getOrCreateState(pkt.entityId);
        if (!pkt.active) {
            if (pkt.leftSide) st.leftBrokenTrack = null;
            else st.rightBrokenTrack = null;
            return;
        }
        BrokenTrackChainSimulator sim = pkt.leftSide ? st.leftBrokenTrack : st.rightBrokenTrack;
        if (sim == null) {
            Entity e = level.getEntity(pkt.entityId);
            if (e instanceof TrackedVehicle tv) {
                spawnBrokenTrackSimulator(tv, st, pkt.leftSide, pkt.breakArcS);
                sim = pkt.leftSide ? st.leftBrokenTrack : st.rightBrokenTrack;
            }
        }
        if (sim != null) {
            sim.applyServerPhysicsChain(
                    pkt.posX, pkt.posY, pkt.posZ,
                    pkt.normX, pkt.normY, pkt.normZ,
                    pkt.segHalfWidthM, pkt.segHalfThickM, pkt.segHalfLenM
            );
        }
    }

    private static void spawnBrokenTrackSimulator(TrackedVehicle vehicle, EntityVfxState st, boolean left, float breakArcS) {
        TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (cfg == null) return;
        WeldedTrackBeltModel belt = ContinuousTrackMeshRenderer.INSTANCE.getBeltModel(cfg, left);
        if (belt == null || !belt.hasWeldedPolyMesh()) return;
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap == null) return;
        float[] offsets = snap.getWheelCompressions();
        double speed = left ? snap.getLeftTrackSpeedMps() : snap.getRightTrackSpeedMps();
        double travel = left ? snap.getLeftBeltDistanceM() : snap.getRightBeltDistanceM();
        List<BeltCurveSample> curve = belt.solveFrame(offsets, Math.max(-1.0, Math.min(1.0, speed / 12.0)),
                snap.getPosition(), snap.getRotation(),
                left ? snap.getLeftWorldCrests() : snap.getRightWorldCrests(), null);
        BrokenTrackChainSimulator sim = new BrokenTrackChainSimulator(
                cfg, belt, curve, snap.getPosition(), snap.getRotation(),
                snap.getLinearVelocity(), breakArcS, travel, speed
        );
        if (left) st.leftBrokenTrack = sim;
        else st.rightBrokenTrack = sim;
    }

    /** 每客户端 20 Hz tick 推进持续态特效锚点同步、断履防遗漏保底与实体清理（零句柄泄露）。 */
    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        VehicleVfxBackend backend = VehicleVfxBackend.Holder.get();

        // 0. 推进炮管前方弹道高速气流链式卷尘/卷雪待发序列（零 GC，按毫秒波前依次引爆）
        drainPendingDownrangeWakes(level, backend, System.currentTimeMillis());

        // 1. 仅扫描托管载具表（不再全图遍历 level.entitiesForRendering()）；健康满血无损车 O(1) 首行跳过零分配！
        for (Map.Entry<Integer, ClientTrackedStateStore.ClientTrackEntry> kv : ClientTrackedStateStore.INSTANCE.getActiveEntries().entrySet()) {
            int id = kv.getKey();
            ClientTrackedStateStore.ClientTrackEntry entry = kv.getValue();
            boolean entryNeedsVfx = entry.isCookingOff()
                    || entry.enginePct < 65
                    || entry.isEngineDisabled()
                    || entry.isLeftTrackDisabled()
                    || entry.isRightTrackDisabled()
                    || entry.hullHp <= 0.0f
                    || STATES.containsKey(id);
            if (!entryNeedsVfx) continue;

            Entity e = level.getEntity(id);
            if (!(e instanceof TrackedVehicle tv) || !YwzjPhysicsRegistry.isManaged(tv)) continue;
            TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(tv.getVehicleId()).orElse(null);
            if (cfg == null) continue;
            VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(id);
            Vec3d origin = snap != null ? snap.getPosition() : new Vec3d(tv.getX(), tv.getY(), tv.getZ());
            Quatd rot = snap != null ? snap.getRotation() : Quatd.Companion.getIDENTITY();

            boolean needsState = entry.isCookingOff() || entry.enginePct < 65 || entry.isEngineDisabled()
                    || entry.isLeftTrackDisabled() || entry.isRightTrackDisabled()
                    || tv.isDestroyed() || STATES.containsKey(id);
            if (!needsState) continue;

            EntityVfxState st = getOrCreateState(id);

            // 若客户端刚进视野就发现某侧已断履但尚未建立物理断履链，按中前段保底补建
            if (entry.isLeftTrackDisabled() && st.leftBrokenTrack == null) {
                spawnBrokenTrackSimulator(tv, st, true, 1.8f);
            } else if (!entry.isLeftTrackDisabled() && st.leftBrokenTrack != null) {
                st.leftBrokenTrack = null;
            }
            if (entry.isRightTrackDisabled() && st.rightBrokenTrack == null) {
                spawnBrokenTrackSimulator(tv, st, false, 1.8f);
            } else if (!entry.isRightTrackDisabled() && st.rightBrokenTrack != null) {
                st.rightBrokenTrack = null;
            }

            // 炮塔顶锚点（弹药架喷火柱 / 车体阵亡黑烟）
            Vec3d turretLocal = new Vec3d(0.0, cfg.turret().turretPivot().getY() + 0.55, cfg.turret().turretPivot().getZ());
            Vec3 turretWorld = toMcVec(origin.plus(rot.rotate(turretLocal)));
            // 车尾动力舱顶锚点（引擎黑烟/火星）
            double engZ = cfg.modules().engineMaxZ() - 0.35;
            double engY = cfg.chassis().comOffset().getY() + cfg.chassis().halfExtents().getY() + 0.15;
            Vec3 engineWorld = toMcVec(origin.plus(rot.rotate(new Vec3d(0.0, engY, engZ))));

            // A) 弹药架 20s Cook-off 喷火柱（远距 > 160m 自动暂歇降载）
            boolean farAway = isTooFar(mc, turretWorld, VFX_PERSISTENT_CULL_DIST_SQ);
            if (entry.isCookingOff() && !tv.isDestroyed() && !farAway) {
                if (st.cookOffHandle == null || !st.cookOffHandle.isAlive()) {
                    st.cookOffHandle = backend.spawn(level, VFX_AMMO_COOKOFF, turretWorld, null, 1.0f, 1f, 1f, 1f, 1f, true);
                } else {
                    st.cookOffHandle.setPose(turretWorld, toJomlQuat(rot), 1.0f);
                }
            } else if (st.cookOffHandle != null) {
                closeSafe(st.cookOffHandle);
                st.cookOffHandle = null;
            }

            // B) 发动机五阶战损黑烟/灰烟（Tier 1 40~65% 灰烟，Tier 2 Disabled/0% 浓黑烟+周期火星）
            int wantTier = (tv.isDestroyed() || farAway) ? 0
                    : (entry.isEngineDisabled() || entry.enginePct <= 20 ? 2
                    : (entry.enginePct < 65 ? 1 : 0));
            if (wantTier != st.engineHandleTier) {
                closeSafe(st.engineHandle);
                st.engineHandle = null;
                st.engineHandleTier = wantTier;
            }
            if (wantTier > 0) {
                ResourceLocation fx = wantTier == 2 ? VFX_ENGINE_DISABLED : VFX_ENGINE_DAMAGED;
                if (st.engineHandle == null || !st.engineHandle.isAlive()) {
                    st.engineHandle = backend.spawn(level, fx, engineWorld, null, 1.0f, 1f, 1f, 1f, 1f, true);
                } else {
                    st.engineHandle.setPose(engineWorld, null, 1.0f);
                }
            }

            // C) 摧毁残骸持续黑烟
            if (tv.isDestroyed() && !farAway) {
                if (st.wreckHandle == null || !st.wreckHandle.isAlive()) {
                    st.wreckHandle = backend.spawn(level, VFX_HULL_KILL_WRECK, turretWorld, null, 1.0f, 1f, 1f, 1f, 1f, true);
                } else {
                    st.wreckHandle.setPose(turretWorld, null, 1.0f);
                }
            } else if (st.wreckHandle != null && (farAway || (!st.turretBlownOff && !st.nonCookOffKilled))) {
                closeSafe(st.wreckHandle);
                st.wreckHandle = null;
            }

            // D) 飞塔燃烧黑烟拖尾
            if (st.flyingTurret != null) {
                if (st.flyingTurret.isExpired()) {
                    closeSafe(st.flyingTurretTrailHandle);
                    st.flyingTurretTrailHandle = null;
                } else if (st.flyingTurretTrailHandle != null && st.flyingTurretTrailHandle.isAlive()) {
                    st.flyingTurretTrailHandle.setPose(st.flyingTurret.position(), null, st.flyingTurret.grounded ? 0.55f : 0.90f);
                }
            }

            // E) 炮口抽烟机持续余烟：到期、摧毁或远距自动关闭，活跃期内由 60–144 FPS 渲染帧同步锁死炮口尖端
            if (st.muzzleSmokeHandle != null) {
                long nowMs = System.currentTimeMillis();
                if (tv.isDestroyed() || farAway || nowMs >= st.muzzleSmokeUntilMs || !st.muzzleSmokeHandle.isAlive()) {
                    closeSafe(st.muzzleSmokeHandle);
                    st.muzzleSmokeHandle = null;
                    st.muzzleSmokeUntilMs = 0L;
                } else if (snap != null) {
                    LiveMuzzlePose lmp = computeLiveMuzzlePose(cfg, snap);
                    st.muzzleSmokeHandle.setPose(lmp.worldPos(), lmp.orientFromUp(), 1.0f);
                }
            }
        }

        // 2. 清理已消失/卸载实体的句柄防泄露
        Iterator<Map.Entry<Integer, EntityVfxState>> it = STATES.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, EntityVfxState> me = it.next();
            Entity e = level.getEntity(me.getKey());
            if (e == null || e.isRemoved()) {
                me.getValue().closeAllHandles();
                it.remove();
            }
        }
    }

    /**
     * 每渲染帧（60–144 FPS）同步活跃炮口抽烟机余烟源头至最新插值炮管口（含车身移动、炮塔转动、俯仰与驻退复进），
     * 平时无活跃余烟时 O(1) 快速跳过零开销，确保高帧率下余烟源头 0 mm 焊死在炮管口尖端！
     */
    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END || STATES.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.isPaused()) return;
        long nowMs = System.currentTimeMillis();

        for (Map.Entry<Integer, EntityVfxState> kv : STATES.entrySet()) {
            EntityVfxState st = kv.getValue();
            VehicleVfxBackend.Handle h = st.muzzleSmokeHandle;
            if (h == null) continue;
            if (nowMs >= st.muzzleSmokeUntilMs || !h.isAlive()) {
                closeSafe(h);
                st.muzzleSmokeHandle = null;
                st.muzzleSmokeUntilMs = 0L;
                continue;
            }
            Entity e = level.getEntity(kv.getKey());
            if (!(e instanceof TrackedVehicle tv) || tv.isRemoved() || tv.isDestroyed()) {
                closeSafe(h);
                st.muzzleSmokeHandle = null;
                st.muzzleSmokeUntilMs = 0L;
                continue;
            }
            TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(tv.getVehicleId()).orElse(null);
            VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(tv.getId());
            if (cfg != null && snap != null) {
                LiveMuzzlePose lmp = computeLiveMuzzlePose(cfg, snap);
                h.setPose(lmp.worldPos(), lmp.orientFromUp(), 1.0f);
            }
        }
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        clearAll();
    }

    public static void clearAll() {
        for (EntityVfxState st : STATES.values()) {
            st.closeAllHandles();
        }
        STATES.clear();
        for (PendingWakeNode n : PENDING_WAKE_POOL) {
            n.active = false;
        }
        TrackMarkGroundRenderer.clearAll();
        VehicleDriveVfxController.clearAll();
    }

    public static void removeEntity(int entityId) {
        EntityVfxState st = STATES.remove(entityId);
        if (st != null) st.closeAllHandles();
        TrackMarkGroundRenderer.removeVehicle(entityId);
        VehicleDriveVfxController.removeEntity(entityId);
    }

    private static void playImpactSound(ClientLevel level, Vec3 pos, SoundEvent sfx, float volume, float basePitch, float pitchJitter) {
        if (level == null || sfx == null) return;
        float pitch = basePitch + (level.random.nextFloat() - 0.5f) * pitchJitter;
        level.playLocalSound(pos.x, pos.y, pos.z, sfx, SoundSource.PLAYERS, volume, pitch, false);
    }

    /** 按炮口下方真实 MC 方块实时映射现实世界 5 大地形扬尘色带（沙/红沙/泥土/草地/积雪/水泥岩）。 */
    public static float[] sampleGroundDustColorRgb(ClientLevel level, Vec3 worldPos, int fallbackRgb) {
        BlockPos.MutableBlockPos bp = new BlockPos.MutableBlockPos(
                (int) Math.floor(worldPos.x), (int) Math.floor(worldPos.y), (int) Math.floor(worldPos.z));
        for (int dy = 0; dy <= 5; dy++) {
            BlockState bs = level.getBlockState(bp);
            if (!bs.isAir() && bs.getFluidState().isEmpty()) {
                if (bs.is(Blocks.SNOW) || bs.is(Blocks.SNOW_BLOCK) || bs.is(Blocks.POWDER_SNOW) || bs.is(BlockTags.ICE)) {
                    return new float[]{0.92f, 0.95f, 0.98f}; // 极寒积雪白雾
                }
                if (bs.is(Blocks.RED_SAND) || bs.is(Blocks.RED_SANDSTONE) || bs.is(BlockTags.TERRACOTTA)) {
                    return new float[]{0.78f, 0.49f, 0.30f}; // 红沙岩尘
                }
                if (bs.is(BlockTags.SAND) || bs.is(Blocks.SANDSTONE) || bs.is(Blocks.SMOOTH_SANDSTONE)) {
                    return new float[]{0.85f, 0.72f, 0.55f}; // 荒漠黄沙盘
                }
                if (bs.is(Blocks.GRASS_BLOCK) || bs.is(Blocks.MOSS_BLOCK) || bs.is(BlockTags.LEAVES)) {
                    return new float[]{0.54f, 0.55f, 0.40f}; // 演训草坡土沫
                }
                if (bs.is(BlockTags.DIRT) || bs.is(Blocks.MUD) || bs.is(Blocks.PODZOL) || bs.is(Blocks.FARMLAND)) {
                    return new float[]{0.44f, 0.34f, 0.25f}; // 湿润重泥土尘
                }
                if (bs.is(BlockTags.BASE_STONE_OVERWORLD) || bs.is(Blocks.GRAVEL) || bs.is(Blocks.COBBLESTONE)) {
                    return new float[]{0.64f, 0.63f, 0.60f}; // 城市混凝土/砾石灰尘
                }
                // 通用兜底：取方块地图色并适度提亮防发黑
                int col = bs.getMapColor(level, bp).col;
                if (col != 0) {
                    float r = Math.min(1f, ((col >> 16) & 0xFF) / 255f * 0.85f + 0.18f);
                    float g = Math.min(1f, ((col >> 8) & 0xFF) / 255f * 0.85f + 0.16f);
                    float b = Math.min(1f, (col & 0xFF) / 255f * 0.85f + 0.14f);
                    return new float[]{r, g, b};
                }
                break;
            }
            bp.move(0, -1, 0);
        }
        if (fallbackRgb != 0) {
            return new float[]{
                    ((fallbackRgb >> 16) & 0xFF) / 255f,
                    ((fallbackRgb >> 8) & 0xFF) / 255f,
                    (fallbackRgb & 0xFF) / 255f
            };
        }
        return new float[]{0.76f, 0.68f, 0.56f};
    }

    private static Vec3 findGroundPointBelow(ClientLevel level, Vec3 pos, double maxDrop) {
        BlockPos.MutableBlockPos bp = new BlockPos.MutableBlockPos(
                (int) Math.floor(pos.x), (int) Math.floor(pos.y), (int) Math.floor(pos.z));
        int steps = (int) Math.ceil(maxDrop);
        for (int i = 0; i <= steps; i++) {
            BlockState bs = level.getBlockState(bp);
            if (!bs.isAir() && bs.getFluidState().isEmpty()) {
                return new Vec3(pos.x, bp.getY() + 1.05, pos.z);
            }
            bp.move(0, -1, 0);
        }
        return new Vec3(pos.x, pos.y - 1.4, pos.z);
    }

    /** 将局部 +Y 旋转对齐目标法向/方向向量，供击穿、跳弹、断履火星锥精准定向喷射。 */
    public static Quaternionf rotationFromUpDir(float dx, float dy, float dz) {
        Vector3f to = new Vector3f(dx, dy, dz);
        if (to.lengthSquared() < 1e-6f) return new Quaternionf();
        to.normalize();
        return new Quaternionf().rotationTo(new Vector3f(0f, 1f, 0f), to);
    }

    private static Vec3 toMcVec(Vec3d v) {
        return new Vec3(v.getX(), v.getY(), v.getZ());
    }

    private static Quaternionf toJomlQuat(Quatd q) {
        return new Quaternionf((float) q.getX(), (float) q.getY(), (float) q.getZ(), (float) q.getW());
    }

    /**
     * 主炮开火全车体四周 360° 贴地 + 车体表面震荡波扬尘（零车型硬编码，按车体包围盒尺寸与车底真实地形自动匹配）。
     */
    private static void spawnHullShockwaveDust(
            ClientLevel level,
            VehicleVfxBackend backend,
            AbstractVehicle vehicle,
            float baseScale,
            BlockPos.MutableBlockPos scratch
    ) {
        TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        double hx = snap != null ? snap.getPosition().getX() : vehicle.getX();
        double hy = snap != null ? snap.getPosition().getY() : vehicle.getY();
        double hz = snap != null ? snap.getPosition().getZ() : vehicle.getZ();

        // 仅提取车体水平偏航角，确保贴地震荡尘环始终水平贴合地面且表面矩形与车体长宽对齐
        float hullYawRad;
        if (snap != null) {
            Vec3d fwd = snap.getRotation().rotate(Vec3d.Companion.getUNIT_Z());
            hullYawRad = (float) Math.atan2(fwd.getX(), fwd.getZ());
        } else {
            hullYawRad = (float) Math.toRadians(-vehicle.getYRot());
        }
        Quaternionf yawOnly = new Quaternionf().rotationY(hullYawRad);

        // 按车体物理半宽自适配震荡环尺度（基准 1.85 m 半宽 -> 1.0x）
        float sizeRatio = 1.0f;
        if (cfg != null) {
            double halfW = Math.max(1.1, cfg.chassis().halfExtents().getX());
            sizeRatio = (float) Math.max(0.72, Math.min(1.38, halfW / 1.85));
        }

        VehicleVfxBudgetManager.SurfaceSample hullSurf = new VehicleVfxBudgetManager.SurfaceSample();
        VehicleVfxBudgetManager.sampleSurfaceCached(
                level, hx, hy + 0.15, hz,
                VehicleVfxBudgetManager.INSTANCE.getCurrentTick(), scratch, hullSurf
        );
        if (hullSurf.kind == VehicleVfxBudgetManager.SurfaceKind.WATER) {
            Vec3 waterPos = new Vec3(hx, hullSurf.waterSurfaceY + 0.14, hz);
            backend.spawn(level, VFX_DRIVE_WATER_SPLASH, waterPos, yawOnly,
                    baseScale * sizeRatio * 1.25f, 0.94f, 0.98f, 1.0f, 0.88f, false);
            return;
        }
        double groundY = hullSurf.hasValidGround
                ? hullSurf.surfaceY + 0.12
                : findGroundPointBelow(level, new Vec3(hx, hy + 0.4, hz), 3.0).y;
        boolean isSnow = hullSurf.kind == VehicleVfxBudgetManager.SurfaceKind.SNOW_ICE;
        boolean isHardRoad = hullSurf.kind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD;
        float shockScale = baseScale * sizeRatio * (isSnow ? 1.16f : (isHardRoad ? 0.85f : 1.0f));
        float shockAlpha = isHardRoad ? 0.34f : (isSnow ? 1.05f : hullSurf.dustAlphaScale);
        backend.spawn(
                level,
                VFX_MUZZLE_HULL_SHOCK_DUST,
                new Vec3(hx, groundY, hz),
                yawOnly,
                shockScale,
                hullSurf.dustR,
                hullSurf.dustG,
                hullSurf.dustB,
                shockAlpha,
                false
        );
    }

    /**
     * 沿主炮射击方向前向 3–25 m 逐点探测地面高度与真实地形材质，按超音速波前时间序
     * 逐段引爆贴地前冲的烟尘/积雪/水雾长廊（遇山体自动终止，仰射离地过高不误触发）。
     */
    private static void scheduleDownrangeProjectileWake(
            Minecraft mc,
            ClientLevel level,
            VehicleVfxBackend backend,
            Vec3 muzzlePos,
            float rawDirX, float rawDirY, float rawDirZ,
            float baseScale,
            boolean isApfsds
    ) {
        double camDistSq = distanceSqToCamera(mc, muzzlePos);
        if (camDistSq > VFX_WAKE_MID_DIST_SQ) return;

        Vector3f fDir = new Vector3f(rawDirX, rawDirY, rawDirZ);
        if (fDir.lengthSquared() < 1.0e-6f) return;
        fDir.normalize();

        // 高角仰射（仰角 > 16° 且远离地面）快速早退，省去远端地形扫描
        if (fDir.y > 0.28f) return;

        boolean nearCam = camDistSq <= VFX_WAKE_NEAR_DIST_SQ;
        // 加密连贯前向剖面，避免“一坨一坨”断档；配合 J 形力场曲线与顺风飘散形成整条流畅扬尘长廊
        double[] stations = isApfsds
                ? (nearCam ? new double[]{2.2, 4.8, 7.6, 10.8, 14.4, 18.4, 22.8} : new double[]{3.5, 9.5, 16.5})
                : (nearCam ? new double[]{2.2, 5.0, 8.2, 11.8, 15.6} : new double[]{3.5, 9.5});

        // 卷尘喷涌方向：先以低仰角（~13°）沿炮管水平方向贴地猛冲 + 左右交替微外翻翼角（模拟超音速弹道两侧外翻涡流），
        // 再由特效内 force_over_life 向上拐弯弧形扬起、velocity_over_life + vector_field 3D 旋涡顺风拉长飘散！
        float horizLen = (float) Math.hypot(fDir.x, fDir.z);
        float hx = horizLen > 1.0e-4f ? (fDir.x / horizLen) : 0.0f;
        float hz = horizLen > 1.0e-4f ? (fDir.z / horizLen) : 1.0f;
        // 水平侧向单位向量（垂直于炮管水平投影）
        float sideX = -hz;
        float sideZ = hx;

        long nowMs = System.currentTimeMillis();
        long tick = VehicleVfxBudgetManager.INSTANCE.getCurrentTick();
        BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
        VehicleVfxBudgetManager.SurfaceSample surf = new VehicleVfxBudgetManager.SurfaceSample();

        for (int i = 0; i < stations.length; i++) {
            double s = stations[i];
            double px = muzzlePos.x + fDir.x * s;
            double py = muzzlePos.y + fDir.y * s;
            double pz = muzzlePos.z + fDir.z * s;

            // 每次清空缓存坐标强制对当前前向剖面精确采样真实地表（自动兼容 MC 原版块、雪层、水面与 Esterrin 微地形）
            surf.cachedBlockX = Integer.MIN_VALUE;
            VehicleVfxBudgetManager.sampleSurfaceCached(level, px, py - 0.5, pz, tick, scratchPos, surf);
            if (!surf.hasValidGround) {
                // 可能弹道离地略高（1.5~4.5 m），向下再深探 3 格确认地面
                surf.cachedBlockX = Integer.MIN_VALUE;
                VehicleVfxBudgetManager.sampleSurfaceCached(level, px, py - 3.0, pz, tick, scratchPos, surf);
            }
            if (!surf.hasValidGround) continue;

            double heightAboveGround = py - surf.surfaceY;
            // 若炮弹已撞入前方土坡/掩体，立刻终止后续前向卷尘防穿山
            if (heightAboveGround < -0.5) break;

            float factor = computeDownrangeWakeFactor(s, heightAboveGround, isApfsds);
            if (factor <= 0.05f) continue;

            boolean isWater = (surf.kind == VehicleVfxBudgetManager.SurfaceKind.WATER);
            boolean isSnow = (surf.kind == VehicleVfxBudgetManager.SurfaceKind.SNOW_ICE);
            boolean isHardRoad = (surf.kind == VehicleVfxBudgetManager.SurfaceKind.HARD_ROAD);

            // 左右交替微外翻翼角（±0.22），让弹道两侧翻出对称蓬松的贴地涡流扬起路径
            float lateralSign = ((i & 1) == 0 ? 1.0f : -1.0f) * 0.22f;
            float wakeDirX = hx * 0.92f + sideX * lateralSign;
            float wakeDirY = 0.23f;
            float wakeDirZ = hz * 0.92f + sideZ * lateralSign;

            // 越往前方气流锥略宽蓬松，雪地额外放大形成白茫茫雪雾长墙
            float spreadGrowth = 0.88f + 0.42f * (float) (s / 24.0);
            float nodeScale = baseScale * spreadGrowth * (0.65f + 0.45f * factor);
            if (isSnow) nodeScale *= 1.24f;
            if (isHardRoad) nodeScale *= 0.72f;

            float r = isWater ? 0.94f : (isSnow ? 0.93f : surf.dustR);
            float g = isWater ? 0.98f : (isSnow ? 0.96f : surf.dustG);
            float b = isWater ? 1.00f : (isSnow ? 0.99f : surf.dustB);
            float a = isWater ? 1.0f
                    : (isHardRoad ? 0.30f * factor
                    : (isSnow ? Math.min(1.0f, 1.12f * factor) : Math.min(1.0f, surf.dustAlphaScale * factor)));
            double gy = (isWater ? surf.waterSurfaceY : surf.surfaceY) + 0.14;

            long delayMs = (i == 0) ? 0L : Math.round(s * 9.0);
            if (delayMs <= 0L) {
                spawnWakeNode(level, backend, px, gy, pz, wakeDirX, wakeDirY, wakeDirZ, nodeScale, r, g, b, a, isWater);
            } else {
                enqueueWakeNode(nowMs + delayMs, px, gy, pz, wakeDirX, wakeDirY, wakeDirZ, nodeScale, r, g, b, a, isWater);
            }
        }
    }

    private static void enqueueWakeNode(
            long triggerAtMs,
            double x, double y, double z,
            float dirX, float dirY, float dirZ,
            float scale, float r, float g, float b, float a,
            boolean waterMode
    ) {
        PendingWakeNode slot = PENDING_WAKE_POOL[pendingWakeCursor];
        pendingWakeCursor = (pendingWakeCursor + 1) % MAX_PENDING_WAKE_NODES;
        slot.active = true;
        slot.triggerAtMs = triggerAtMs;
        slot.x = x; slot.y = y; slot.z = z;
        slot.dirX = dirX; slot.dirY = dirY; slot.dirZ = dirZ;
        slot.scale = scale;
        slot.r = r; slot.g = g; slot.b = b; slot.a = a;
        slot.waterMode = waterMode;
    }

    private static void drainPendingDownrangeWakes(ClientLevel level, VehicleVfxBackend backend, long nowMs) {
        int spawnedThisTick = 0;
        for (int i = 0; i < MAX_PENDING_WAKE_NODES; i++) {
            PendingWakeNode n = PENDING_WAKE_POOL[i];
            if (!n.active || nowMs < n.triggerAtMs) continue;
            n.active = false;
            if (spawnedThisTick >= 10) continue; // 单 tick 保护帽，杜绝百车齐射卡顿
            spawnWakeNode(level, backend, n.x, n.y, n.z, n.dirX, n.dirY, n.dirZ, n.scale, n.r, n.g, n.b, n.a, n.waterMode);
            spawnedThisTick++;
        }
    }

    private static void spawnWakeNode(
            ClientLevel level,
            VehicleVfxBackend backend,
            double x, double y, double z,
            float dirX, float dirY, float dirZ,
            float scale, float r, float g, float b, float a,
            boolean waterMode
    ) {
        ResourceLocation fx = waterMode ? VFX_DRIVE_WATER_SPLASH : VFX_MUZZLE_DOWNRANGE_WAKE;
        Quaternionf q = rotationFromUpDir(dirX, dirY, dirZ);
        backend.spawn(level, fx, new Vec3(x, y, z), q, scale, r, g, b, a, false);
    }

    private static double distanceSqToCamera(Minecraft mc, Vec3 worldPos) {
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.getMainCamera() == null) return 0.0;
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        double dx = worldPos.x - cam.x;
        double dy = worldPos.y - cam.y;
        double dz = worldPos.z - cam.z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean isTooFar(Minecraft mc, Vec3 worldPos, double maxDistSq) {
        return distanceSqToCamera(mc, worldPos) > maxDistSq;
    }

    private static boolean shouldThrottleSpark(EntityVfxState st) {
        long now = System.nanoTime();
        if (now - st.lastSparkNanos < SPARK_THROTTLE_NANOS) return true;
        st.lastSparkNanos = now;
        return false;
    }

    private static boolean shouldThrottleMg(EntityVfxState st) {
        long now = System.nanoTime();
        if (now - st.lastMgNanos < MG_THROTTLE_NANOS) return true;
        st.lastMgNanos = now;
        return false;
    }

    private static void closeSafe(@Nullable VehicleVfxBackend.Handle h) {
        if (h != null) {
            try { h.close(); } catch (Throwable ignored) {}
        }
    }
}
