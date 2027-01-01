package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.api.*;
import cn.solarmoon.spark_core.physics.vehicle.align.BedrockBoneObbAligner;
import cn.solarmoon.spark_core.physics.vehicle.belt.*;
import cn.solarmoon.spark_core.physics.vehicle.dynamics.GroundDynamicsControl;
import cn.solarmoon.spark_core.physics.vehicle.ramp.*;
import cn.solarmoon.spark_core.physics.vehicle.recoil.BarrelRecoilRecuperator;
import cn.solarmoon.spark_core.physics.vehicle.recoil.DerivedBarrelRecoil;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilFormula;
import cn.solarmoon.spark_core.physics.vehicle.recoil.WeaponRecoilSpec;
import cn.solarmoon.spark_core.physics.vehicle.suspension.SuspensionMode;
import cn.solarmoon.spark_core.physics.vehicle.suspension.WheelSuspensionParams;
import cn.solarmoon.spark_core.physics.vehicle.transmission.GearRatioSpec;
import cn.solarmoon.spark_core.physics.vehicle.transmission.GroundTransmission;
import cn.solarmoon.spark_core.physics.vehicle.transmission.TrackedDriveController;
import cn.solarmoon.spark_core.physics.vehicle.transmission.TrackedDriveOutput;
import cn.solarmoon.spark_core.physics.vehicle.turret.TurretArticulationController;
import cn.solarmoon.spark_core.physics.vehicle.turret.TurretServoCommand;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.api.VehicleModulesConfig;
import io.kaguya.ywzjphys.api.VehiclePhysicsController;
import io.kaguya.ywzjphys.api.VehiclePhysicsModel;
import io.kaguya.ywzjphys.network.ClientCrewAmmoPacket;
import io.kaguya.ywzjphys.network.ClientBrokenTrackPosePacket;
import io.kaguya.ywzjphys.network.ClientTrackedStatePacket;
import io.kaguya.ywzjphys.network.ClientVehicleVfxEventPacket;
import io.kaguya.ywzjphys.network.DebugVehicleBodiesPacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.control.ControlUnit;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.RotatableUnit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 单辆履带式载具在 Rapier 多体世界中的权威控制器（1:1 严格对齐 SBW AnimatedBeltRuntime + TrackedContactDrive + BeltPathTraction）：
 * 1. 质量闭环：遵循 SBW {@code WheelBeltMassFraction = 0.5}，将履带质量合理分摊给负重轮与车体，
 *    将底盘/轮子质量比压低至 ~34:1，按簧上质量严格计算 1.8 Hz 线性弹簧静下沉（0.0767 m）；
 * 2. 高速非对称油气回弹阀与 78% 末端渐进压缩缓冲行直入 Rapier 求解器联立求解，平地静置零开销，
 *    在连续隔行半砖台阶与越坡顶时彻底消除弹簧跳板共振；
 * 3. 双行履带总长耦合（softBeltRow + hardBeltRow）与每侧最多 4 槽求解器内隐式凸棱支撑行（2 mm 接触容差），
 *    彻底替代旧版 25 mm 容差 + 求解器外显式硬踹脉冲；
 * 4. 椭圆各向异性摩擦锥（纵向 μ=2.5，侧向 μ=1.15 / 原地 0.30）+ 单向主动驱动（消除坡脚与隔行台阶前后轮互锁）
 *    + 松油真被动自由滑行（{@code passive = true} + 温和发动机制动）；
 * 5. Post-Solve {@link TrackedBeltPathDrive.PostSolveBeltPathTraction} 回读真实轮地冲量，
 *    更新 {@link TrackedBeltPathDrive.SupportMotion} 实测坡度与剥离俯仰轮速，并以 2×2 交叉耦合施加暴露底段面片与凸棱残余牵引；
 * 6. 服务端步后立即刷新 {@code vehicle.updateOBBs()}，且休眠车保持 20 Hz 轻量保活包，彻底消除客户端起步滞后。
 */
public final class TrackedVehicleController implements VehiclePhysicsController {
    private static final double GRAVITY = 9.80665;
    private static final int LEFT_FRICTION_GROUP = 1;
    private static final int RIGHT_FRICTION_GROUP = 2;
    private static final int LEFT_SOFT_BELT_ROW_KEY = 1;
    private static final int RIGHT_SOFT_BELT_ROW_KEY = 2;
    private static final int LEFT_HARD_BELT_ROW_KEY = 3;
    private static final int RIGHT_HARD_BELT_ROW_KEY = 4;
    private static final int LEFT_CREST_ROW_BASE = 100;
    private static final int RIGHT_CREST_ROW_BASE = 120;
    private static final int DAMPER_ROW_BASE = 200;
    private static final double MAX_TURRET_COM_OFFSET_M = 0.75;
    private static final int MAX_CREST_SLOTS = 4;
    private static final int CREST_ROWS_PER_SLOT = 4;
    private static final double CREST_CONTACT_MARGIN_M = TrackedBeltPathDrive.CREST_CONTACT_MARGIN_M; // 2 mm
    private static final double WHEEL_CENTER_INSET_M = 0.02;
    private static final double BARE_LOOP_RECOMPUTE_EPS_M = 1.5e-4;
    private static final double STEER_LEVER_TIME_S = 0.28;
    private static final double SERVICE_BRAKE_DECEL_MPS2 = 7.5;

    private final ServerLevel level;
    private final SparkPhysicsBackendWorld world;
    private final TrackedVehicle vehicle;
    private final TrackedPhysicsConfig config;
    private final GroundTransmission transmission;
    private final TrackedDriveController.Controller driveController = new TrackedDriveController.Controller();
    private final TrackedBeltPathDrive.ServiceBrake serviceBrake = new TrackedBeltPathDrive.ServiceBrake();
    private final TurretArticulationController turretController;
    private final PhysicalGunStabilizer physicalStabilizer;
    private volatile boolean stabilizerEnabled;
    private boolean stabilizerAnchored = false;
    private double lastAimInputYawRad = Double.NaN;
    private double lastAimInputPitchRad = Double.NaN;
    private boolean stabilizerToggleDirty = false;
    private final TrackedLocalTerrainController localTerrain;

    private final Vec3d hullCenterMc;
    private final Vec3d hullHalfExtentsMc;
    private final double totalMassKg;
    private final double sprungMassKg;
    private final double pitchInertiaKgM2;
    private final double yawInertiaKgM2;
    private final double padThicknessM;
    private final double trackHalfWidthM;
    private final double trackHalfGaugeM;
    private final double maxForwardSpeedMps;
    private final double maxReverseSpeedMps;
    private final double longitudinalFriction;
    private final Transformd spawnTransform;
    private final long treeHandle;

    private final Map<String, Integer> wheelLinkIndexById = new LinkedHashMap<>();
    private final Map<String, TrackedPhysicsConfig.WheelConfig> wheelConfigById = new LinkedHashMap<>();
    private final List<Integer> frontWheelLinks = new ArrayList<>();
    private final List<Integer> rearWheelLinks = new ArrayList<>();
    private final List<Double> wheelContactRadii = new ArrayList<>();
    private final List<Double> wheelBareRadii = new ArrayList<>();
    private final List<Boolean> wheelIsLeft = new ArrayList<>();
    private final List<Integer> fixedRollerLinkIndices = new ArrayList<>();
    private final List<Double> fixedRollerRadii = new ArrayList<>();
    private final List<Double> fixedRollerBareRadii = new ArrayList<>();
    private final List<Boolean> fixedRollerIsLeft = new ArrayList<>();
    private boolean leftWheelsShrunk = false;
    private boolean rightWheelsShrunk = false;
    private @Nullable ServerBrokenTrackPhysicsChain leftBrokenChain = null;
    private @Nullable ServerBrokenTrackPhysicsChain rightBrokenChain = null;
    private final int wheelCount;
    private final double[] wheelUpperLimits;
    private final double[] wheelExtraReboundDamping;
    private final double[] wheelMaxForceN;
    private final boolean[] wheelRigid;
    private final double[] prevWheelJointCoords;
    private final boolean[] damperRowActive;
    private boolean hasPrevWheelCoords = false;

    private final SideBeltRuntime leftBelt;
    private final SideBeltRuntime rightBelt;
    private final int[] linkSideTag; // 0 = unknown, 1 = left, 2 = right
    private final int[] linkRoadOrdinal; // 本侧有序负重轮下标，非负重轮为 -1

    private final LinkPoseState scratchRoot = new LinkPoseState();
    private final LinkPoseState scratchLink = new LinkPoseState();
    private final List<WheelContactData> scratchContacts = new ArrayList<>(64);
    private final float[] cachedWheelOffsets;

    private record PendingRecoil(double impulseNs, Vec3d fireDirHullLocal, boolean drivesBarrelSlide) {}
    private final DerivedBarrelRecoil derivedBarrelRecoil;
    private final BarrelRecoilRecuperator recuperator;
    private final int turretLinkIndex;
    private final int cradleLinkIndex;
    private final double turretServoStiffness;
    private final double turretServoDamping;
    private final double turretServoMaxTorque;
    private final double cradleServoStiffness;
    private final double cradleServoDamping;
    private final double cradleServoMaxTorque;
    private final ConcurrentLinkedQueue<PendingRecoil> pendingRecoils = new ConcurrentLinkedQueue<>();

    private final VehicleEngineState engineState;
    private final VehicleModuleHealth moduleHealth;
    private volatile boolean syncingEngineEntityFlag = false;
    private double measuredCommanderYawRad = 0.0;
    private double measuredCommanderPitchRad = 0.0;
    private int damageParticleCounter = 0;

    private double leftTrackTravelM = 0.0;
    private double rightTrackTravelM = 0.0;
    private double lastLeftSpeedMps = 0.0;
    private double lastRightSpeedMps = 0.0;
    private double measuredTurretYawRad = 0.0;
    private double measuredBarrelPitchRad = 0.0;
    private double airborneSeconds = 0.0;
    private double externalImpulseCooldownS = 0.0;
    private double lastDriveInput = 0.0;
    private int lastPivotDirection = 0;
    private int lastGroundedCount = 0;
    private int lastWheelGroundedMask = 0;
    private boolean terrainReadyThisTick = false;
    private boolean everHadTerrain = false;
    private boolean loggedFirstDriveInput = false;
    private boolean driveWasPowered = false;
    private boolean stepHadSlopedContact = false;
    private double wallBlockedTimerS = 0.0;
    private int wallBlockedDirSign = 0;
    private boolean lastSubstepSlept = false;
    private boolean fastSleepingThisTick = false;
    private boolean hasSampledWheelOffsets = false;
    private volatile boolean wakeRequested = false;
    private float lastSyncedYwzjEngineSpeed = Float.NaN;
    private boolean destroyed = false;
    private float[] lastLeftCrestsPacked = new float[0];
    private float[] lastRightCrestsPacked = new float[0];

    // 100+ 载具休眠同步降频缓存（休眠稳态时 2 Hz 错峰保活，状态脏或有乘客时当 tick 0 ms 立即满频 20 Hz 唤醒）
    public static final long SLEEP_KEEPALIVE_INTERVAL_TICKS = 10L;
    public static final long DEEP_SLEEP_PROBE_INTERVAL_TICKS = 8L;
    private boolean hasSyncedState = false;
    private double lastSyncedX = Double.NaN, lastSyncedY = Double.NaN, lastSyncedZ = Double.NaN;
    private float lastSyncedTurretYaw = Float.NaN, lastSyncedBarrelPitch = Float.NaN;
    private float lastSyncedCmdYaw = Float.NaN, lastSyncedCmdPitch = Float.NaN;
    private float lastSyncedHullHp = Float.NaN, lastSyncedRecoilM = Float.NaN;
    private byte lastSyncedEngineState = -1, lastSyncedFlags = 0;
    private int lastSyncedModuleHash = 0;

    /** 纯静态服务端百车深度休眠门控判据（供运行时与 JUnit 单元测试同源验证）。 */
    public static boolean canUseFastSleepTick(
            boolean lastSubstepSlept,
            boolean everHadTerrain,
            boolean wakeRequested,
            boolean hasPassengers,
            boolean hasActiveRecoil,
            boolean engineTransitioning,
            boolean cookingOff,
            boolean hasBrokenChain,
            boolean stabilizerToggleDirty,
            double externalImpulseCooldownS,
            long serverTick,
            int entityId
    ) {
        if (!lastSubstepSlept || !everHadTerrain || wakeRequested || hasPassengers
                || hasActiveRecoil || engineTransitioning || cookingOff
                || hasBrokenChain || stabilizerToggleDirty || externalImpulseCooldownS > 0.0) {
            return false;
        }
        return Math.floorMod(serverTick + entityId, DEEP_SLEEP_PROBE_INTERVAL_TICKS) != 0L;
    }

    /** 主动标记本车需在下一物理 tick 立即唤醒（受击、开火、开关引擎、切换稳定器或被碰撞时调用）。 */
    public void requestPhysicsWake() {
        this.wakeRequested = true;
        this.fastSleepingThisTick = false;
        this.lastSubstepSlept = false;
    }

    /**
     * 每 20 Hz 服务端 tick 开头判定本车是否处于“深度休眠零空转模式”：
     * 满足全部安全条件时，本 tick 跳过地形准备、3 次子步 JNI 轮询与部件查表。
     *
     * @return {@code true} 表示本车处于深度休眠（可跳过常规地形采样与子步）；{@code false} 表示本车本 tick 活跃。
     */
    public boolean beginServerTick(long serverTick) {
        boolean hasPassengers = !vehicle.getPassengers().isEmpty();
        boolean hasActiveRecoil = !pendingRecoils.isEmpty() || recuperator.isActive();
        boolean engineTransitioning = engineState.isStarting()
                || engineState.getState() == VehicleEngineState.STATE_STOPPING;
        boolean hasBrokenChain = leftBrokenChain != null || rightBrokenChain != null;
        boolean hullHpChanged = hasSyncedState && Math.abs(vehicle.getHealth() - lastSyncedHullHp) > 1.0e-3f;

        boolean fastSleep = hasSampledWheelOffsets && !hullHpChanged && canUseFastSleepTick(
                lastSubstepSlept,
                everHadTerrain,
                wakeRequested,
                hasPassengers,
                hasActiveRecoil,
                engineTransitioning,
                moduleHealth.isCookingOff(),
                hasBrokenChain,
                stabilizerToggleDirty,
                externalImpulseCooldownS,
                serverTick,
                vehicle.getId()
        );
        this.wakeRequested = false;
        this.fastSleepingThisTick = fastSleep;
        return fastSleep;
    }

    public boolean isFastSleepingThisTick() {
        return fastSleepingThisTick;
    }

    /**
     * 当同维度存在其他活跃移动车辆时，对深度休眠车仅做 1 次极轻 JNI 读根状态检查：
     * 若已被碰撞唤醒，当 tick 0 ms 立即切回活跃态参与 60 Hz 求解；否则保持深度休眠省掉后 2 个子步与地形重建。
     */
    public boolean checkExternalCollisionWakeup() {
        if (!fastSleepingThisTick) return false;
        if (world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined() && !scratchRoot.isSleeping()) {
            this.fastSleepingThisTick = false;
            this.lastSubstepSlept = false;
            return true;
        }
        return false;
    }

    /** 纯静态服务端休眠发包策略判据（供运行时与 JUnit 单元测试同源验证）。 */
    public static boolean shouldSendStatePacketThisTick(
            boolean slept,
            boolean stateDirty,
            boolean hasPassengers,
            long serverTick,
            int entityId
    ) {
        if (!slept || stateDirty || hasPassengers) {
            return true;
        }
        return Math.floorMod(serverTick + entityId, SLEEP_KEEPALIVE_INTERVAL_TICKS) == 0L;
    }

    // 本子步暂存状态，供 postSubstep 1:1 执行 Post-Solve BeltPathTraction 与 SupportMotion 采样
    private boolean stepActiveDrive = false;
    private boolean stepOverturned = false;
    private Vec3d stepHullPos = Vec3d.Companion.getZERO();
    private Quatd stepHullRot = Quatd.Companion.getIDENTITY();
    private Vec3d stepHullAxle = Vec3d.Companion.getUNIT_X();
    private Vec3d stepHullUp = Vec3d.Companion.getUNIT_Y();
    private Vec3d stepHullForward = Vec3d.Companion.getUNIT_Z();
    private double stepLeftTargetMps = 0.0;
    private double stepRightTargetMps = 0.0;
    private double stepLeftBudgetNs = 0.0;
    private double stepRightBudgetNs = 0.0;
    private double stepLateralMu = TrackedBeltPathDrive.LATERAL_GROUSER_FRICTION;
    private double stepMaxDeltaMps = Double.POSITIVE_INFINITY;

    private static final class SideBeltRuntime {
        final int softRowKey;
        final int hardRowKey;
        final int crestRowBase;
        final double planeXMc;
        final int[] roadLinkIndices; // 按 Z 从前到后排序
        final int frontGuideLink;    // 若无固定导轮则为 roadLinkIndices[0]
        final int rearGuideLink;     // 若无固定导轮则为 roadLinkIndices[last]
        final double[] droops;
        final double[] cachedBareDroops;
        final BeltLoopSpec loopSpec;
        final BeltSurfaceContacts surfaceProbe = new BeltSurfaceContacts();
        final TrackedBeltPathDrive.SupportMotion supportMotion = new TrackedBeltPathDrive.SupportMotion();
        @Nullable BeltTautLoop cachedBareLoop = null;
        boolean softRowActive = false;
        boolean hardRowActive = false;
        final boolean[] crestRowActive = new boolean[MAX_CREST_SLOTS * CREST_ROWS_PER_SLOT];

        // 本子步暴露面片与凸棱点缓存，供 postSubstep 执行残余抓地路径助推
        List<BeltSurfaceContact> stepSurfaceContacts = List.of();
        final List<Vec3d> stepCrestPoints = new ArrayList<>(MAX_CREST_SLOTS);
        final List<Vec3d> stepCrestNormals = new ArrayList<>(MAX_CREST_SLOTS);

        SideBeltRuntime(
                int softRowKey,
                int hardRowKey,
                int crestRowBase,
                double planeXMc,
                int[] roadLinkIndices,
                int frontGuideLink,
                int rearGuideLink,
                BeltLoopSpec loopSpec
        ) {
            this.softRowKey = softRowKey;
            this.hardRowKey = hardRowKey;
            this.crestRowBase = crestRowBase;
            this.planeXMc = planeXMc;
            this.roadLinkIndices = roadLinkIndices;
            this.frontGuideLink = frontGuideLink;
            this.rearGuideLink = rearGuideLink;
            this.droops = new double[roadLinkIndices.length];
            this.cachedBareDroops = new double[roadLinkIndices.length];
            Arrays.fill(this.cachedBareDroops, Double.NaN);
            this.loopSpec = loopSpec;
        }

        BeltTautLoop resolveBareLoop() {
            boolean dirty = cachedBareLoop == null;
            if (!dirty) {
                for (int i = 0; i < droops.length; i++) {
                    if (Math.abs(droops[i] - cachedBareDroops[i]) > BARE_LOOP_RECOMPUTE_EPS_M) {
                        dirty = true;
                        break;
                    }
                }
            }
            if (dirty) {
                System.arraycopy(droops, 0, cachedBareDroops, 0, droops.length);
                cachedBareLoop = BeltLoopSolver.taut(loopSpec, droops, BeltObstacles.NONE);
            }
            return cachedBareLoop;
        }
    }

    public TrackedVehicleController(
            ServerLevel level,
            SparkPhysicsBackendWorld world,
            TrackedVehicle vehicle,
            TrackedPhysicsConfig config,
            TrackedTerrainTilePool pool
    ) {
        this.level = level;
        this.world = world;
        this.vehicle = vehicle;
        this.config = config;
        this.transmission = new GroundTransmission(config.transmission());
        this.turretController = new TurretArticulationController(config.turret().servoConfig());
        this.stabilizerEnabled = config.turret().servoConfig().getStabilizerEnabled();
        RotatableUnit<?> initTurretPart = findTurretPart();
        double ywzjPitchMinDeg = initTurretPart != null
                ? initTurretPart.xRotMin
                : -Math.toDegrees(Math.abs(config.turret().servoConfig().getPitchMaxRad()));
        double ywzjPitchMaxDeg = initTurretPart != null
                ? initTurretPart.xRotMax
                : Math.toDegrees(Math.abs(config.turret().servoConfig().getPitchMinRad()));
        this.physicalStabilizer = new PhysicalGunStabilizer(
                config.turret().servoConfig(),
                ywzjPitchMinDeg,
                ywzjPitchMaxDeg
        );

        this.padThicknessM = Math.max(0.02, config.trackBelt().padThicknessM());
        this.trackHalfWidthM = Math.max(0.18, config.trackBelt().trackHalfWidthM());
        this.maxForwardSpeedMps = resolveTopSpeedMps(config.transmission().getForwardGears(), 70.0);
        this.maxReverseSpeedMps = resolveTopSpeedMps(config.transmission().getReverseGears(), 24.0);
        this.longitudinalFriction = config.longitudinalFriction();

        TrackedPhysicsConfig.ChassisConfig ch = config.chassis();
        Vec3d[] clampedHull = computeWheelBoundedHullObb(ch, config);
        this.hullCenterMc = clampedHull[0];
        this.hullHalfExtentsMc = clampedHull[1];
        this.pitchInertiaKgM2 = Math.max(8000.0, ch.inertiaDiag().getX());
        this.yawInertiaKgM2 = Math.max(8000.0, ch.inertiaDiag().getY());

        // 1:1 SBW 质量闭环（AnimatedBeltRuntime.kt + GunMountAssembly.kt）：
        // 总重 = 底盘刚体 + 固定导轮 + (炮塔 + 炮架 + 炮管滑轨 + 车尾配平) + (负重轮本体 + 履带分摊给负重轮的 50%)；
        // 簧上质量 = 底盘刚体 + 固定导轮 + 完整炮塔武器系统，负重轮自身为非簧上质量，严禁混入静下沉计算！
        int leftRoadCount = 0;
        int rightRoadCount = 0;
        for (TrackedPhysicsConfig.WheelConfig wc : config.wheels()) {
            if (wc.leftSide()) leftRoadCount++; else rightRoadCount++;
        }
        int fixedCount = config.trackBelt().leftFixedRollers().size() + config.trackBelt().rightFixedRollers().size();
        double beltFraction = ch.wheelBeltMassFraction();
        double perLeftRoadExtraKg = leftRoadCount > 0 ? (ch.beltRunMassKg() * beltFraction) / leftRoadCount : 0.0;
        double perRightRoadExtraKg = rightRoadCount > 0 ? (ch.beltRunMassKg() * beltFraction) / rightRoadCount : 0.0;
        double fixedGuideMassKg = Math.max(120.0, ch.fixedRollerMassKg());
        double totalRoadWheelMassKg = leftRoadCount * (ch.wheelMassKg() + perLeftRoadExtraKg)
                + rightRoadCount * (ch.wheelMassKg() + perRightRoadExtraKg);
        double totalFixedGuideMassKg = fixedCount * fixedGuideMassKg;

        // 预先推导 SBW 炮塔 + 炮架 + 炮管滑轨质量与水平配平，保持整车总质量与簧上静下沉 100% 闭环
        TrackedPhysicsConfig.TurretConfig tc = config.turret();
        this.derivedBarrelRecoil = tc.barrelRecoil().derive(ch.massKg());
        this.recuperator = new BarrelRecoilRecuperator(derivedBarrelRecoil);
        double recoilMassKg = Math.max(200.0, this.derivedBarrelRecoil.getRecoilMassKg());
        double cradleMassKg = Math.max(250.0, Math.min(1200.0, Math.max(tc.barrelMassKg() - recoilMassKg, tc.barrelMassKg() * 0.25)));
        double turretMassKg = Math.max(1500.0, Math.min(ch.massKg() * 0.28, tc.turretMassKg()));
        double gunTotalMassKg = cradleMassKg + recoilMassKg;

        Vec3d turretPivotMc = toMcLocal(tc.turretPivot());
        Vec3d barrelPivotMc = toMcLocal(tc.barrelPivot());
        Vec3d turretPivotFromHull = turretPivotMc.minus(hullCenterMc);
        Vec3d trunnionFromTurret = barrelPivotMc.minus(turretPivotMc);

        // SBW GunMountAssembly.kt L111-123：配平炮塔质心抵消耳轴前悬偏心，确保炮塔转 0/90/180° 时整车水平重心零偏移
        Vec3d rawTurretComOffset = new Vec3d(
                -gunTotalMassKg * trunnionFromTurret.getX() / turretMassKg,
                0.0,
                -gunTotalMassKg * trunnionFromTurret.getZ() / turretMassKg
        );
        double offsetNorm = Math.hypot(rawTurretComOffset.getX(), rawTurretComOffset.getZ());
        Vec3d turretComOffset = offsetNorm > MAX_TURRET_COM_OFFSET_M
                ? rawTurretComOffset.times(MAX_TURRET_COM_OFFSET_M / offsetNorm)
                : rawTurretComOffset;

        // SBW GunMountAssembly.kt L211-236：0-DOF 固定动力舱配重块抵消炮塔座圈相对底盘质心的剩余水平静力矩
        Vec3d turretWorldFromHull = turretPivotFromHull.plus(turretComOffset);
        Vec3d gunWorldFromHull = turretPivotFromHull.plus(trunnionFromTurret);
        double momentX = turretMassKg * turretWorldFromHull.getX() + gunTotalMassKg * gunWorldFromHull.getX();
        double momentZ = turretMassKg * turretWorldFromHull.getZ() + gunTotalMassKg * gunWorldFromHull.getZ();
        double momentMag = Math.hypot(momentX, momentZ);
        double preBalanceChassisMass = Math.max(ch.massKg() * 0.32,
                ch.massKg() - totalRoadWheelMassKg - totalFixedGuideMassKg - turretMassKg - gunTotalMassKg);
        double hullBalanceMassKg = 0.0;
        Vec3d hullBalancePos = Vec3d.Companion.getZERO();
        if (momentMag > 10.0 && preBalanceChassisMass > 1000.0) {
            hullBalanceMassKg = Math.max(preBalanceChassisMass * 0.08,
                    Math.min(preBalanceChassisMass * 0.30, momentMag / 2.0));
            hullBalancePos = new Vec3d(-momentX / hullBalanceMassKg, 0.0, -momentZ / hullBalanceMassKg);
        }

        double gunAssemblyMassKg = turretMassKg + gunTotalMassKg + hullBalanceMassKg;
        double hullBodyMassKg = Math.max(ch.massKg() * 0.25,
                ch.massKg() - totalRoadWheelMassKg - totalFixedGuideMassKg - gunAssemblyMassKg);
        this.sprungMassKg = hullBodyMassKg + totalFixedGuideMassKg + gunAssemblyMassKg;
        this.totalMassKg = this.sprungMassKg + totalRoadWheelMassKg;

        // 仅对簧上质量计算 1.8 Hz 精确静下沉（SBW 约 0.0767 m）
        double sumSuspensionStiffness = 0.0;
        for (TrackedPhysicsConfig.WheelConfig wc : config.wheels()) {
            if (wc.suspensionMode() != SuspensionMode.RIGID) {
                sumSuspensionStiffness += Math.max(1.0, wc.suspensionParams().getStiffnessNm());
            }
        }
        double staticSagM = sumSuspensionStiffness > 1.0
                ? Math.max(0.0, Math.min(0.14, (this.sprungMassKg * GRAVITY) / sumSuspensionStiffness))
                : 0.0;

        List<MultiBodyLinkSpec> links = new ArrayList<>();
        List<WheelAnchorInfo> leftRoadInfos = new ArrayList<>();
        List<WheelAnchorInfo> rightRoadInfos = new ArrayList<>();

        double minWheelZ = Double.POSITIVE_INFINITY;
        double maxWheelZ = Double.NEGATIVE_INFINITY;
        for (TrackedPhysicsConfig.WheelConfig wc : config.wheels()) {
            minWheelZ = Math.min(minWheelZ, wc.center().getZ());
            maxWheelZ = Math.max(maxWheelZ, wc.center().getZ());
        }
        double midWheelZ = 0.5 * (minWheelZ + maxWheelZ);

        int nWheels = config.wheels().size();
        this.wheelUpperLimits = new double[nWheels];
        this.wheelExtraReboundDamping = new double[nWheels];
        this.wheelMaxForceN = new double[nWheels];
        this.wheelRigid = new boolean[nWheels];
        this.prevWheelJointCoords = new double[nWheels];
        this.damperRowActive = new boolean[nWheels];
        this.cachedWheelOffsets = new float[nWheels];

        for (TrackedPhysicsConfig.WheelConfig wc : config.wheels()) {
            int idx = links.size();
            wheelLinkIndexById.put(wc.id(), idx);
            wheelConfigById.put(wc.id(), wc);
            if (wc.center().getZ() >= midWheelZ) frontWheelLinks.add(idx); else rearWheelLinks.add(idx);

            WheelSuspensionParams sp = wc.suspensionParams();
            boolean rigid = wc.suspensionMode() == SuspensionMode.RIGID;
            double contactRadius = Math.max(0.18, sp.getWheelRadiusM());
            double bareRadius = Math.max(0.15, Math.min(contactRadius, wc.radius()));
            wheelContactRadii.add(contactRadius);
            wheelBareRadii.add(bareRadius);
            wheelIsLeft.add(wc.leftSide());
            Vec3d wheelCenterMc = toMcLocal(wc.center());

            WheelAnchorInfo info = new WheelAnchorInfo(idx, wheelCenterMc, contactRadius);
            if (wc.leftSide()) leftRoadInfos.add(info); else rightRoadInfos.add(info);

            // 1:1 对齐 SBW AnimatedBeltRuntime L699-706：
            // 绑定姿态 q = 0 为正常静载高度，空载平衡点在 restPos = -staticSagM（约 -0.0767 m）；
            // 行程下限 -TravelDown（-0.24 m），上限 +TravelUp（+0.18 m），彻底移除旧版错误减去 staticSagM。
            double restPos = rigid ? 0.0 : (sp.getRestPositionM() - staticSagM);
            double lowerLim = rigid ? 0.0 : -Math.max(0.12, Math.abs(sp.getLowerLimitM()));
            double upperLim = rigid ? 0.0 : Math.max(0.14, sp.getUpperLimitM());
            double roadMassKg = ch.wheelMassKg() + (wc.leftSide() ? perLeftRoadExtraKg : perRightRoadExtraKg);

            this.wheelUpperLimits[idx] = upperLim;
            this.wheelExtraReboundDamping[idx] = rigid ? 0.0 : Math.max(0.0, wc.extraReboundDampingNsPerM());
            this.wheelMaxForceN[idx] = rigid ? 0.0 : Math.max(50_000.0, sp.getMaxForceN());
            this.wheelRigid[idx] = rigid;

            links.add(new MultiBodyLinkSpec(
                    wc.id(),
                    -1,
                    rigid ? MultiBodyJointKind.FIXED : MultiBodyJointKind.PRISMATIC,
                    wheelCenterMc.minus(hullCenterMc),
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getUNIT_Y(),
                    roadMassKg,
                    null,
                    new SparkShape.CylinderX(contactRadius, trackHalfWidthM),
                    this.longitudinalFriction,
                    0.0,
                    lowerLim,
                    upperLim,
                    rigid ? 0.0 : sp.getStiffnessNm(),
                    rigid ? 0.0 : sp.getDampingNsPerM(),
                    restPos,
                    rigid ? 0.0 : sp.getMaxForceN(),
                    20.0,
                    0x0002,
                    0xFFFD,
                    wc.leftSide() ? LEFT_FRICTION_GROUP : RIGHT_FRICTION_GROUP,
                    true
            ));
        }
        this.wheelCount = links.size();

        int[] leftGuideLinks = addFixedDriveRollers(links, hullCenterMc, config.trackBelt().leftFixedRollers(), LEFT_FRICTION_GROUP, fixedGuideMassKg);
        int[] rightGuideLinks = addFixedDriveRollers(links, hullCenterMc, config.trackBelt().rightFixedRollers(), RIGHT_FRICTION_GROUP, fixedGuideMassKg);

        // 炮管和摇架的质心都在耳轴。合并到同一俯仰刚体，保留质量与转动惯量。
        // 相对行程由 SparkCore 驻退复进器积分，不能再给炮管一个会随重力滑动的自由关节。
        Vec3d turretInertia = boxInertiaDiag(turretMassKg, tc.turretHalfExtents());
        Vec3d cradleHalfExtents = new Vec3d(0.32, 0.32, 0.42);
        Vec3d cradleInertia = boxInertiaDiag(cradleMassKg, cradleHalfExtents);
        Vec3d barrelInertia = boxInertiaDiag(recoilMassKg, tc.barrelHalfExtents());

        this.turretLinkIndex = links.size();
        links.add(new MultiBodyLinkSpec(
                "sbw_turret",
                -1,
                MultiBodyJointKind.REVOLUTE,
                turretPivotFromHull,
                turretComOffset.times(-1.0),
                Vec3d.Companion.getUNIT_Y(),
                turretMassKg,
                turretInertia,
                new SparkShape.Box(tc.turretHalfExtents()),
                0.0,
                0.0,
                Double.NEGATIVE_INFINITY,
                Double.POSITIVE_INFINITY,
                0.0, 0.0, 0.0, 0.0,
                0.0,
                0,
                0,
                0,
                false
        ));

        this.cradleLinkIndex = links.size();
        double pitchMinRad = tc.servoConfig().getPitchMinRad();
        double pitchMaxRad = tc.servoConfig().getPitchMaxRad();
        links.add(new MultiBodyLinkSpec(
                "sbw_barrel_cradle",
                this.turretLinkIndex,
                MultiBodyJointKind.REVOLUTE,
                trunnionFromTurret.minus(turretComOffset),
                Vec3d.Companion.getZERO(),
                Vec3d.Companion.getUNIT_X(),
                gunTotalMassKg,
                cradleInertia.plus(barrelInertia),
                new SparkShape.Box(cradleHalfExtents),
                0.0,
                0.0,
                -Math.max(0.25, Math.abs(pitchMaxRad) + 0.15),
                Math.max(0.25, Math.abs(pitchMinRad) + 0.15),
                0.0, 0.0, 0.0, 0.0,
                0.0,
                0,
                0,
                0,
                false
        ));

        if (hullBalanceMassKg > 1.0) {
            Vec3d balHe = new Vec3d(0.7, 0.45, 0.7);
            links.add(new MultiBodyLinkSpec(
                    "sbw_hull_balance",
                    -1,
                    MultiBodyJointKind.FIXED,
                    hullBalancePos,
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getUNIT_Y(),
                    hullBalanceMassKg,
                    boxInertiaDiag(hullBalanceMassKg, balHe),
                    new SparkShape.Box(balHe),
                    0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    0, 0, 0, false
            ));
        }

        // 计算稳健过阻尼伺服增益（5 Hz, ζ=1.25）：
        // 实车炮塔方向机最大扭矩在 40~150 kN·m 级，上限稳健控制在 650 kN·m 以内，
        // 既可稳稳托住 125mm 主炮偏心开火后坐力矩，又彻底杜绝任何角误差以数百万 N·m 核弹扭矩扯动重坦车体抽搐！
        double trunnionHorizSq = trunnionFromTurret.getX() * trunnionFromTurret.getX()
                + trunnionFromTurret.getZ() * trunnionFromTurret.getZ();
        double yawEffInertia = turretInertia.getY()
                + turretMassKg * (turretComOffset.getX() * turretComOffset.getX() + turretComOffset.getZ() * turretComOffset.getZ())
                + cradleInertia.getY() + barrelInertia.getY() + gunTotalMassKg * trunnionHorizSq;
        double pitchEffInertia = cradleInertia.getX() + barrelInertia.getX();
        double omegaServo = 2.0 * Math.PI * 5.0;
        this.turretServoStiffness = yawEffInertia * omegaServo * omegaServo;
        this.turretServoDamping = 2.0 * 1.25 * yawEffInertia * omegaServo;
        this.turretServoMaxTorque = Math.min(650_000.0, Math.max(180_000.0, yawEffInertia * 12.0));
        this.cradleServoStiffness = pitchEffInertia * omegaServo * omegaServo;
        this.cradleServoDamping = 2.0 * 1.25 * pitchEffInertia * omegaServo;
        this.cradleServoMaxTorque = Math.min(280_000.0, Math.max(120_000.0, pitchEffInertia * 24.0));

        // 初始化通用引擎状态机与数据驱动模块化载具血量（并自动加载可能先到达的 NBT 存档）
        this.engineState = new VehicleEngineState(vehicle.isEngineOn());
        VehicleModulesConfig modulesCfg = config.modules();
        float maxHp = vehicle.getMaxHealth() > 100.0f ? vehicle.getMaxHealth() : modulesCfg.hullMaxHp();
        this.moduleHealth = new VehicleModuleHealth(modulesCfg, maxHp);
        CompoundTag stashedNbt = ServerPhysicsWorldManager.INSTANCE.consumePendingModuleNbt(vehicle.getUUID());
        if (stashedNbt != null) {
            this.moduleHealth.loadNbt(stashedNbt);
        } else {
            this.moduleHealth.syncHullHealthFromEntity(vehicle.getHealth(), maxHp);
        }

        Vec3 pos = vehicle.position();
        Quatd initRot = Quatd.Companion.fromAxisAngle(Vec3d.Companion.getUNIT_Y(), Math.toRadians(-vehicle.getYRot()));
        Vec3d spawnOrigin = fromYwzjEntityPos(new Vec3d(pos.x, pos.y, pos.z), initRot, vehicle.centerOffset);

        SparkShape baseShape = new SparkShape.Box(hullHalfExtentsMc);
        Vec3d spawnComWorld = spawnOrigin.plus(initRot.rotate(hullCenterMc)).plus(new Vec3d(0.0, 0.02, 0.0));
        this.spawnTransform = new Transformd(spawnComWorld, initRot);
        MultiBodySpec spec = new MultiBodySpec(
                config.vehicleId().toString(),
                this.spawnTransform,
                hullBodyMassKg,
                ch.inertiaDiag(),
                baseShape,
                0.05,
                0.0,
                ch.linearDamping(),
                ch.angularDamping(),
                false,
                links
        );
        this.treeHandle = world.createMultiBody(spec);

        this.leftBelt = buildSideBeltRuntime(
                LEFT_SOFT_BELT_ROW_KEY, LEFT_HARD_BELT_ROW_KEY, LEFT_CREST_ROW_BASE,
                leftRoadInfos, config.trackBelt().leftFixedRollers(), config.trackBelt().leftSupportRollers(),
                leftGuideLinks
        );
        this.rightBelt = buildSideBeltRuntime(
                RIGHT_SOFT_BELT_ROW_KEY, RIGHT_HARD_BELT_ROW_KEY, RIGHT_CREST_ROW_BASE,
                rightRoadInfos, config.trackBelt().rightFixedRollers(), config.trackBelt().rightSupportRollers(),
                rightGuideLinks
        );

        int totalLinks = links.size();
        this.linkSideTag = new int[totalLinks];
        this.linkRoadOrdinal = new int[totalLinks];
        Arrays.fill(this.linkRoadOrdinal, -1);
        // 1:1 对齐 SBW BeltPathTraction（N+2 槽位：0=前导轮, 1..N=有序负重轮, N+1=后导轮），
        // 彻底修复前/后导轮载荷丢失、span=0 错位与最后两跨静默丢弃！
        if (leftBelt != null) {
            int nL = leftBelt.roadLinkIndices.length;
            for (int i = 0; i < nL; i++) {
                int idx = leftBelt.roadLinkIndices[i];
                this.linkSideTag[idx] = 1;
                this.linkRoadOrdinal[idx] = i + 1;
            }
            if (leftGuideLinks[0] >= 0) {
                this.linkSideTag[leftGuideLinks[0]] = 1;
                this.linkRoadOrdinal[leftGuideLinks[0]] = 0;
                this.frontWheelLinks.add(leftGuideLinks[0]);
            }
            if (leftGuideLinks[1] >= 0) {
                this.linkSideTag[leftGuideLinks[1]] = 1;
                this.linkRoadOrdinal[leftGuideLinks[1]] = nL + 1;
                this.rearWheelLinks.add(leftGuideLinks[1]);
            }
        }
        if (rightBelt != null) {
            int nR = rightBelt.roadLinkIndices.length;
            for (int i = 0; i < nR; i++) {
                int idx = rightBelt.roadLinkIndices[i];
                this.linkSideTag[idx] = 2;
                this.linkRoadOrdinal[idx] = i + 1;
            }
            if (rightGuideLinks[0] >= 0) {
                this.linkSideTag[rightGuideLinks[0]] = 2;
                this.linkRoadOrdinal[rightGuideLinks[0]] = 0;
                this.frontWheelLinks.add(rightGuideLinks[0]);
            }
            if (rightGuideLinks[1] >= 0) {
                this.linkSideTag[rightGuideLinks[1]] = 2;
                this.linkRoadOrdinal[rightGuideLinks[1]] = nR + 1;
                this.rearWheelLinks.add(rightGuideLinks[1]);
            }
        }

        double computedHalfGauge = (leftBelt != null && rightBelt != null)
                ? 0.5 * Math.abs(leftBelt.planeXMc - rightBelt.planeXMc)
                : 1.40;
        this.trackHalfGaugeM = Math.max(0.6, computedHalfGauge);

        this.localTerrain = new TrackedLocalTerrainController(
                level,
                config.vehicleId().toString(),
                config.terrainEnvelope(),
                pool,
                this.treeHandle,
                config.terrain()
        );
        this.localTerrain.prepare(spawnComWorld, initRot, Vec3d.Companion.getZERO(), 0.0, 0);
        this.localTerrain.maintainTerrainRequest();
        this.localTerrain.samplePublishedTerrain(level, true);
    }

    private static double resolveTopSpeedMps(List<GearRatioSpec> gears, double fallbackKmh) {
        double maxKmh = 0.0;
        if (gears != null) {
            for (GearRatioSpec g : gears) {
                maxKmh = Math.max(maxKmh, g.getMaxSpeedKmh());
            }
        }
        return (maxKmh > 0.5 ? maxKmh : fallbackKmh) / 3.6;
    }

    private record WheelAnchorInfo(int linkIndex, Vec3d centerMc, double wheelRadiusM) {}

    /** 供服务端物理树与客户端 F6 同源调试共享的车体 OBB 裁剪规则，保证 0 mm 完全同构。 */
    public static Vec3d[] computeWheelBoundedHullObb(
            TrackedPhysicsConfig.ChassisConfig ch,
            TrackedPhysicsConfig config
    ) {
        double minLeftX = Double.POSITIVE_INFINITY;
        double maxRightX = Double.NEGATIVE_INFINITY;
        double minGuideZ = Double.POSITIVE_INFINITY;
        double maxGuideZ = Double.NEGATIVE_INFINITY;
        double minRoadCenterY = Double.POSITIVE_INFINITY;

        for (TrackedPhysicsConfig.FixedRollerConfig r : config.trackBelt().leftFixedRollers()) {
            Vec3d p = toMcLocal(r.center());
            minLeftX = Math.min(minLeftX, p.getX());
            minGuideZ = Math.min(minGuideZ, p.getZ());
            maxGuideZ = Math.max(maxGuideZ, p.getZ());
        }
        for (TrackedPhysicsConfig.FixedRollerConfig r : config.trackBelt().rightFixedRollers()) {
            Vec3d p = toMcLocal(r.center());
            maxRightX = Math.max(maxRightX, p.getX());
            minGuideZ = Math.min(minGuideZ, p.getZ());
            maxGuideZ = Math.max(maxGuideZ, p.getZ());
        }
        for (TrackedPhysicsConfig.WheelConfig w : config.wheels()) {
            Vec3d p = toMcLocal(w.center());
            minRoadCenterY = Math.min(minRoadCenterY, p.getY());
            if (w.leftSide()) {
                minLeftX = Math.min(minLeftX, p.getX());
            } else {
                maxRightX = Math.max(maxRightX, p.getX());
            }
            if (!Double.isFinite(minGuideZ)) {
                minGuideZ = p.getZ();
                maxGuideZ = p.getZ();
            }
        }

        Vec3d authoredCenter = toMcLocal(ch.comOffset());
        Vec3d authoredHe = ch.halfExtents();
        double xMin = authoredCenter.getX() - authoredHe.getX();
        double xMax = authoredCenter.getX() + authoredHe.getX();
        double yMin = authoredCenter.getY() - authoredHe.getY();
        double yMax = authoredCenter.getY() + authoredHe.getY();
        double zMin = authoredCenter.getZ() - authoredHe.getZ();
        double zMax = authoredCenter.getZ() + authoredHe.getZ();

        if (Double.isFinite(minLeftX) && Double.isFinite(maxRightX) && minLeftX > maxRightX + 0.4) {
            xMin = Math.max(xMin, maxRightX + WHEEL_CENTER_INSET_M);
            xMax = Math.min(xMax, minLeftX - WHEEL_CENTER_INSET_M);
        }
        if (Double.isFinite(minGuideZ) && Double.isFinite(maxGuideZ) && maxGuideZ > minGuideZ + 0.5) {
            zMin = Math.max(zMin, minGuideZ + WHEEL_CENTER_INSET_M);
            zMax = Math.min(zMax, maxGuideZ - WHEEL_CENTER_INSET_M);
        }
        if (Double.isFinite(minRoadCenterY)) {
            // 抬高车腹离地净空（空载 >= minRoadCenterY + 0.19 ≈ 0.62 m，静沉后 >= 0.54 m > 0.50 m 半砖），
            // 彻底杜绝 43t 车体底盘 OBB 直接硬磕 0.5 m 半砖与坡脚引发弹跳！
            yMin = Math.max(yMin, minRoadCenterY + 0.19);
            if (yMax < yMin + 0.50) {
                yMax = yMin + 0.90;
            }
        }

        Vec3d clampedCenter = new Vec3d(0.5 * (xMin + xMax), 0.5 * (yMin + yMax), 0.5 * (zMin + zMax));
        Vec3d clampedHe = new Vec3d(
                Math.max(0.45, 0.5 * (xMax - xMin)),
                Math.max(0.25, 0.5 * (yMax - yMin)),
                Math.max(0.80, 0.5 * (zMax - zMin))
        );
        return new Vec3d[]{clampedCenter, clampedHe};
    }

    @Nullable
    private SideBeltRuntime buildSideBeltRuntime(
            int softRowKey,
            int hardRowKey,
            int crestRowBase,
            List<WheelAnchorInfo> roads,
            List<TrackedPhysicsConfig.FixedRollerConfig> fixedRollers,
            List<Vec3d> supportRollers,
            int[] guideLinks
    ) {
        if (roads.size() < 2) return null;
        List<WheelAnchorInfo> ordered = new ArrayList<>(roads);
        ordered.sort(Comparator.comparingDouble((WheelAnchorInfo w) -> w.centerMc().getZ()).reversed());

        double sumX = 0.0;
        double avgRoadR = 0.0;
        for (WheelAnchorInfo w : ordered) {
            sumX += w.centerMc().getX() - hullCenterMc.getX();
            avgRoadR += w.wheelRadiusM();
        }
        double planeX = sumX / ordered.size();
        avgRoadR /= ordered.size();
        double halfThick = padThicknessM * 0.5;
        double wrapRadius = Math.max(0.12, avgRoadR - halfThick);

        List<BeltPoint> anchors = new ArrayList<>(ordered.size());
        int[] roadLinkIndices = new int[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            WheelAnchorInfo w = ordered.get(i);
            roadLinkIndices[i] = w.linkIndex();
            double localY = w.centerMc().getY() - hullCenterMc.getY() - Math.max(0.12, w.wheelRadiusM() - halfThick);
            double localZ = w.centerMc().getZ() - hullCenterMc.getZ();
            anchors.add(new BeltPoint(localY, localZ));
        }

        BeltCircle frontGuide;
        BeltCircle rearGuide;
        if (fixedRollers != null && fixedRollers.size() >= 2) {
            TrackedPhysicsConfig.FixedRollerConfig front = fixedRollers.get(0);
            TrackedPhysicsConfig.FixedRollerConfig rear = fixedRollers.get(0);
            for (TrackedPhysicsConfig.FixedRollerConfig r : fixedRollers) {
                if (r.center().getZ() > front.center().getZ()) front = r;
                if (r.center().getZ() < rear.center().getZ()) rear = r;
            }
            Vec3d fp = toMcLocal(front.center()).minus(hullCenterMc);
            Vec3d rp = toMcLocal(rear.center()).minus(hullCenterMc);
            frontGuide = new BeltCircle(new BeltPoint(fp.getY(), fp.getZ()), front.radius() + halfThick);
            rearGuide = new BeltCircle(new BeltPoint(rp.getY(), rp.getZ()), rear.radius() + halfThick);
        } else {
            WheelAnchorInfo f = ordered.get(0);
            WheelAnchorInfo r = ordered.get(ordered.size() - 1);
            frontGuide = new BeltCircle(
                    new BeltPoint(f.centerMc().getY() - hullCenterMc.getY() + 0.35, f.centerMc().getZ() - hullCenterMc.getZ() + 0.75),
                    wrapRadius
            );
            rearGuide = new BeltCircle(
                    new BeltPoint(r.centerMc().getY() - hullCenterMc.getY() + 0.35, r.centerMc().getZ() - hullCenterMc.getZ() - 0.75),
                    wrapRadius
            );
        }

        List<BeltPoint> supports = new ArrayList<>();
        if (supportRollers != null && !supportRollers.isEmpty()) {
            for (Vec3d sr : supportRollers) {
                Vec3d p = toMcLocal(sr).minus(hullCenterMc);
                supports.add(new BeltPoint(p.getY(), p.getZ()));
            }
        }
        double restSag = Math.max(0.005, config.trackBelt().restSagM());
        double maxSag = Math.max(restSag + 0.02, config.trackBelt().maxSagM());
        BeltLoopSpec spec = new BeltLoopSpec(frontGuide, rearGuide, anchors, wrapRadius, supports, 72, restSag, maxSag, 8, null);

        int frontLink = guideLinks[0] >= 0 ? guideLinks[0] : roadLinkIndices[0];
        int rearLink = guideLinks[1] >= 0 ? guideLinks[1] : roadLinkIndices[roadLinkIndices.length - 1];
        return new SideBeltRuntime(softRowKey, hardRowKey, crestRowBase, planeX, roadLinkIndices, frontLink, rearLink, spec);
    }

    public static Vec3d toMcLocal(Vec3d bedrockLocal) {
        return new Vec3d(-bedrockLocal.getX(), bedrockLocal.getY(), bedrockLocal.getZ());
    }

    /**
     * YWZJ 实体/渲染/OBB 旋转均以 {@code entityPos + centerOffset} 为轴心：
     * {@code P_world(p) = entityPos + centerOffset + R*(p - centerOffset)}。
     * 将物理纯实体原点 {@code entityOrigin = comPos - R*hullCenterMc} 精确映射为 YWZJ 实体坐标，
     * 保证任意俯仰/翻滚/转向角下所有局部点 {@code p} 的世界坐标 100% 恒等于 {@code entityOrigin + R*p}（0.000 mm 误差）。
     */
    public static Vec3d toYwzjEntityPos(Vec3d entityOrigin, Quatd rot, @Nullable Vec3 centerOffset) {
        if (centerOffset == null) return entityOrigin;
        if (Math.abs(centerOffset.x) < 1e-6 && Math.abs(centerOffset.y) < 1e-6 && Math.abs(centerOffset.z) < 1e-6) {
            return entityOrigin;
        }
        Vec3d c = new Vec3d(centerOffset.x, centerOffset.y, centerOffset.z);
        return entityOrigin.plus(rot.rotate(c)).minus(c);
    }

    public static Vec3d fromYwzjEntityPos(Vec3d ywzjEntityPos, Quatd rot, @Nullable Vec3 centerOffset) {
        if (centerOffset == null) return ywzjEntityPos;
        if (Math.abs(centerOffset.x) < 1e-6 && Math.abs(centerOffset.y) < 1e-6 && Math.abs(centerOffset.z) < 1e-6) {
            return ywzjEntityPos;
        }
        Vec3d c = new Vec3d(centerOffset.x, centerOffset.y, centerOffset.z);
        return ywzjEntityPos.plus(c).minus(rot.rotate(c));
    }

    /** 返回 `[frontGuideLink, rearGuideLink]`（无则为 `-1`）。 */
    private int[] addFixedDriveRollers(
            List<MultiBodyLinkSpec> links,
            Vec3d com,
            List<TrackedPhysicsConfig.FixedRollerConfig> rollers,
            int frictionGroupId,
            double rollerMassKg
    ) {
        int frontLink = -1;
        int rearLink = -1;
        double frontZ = Double.NEGATIVE_INFINITY;
        double rearZ = Double.POSITIVE_INFINITY;
        if (rollers == null) return new int[]{-1, -1};
        for (TrackedPhysicsConfig.FixedRollerConfig r : rollers) {
            int linkIdx = links.size();
            // 1:1 对齐 SBW 固定导轮物理外半径（r + padThicknessM），与 TerrainEnvelope、F6 调试及视觉履带外表面 0 mm 统一！
            double radius = Math.max(0.18, r.radius() + padThicknessM);
            double bareRadius = Math.max(0.15, r.radius());
            fixedRollerLinkIndices.add(linkIdx);
            fixedRollerRadii.add(radius);
            fixedRollerBareRadii.add(bareRadius);
            fixedRollerIsLeft.add(frictionGroupId == LEFT_FRICTION_GROUP);
            if (r.center().getZ() > frontZ) { frontZ = r.center().getZ(); frontLink = linkIdx; }
            if (r.center().getZ() < rearZ) { rearZ = r.center().getZ(); rearLink = linkIdx; }
            links.add(new MultiBodyLinkSpec(
                    "fixed_drive_" + r.bone(),
                    -1,
                    MultiBodyJointKind.FIXED,
                    toMcLocal(r.center()).minus(com),
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getUNIT_Y(),
                    rollerMassKg,
                    null,
                    new SparkShape.CylinderX(radius, trackHalfWidthM),
                    this.longitudinalFriction,
                    0.0,
                    0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    0x0002,
                    0xFFFD,
                    frictionGroupId,
                    true
            ));
        }
        return new int[]{frontLink, rearLink};
    }

    public boolean isEntityAliveInLevel() {
        return !destroyed && vehicle.isAlive() && !vehicle.isRemoved() && vehicle.level() == level;
    }

    public TrackedVehicle vehicle() {
        return vehicle;
    }

    public TrackedPhysicsConfig config() {
        return config;
    }

    @Nullable
    public TerrainMeshPlan getInstalledTerrainPlan() {
        return localTerrain.getCurrentInstalledPlan();
    }

    public long getTerrainPlanEpoch() {
        return localTerrain.getPlanEpoch();
    }

    public boolean tuneWheelSuspension(String wheelId, @Nullable Double stiffnessOverride, @Nullable Double dampingOverride) {
        Integer linkIdx = wheelLinkIndexById.get(wheelId);
        TrackedPhysicsConfig.WheelConfig wc = wheelConfigById.get(wheelId);
        if (linkIdx == null || wc == null) return false;
        if (wc.suspensionMode() == SuspensionMode.RIGID) {
            throw new IllegalArgumentException("Wheel " + wheelId + " uses RIGID suspension and cannot be tuned.");
        }
        WheelSuspensionParams old = wc.suspensionParams();
        double newK = stiffnessOverride != null ? Math.max(0.0, stiffnessOverride) : old.getStiffnessNm();
        double newD = dampingOverride != null ? Math.max(0.0, dampingOverride) : old.getDampingNsPerM();
        WheelSuspensionParams updated = new WheelSuspensionParams(
                newK, newD, old.getRestPositionM(), old.getLowerLimitM(), old.getUpperLimitM(), old.getMaxForceN(), old.getWheelRadiusM()
        );
        double newExtraReb = newD * 0.62;
        this.wheelExtraReboundDamping[linkIdx] = newExtraReb;
        wheelConfigById.put(wheelId, new TrackedPhysicsConfig.WheelConfig(
                wc.id(), wc.leftSide(), wc.suspensionMode(), updated, wc.center(), wc.radius(), newExtraReb));
        double sumK = 0.0;
        for (TrackedPhysicsConfig.WheelConfig w : wheelConfigById.values()) {
            if (w.suspensionMode() != SuspensionMode.RIGID) sumK += Math.max(1.0, w.suspensionParams().getStiffnessNm());
        }
        double sagM = sumK > 1.0 ? Math.max(0.0, Math.min(0.14, (sprungMassKg * GRAVITY) / sumK)) : 0.0;
        world.configureLinkSuspension(treeHandle, linkIdx, newK, newD,
                updated.getRestPositionM() - sagM,
                -Math.max(0.12, Math.abs(updated.getLowerLimitM())),
                Math.max(0.14, updated.getUpperLimitM()),
                updated.getMaxForceN());
        return true;
    }

    public boolean commitAsyncTerrainBeforeTick() {
        Vec3d pos = spawnTransform.getPosition();
        Quatd rot = spawnTransform.getRotation();
        Vec3d vel = Vec3d.Companion.getZERO();
        if (world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            pos = scratchRoot.position();
            rot = scratchRoot.rotation();
            vel = scratchRoot.linearVelocity();
        }
        long prevEpoch = localTerrain.getPlanEpoch();
        boolean ready = localTerrain.prepare(pos, rot, vel, lastDriveInput, lastPivotDirection);
        if (ready) {
            boolean newlyInstalled = !everHadTerrain || localTerrain.getPlanEpoch() != prevEpoch;
            everHadTerrain = true;
            terrainReadyThisTick = true;
            if (newlyInstalled && scratchRoot.isSleeping()) {
                externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 0.25);
                world.applyPointImpulse(treeHandle, -1, new Vec3d(0.0, -0.05, 0.0), pos);
            }
            return true;
        }
        terrainReadyThisTick = false;
        if (!everHadTerrain) {
            world.teleportMultiBody(treeHandle, spawnTransform, true);
            localTerrain.maintainTerrainRequest();
            localTerrain.samplePublishedTerrain(level, true);
        }
        return false;
    }

    /** 60 Hz 固定子步权威更新（dt = 1/60 s，1:1 对齐 SBW AnimatedBeltRuntime.prepareDrive）。 */
    public void prepareForSubstep(double substepDt) {
        if (fastSleepingThisTick) {
            return;
        }
        this.stepActiveDrive = false;
        this.lastSubstepSlept = false;
        if (!terrainReadyThisTick) {
            if (!everHadTerrain) {
                world.teleportMultiBody(treeHandle, spawnTransform, true);
            }
            return;
        }
        // 60 Hz 子步零阻塞提交已完成的异步地形网（将换窗/换档响应延迟由 50 ms 缩至 <= 16.7 ms）
        localTerrain.tryApplyPending();
        if (!world.readLinkState(treeHandle, -1, scratchRoot) || scratchRoot.isQuarantined()) {
            return;
        }
        if (externalImpulseCooldownS > 0.0) {
            externalImpulseCooldownS = Math.max(0.0, externalImpulseCooldownS - substepDt);
        }

        ControlUnit ctrl = vehicle.controlUnit;
        LivingEntity driver = resolveDriver();
        boolean creativeDriver = driver instanceof Player p && p.isCreative();
        if (creativeDriver && !vehicle.isDestroyed()) {
            // 创造模式仅维持油量充足，绝不擅自重启被玩家手动关闭的引擎！
            if (vehicle.getEnergy() < 10.0f) vehicle.setEnergy(1000.0f);
        }
        boolean hasFuel = creativeDriver || vehicle.getEnergy() > 0.0f || vehicle.hasPower();
        double rawThrottleAbs = driver != null ? Math.abs((ctrl.forward ? 1.0 : 0.0) - (ctrl.backward ? 1.0 : 0.0)) : 0.0;
        double estSpeedRatio = scratchRoot.linearVelocity().length() / Math.max(1.0, maxForwardSpeedMps);
        VehicleEngineState.SoundCue engineCue = engineState.step(
                substepDt,
                hasFuel,
                moduleHealth.isEngineDisabled(),
                vehicle.isDestroyed(),
                rawThrottleAbs,
                estSpeedRatio
        );
        handleEngineSoundCue(engineCue);
        syncEngineFlagsToEntity();

        boolean powered = driver != null && !vehicle.isDestroyed()
                && engineState.isRunning()
                && !moduleHealth.isEngineDisabled();
        double throttle = powered ? ((ctrl.forward ? 1.0 : 0.0) - (ctrl.backward ? 1.0 : 0.0)) : 0.0;
        double steer = powered ? ((ctrl.right ? 1.0 : 0.0) - (ctrl.left ? 1.0 : 0.0)) : 0.0;
        boolean wantsActive = powered && (Math.abs(throttle) > 0.01 || Math.abs(steer) > 0.01 || ctrl.down || ctrl.up);

        // 提前同步炮塔与车长电摇实时瞄准期望（供 60 Hz 物理双轴火炮稳定器消费）
        double prevTurretYaw = measuredTurretYawRad;
        double prevBarrelPitch = measuredBarrelPitchRad;
        RotatableUnit<?> turretPartPre = findTurretPart();
        Quatd preHullRot = scratchRoot.rotation();
        if (turretPartPre != null) {
            double curPartYawRad = Math.toRadians(-turretPartPre.getYRot());
            double curPartPitchRad = Math.toRadians(turretPartPre.getXRot());
            if (!stabilizerAnchored) {
                physicalStabilizer.anchorToCurrentPose(preHullRot, curPartYawRad, curPartPitchRad);
                measuredTurretYawRad = curPartYawRad;
                measuredBarrelPitchRad = curPartPitchRad;
                stabilizerAnchored = true;
            }
            if (turretPartPre.getOwner() != null) {
                double aimYawRad = Math.toRadians(-turretPartPre.getYAimRot());
                double aimPitchRad = Math.toRadians(turretPartPre.getXAimRot());
                boolean aimChanged = Double.isNaN(lastAimInputYawRad)
                        || Math.abs(wrapRadSigned(aimYawRad - lastAimInputYawRad)) > 1.0e-4
                        || Math.abs(aimPitchRad - lastAimInputPitchRad) > 1.0e-4;
                lastAimInputYawRad = aimYawRad;
                lastAimInputPitchRad = aimPitchRad;
                if (isEffectiveStabilizerActive()) {
                    if (aimChanged) {
                        Vec3d desiredWorld = preHullRot.rotate(
                                PhysicalGunStabilizer.localDirFromAngles(aimYawRad, aimPitchRad)
                        ).normalized();
                        physicalStabilizer.setDesiredWorldAimDir(desiredWorld);
                    }
                } else {
                    physicalStabilizer.setManualLocalTarget(aimYawRad, aimPitchRad);
                }
            } else {
                lastAimInputYawRad = Double.NaN;
                lastAimInputPitchRad = Double.NaN;
            }
        }
        RotatableUnit<?> commanderPartPre = findCommanderPart();
        if (commanderPartPre != null) {
            measuredCommanderYawRad = Math.toRadians(-commanderPartPre.getYRot());
            measuredCommanderPitchRad = Math.toRadians(commanderPartPre.getXRot());
        } else {
            measuredCommanderYawRad = measuredTurretYawRad;
            measuredCommanderPitchRad = measuredBarrelPitchRad;
        }
        boolean turretMoved = stabilizerToggleDirty
                || (turretPartPre != null && turretPartPre.getOwner() != null)
                || Math.abs(wrapRadSigned(measuredTurretYawRad - prevTurretYaw)) > 0.005
                || Math.abs(measuredBarrelPitchRad - prevBarrelPitch) > 0.005;
        stabilizerToggleDirty = false;

        boolean engineTransitioning = engineState.isStarting() || engineState.getState() == VehicleEngineState.STATE_STOPPING;
        boolean hasActiveRecoil = !pendingRecoils.isEmpty() || recuperator.isActive();
        if (hasActiveRecoil) {
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.25);
        }

        if (leftBrokenChain != null) {
            leftBrokenChain.stepSubstep(substepDt);
        }
        if (rightBrokenChain != null) {
            rightBrokenChain.stepSubstep(substepDt);
        }

        // SBW 休眠门控：休眠且无驾驶/炮塔转动/外冲/后坐驻退/引擎过渡/起火时 0 开销跳过（绝不截断客户端 20 Hz 轻量保活包！）
        if (scratchRoot.isSleeping() && !wantsActive && !turretMoved && !hasActiveRecoil && !engineTransitioning
                && !moduleHealth.isCookingOff() && externalImpulseCooldownS <= 0.0) {
            this.lastSubstepSlept = true;
            this.lastDriveInput = 0.0;
            this.lastPivotDirection = 0;
            this.lastLeftSpeedMps = 0.0;
            this.lastRightSpeedMps = 0.0;
            if (leftBelt != null) leftBelt.supportMotion.begin(scratchRoot.position());
            if (rightBelt != null) rightBelt.supportMotion.begin(scratchRoot.position());
            return;
        }

        Vec3d hullPos = scratchRoot.position();
        Quatd hullRot = scratchRoot.rotation();
        Vec3d hullVel = scratchRoot.linearVelocity();
        Vec3d hullAngVel = scratchRoot.angularVelocity();
        Vec3d hullAxle = hullRot.rotate(Vec3d.Companion.getUNIT_X());
        Vec3d hullUp = hullRot.rotate(Vec3d.Companion.getUNIT_Y());
        Vec3d hullForward = hullRot.rotate(Vec3d.Companion.getUNIT_Z());

        // 在每个 60 Hz 物理子步运行真实双轴火炮稳定器多体伺服与驻退复进器冲量传递。
        stepWeaponRecoilSubstep(substepDt, hullRot, hullAngVel);
        double centerSpeed = hullVel.dot(hullForward);
        double horizSpeedMps = Math.hypot(hullVel.getX(), hullVel.getZ());
        double yawRateRadS = hullAngVel.dot(hullUp);
        double pitchRateRadS = hullAngVel.dot(hullAxle);

        this.stepHullPos = hullPos;
        this.stepHullRot = hullRot;
        this.stepHullAxle = hullAxle;
        this.stepHullUp = hullUp;
        this.stepHullForward = hullForward;

        // 1. 读取负重轮关节坐标并驱动 SBW 1:1 高速非对称油气回弹阀 & 78% 末端渐进压缩缓冲行
        int groundedCount = 0;
        int groundedMask = 0;
        boolean frontGrounded = false;
        boolean rearGrounded = false;
        double[] wheelJointCoords = new double[wheelCount];
        for (int i = 0; i < wheelCount; i++) {
            if (world.readLinkState(treeHandle, i, scratchLink)) {
                double q = scratchLink.getJointCoord();
                wheelJointCoords[i] = q;
                this.cachedWheelOffsets[i] = (float) q;
                this.hasSampledWheelOffsets = true;
                if (scratchLink.isGrounded()) {
                    groundedCount++;
                    if (i < 31) groundedMask |= (1 << i);
                    if (frontWheelLinks.contains(i)) frontGrounded = true;
                    if (rearWheelLinks.contains(i)) rearGrounded = true;
                }
                if (!wheelRigid[i] && wheelExtraReboundDamping[i] > 1.0) {
                    double qd = hasPrevWheelCoords ? ((q - prevWheelJointCoords[i]) / Math.max(substepDt, 1.0e-4)) : 0.0;
                    double bumpStart = wheelUpperLimits[i] * GroundDynamicsControl.BUMP_STOP_START_FRACTION;
                    boolean wouldActivate = horizSpeedMps > GroundDynamicsControl.REBOUND_MIN_HORIZ_SPEED_MPS
                            && ((wheelUpperLimits[i] > 0.02 && q > bumpStart && qd > 0.35)
                                || qd < -GroundDynamicsControl.REBOUND_DEADBAND_MPS);
                    if (wouldActivate || damperRowActive[i]) {
                        PointWeightedRowSpec row = GroundDynamicsControl.buildAsymmetricSuspensionRow(
                                DAMPER_ROW_BASE + i,
                                i,
                                q,
                                qd,
                                wheelUpperLimits[i],
                                wheelExtraReboundDamping[i],
                                wheelMaxForceN[i],
                                horizSpeedMps
                        );
                        world.upsertPointWeightedRow(treeHandle, row);
                        damperRowActive[i] = row.getMinForceN() != 0.0 || row.getMaxForceN() != 0.0;
                    }
                }
                prevWheelJointCoords[i] = q;
            }
        }
        hasPrevWheelCoords = true;
        for (int i = 0; i < fixedRollerLinkIndices.size(); i++) {
            int linkIdx = fixedRollerLinkIndices.get(i);
            if (world.readLinkState(treeHandle, linkIdx, scratchLink) && scratchLink.isGrounded()) {
                groundedCount++;
                int bit = wheelCount + i;
                if (bit < 31) groundedMask |= (1 << bit);
                if (frontWheelLinks.contains(linkIdx)) frontGrounded = true;
                if (rearWheelLinks.contains(linkIdx)) rearGrounded = true;
            }
        }
        this.lastGroundedCount = groundedCount;
        this.lastWheelGroundedMask = groundedMask;
        int totalWheelsAndGuides = Math.max(1, wheelCount + fixedRollerLinkIndices.size());
        double groundedFraction = Math.min(1.0, (double) groundedCount / Math.max(1, wheelCount));
        if (groundedCount == 0) {
            airborneSeconds += substepDt;
        } else {
            airborneSeconds = 0.0;
        }

        // 2. 1:1 SBW SupportMotion 实测坡度与剥离俯仰左右轮速
        double freeLeftMps = centerSpeed - yawRateRadS * trackHalfGaugeM;
        double freeRightMps = centerSpeed + yawRateRadS * trackHalfGaugeM;
        double leftMeasuredSpeed = leftBelt != null
                ? leftBelt.supportMotion.speedMps(hullVel, hullAngVel, freeLeftMps, hullUp)
                : freeLeftMps;
        double rightMeasuredSpeed = rightBelt != null
                ? rightBelt.supportMotion.speedMps(hullVel, hullAngVel, freeRightMps, hullUp)
                : freeRightMps;
        double leftFullSpeed = leftBelt != null
                ? leftBelt.supportMotion.speedMps(hullVel, hullAngVel, freeLeftMps, null)
                : freeLeftMps;
        double rightFullSpeed = rightBelt != null
                ? rightBelt.supportMotion.speedMps(hullVel, hullAngVel, freeRightMps, null)
                : freeRightMps;
        double rawRise = (leftBelt != null && rightBelt != null)
                ? leftBelt.supportMotion.combinedRise(rightBelt.supportMotion)
                : 0.0;

        double leftDriveRefMps = TrackedBeltPathDrive.conservativeDriveSpeed(
                throttle, leftMeasuredSpeed, leftFullSpeed, pitchRateRadS, 0.45);
        double rightDriveRefMps = TrackedBeltPathDrive.conservativeDriveSpeed(
                throttle, rightMeasuredSpeed, rightFullSpeed, pitchRateRadS, 0.45);

        if (powered && !driveWasPowered) {
            driveController.reset();
            transmission.reset();
        }
        driveWasPowered = powered;

        double aheadTerrainRise = 0.0;
        boolean nearbyGrade = false;
        TerrainSurfaceQuery surface = localTerrain.getCurrentSurface();
        if (surface != null) {
            Vec3d groundOrigin = hullPos.minus(hullRot.rotate(hullCenterMc));
            double travelDirSign = throttle < -1.0e-3 ? -1.0 : 1.0;
            aheadTerrainRise = surface.aheadTerrainRise(
                    groundOrigin.getX(), groundOrigin.getY(), groundOrigin.getZ(),
                    hullForward.getX(), hullForward.getZ()
            );
            nearbyGrade = surface.hasNearbyGradeChange(
                    groundOrigin.getX(), groundOrigin.getY(), groundOrigin.getZ(),
                    hullForward.getX() * travelDirSign, hullForward.getZ() * travelDirSign, 2.6
            );
        }

        boolean overturned = hullUp.getY() < 0.25;
        this.stepOverturned = overturned;
        boolean crestUnload = GroundDynamicsControl.shouldCrestUnload(
                throttle, centerSpeed, hullVel.getY(),
                frontGrounded, rearGrounded, Math.max(0.0, rawRise), aheadTerrainRise
        );

        // 1:1 SBW AnimatedBeltRuntime L925-938 有效爬坡坡度融合（消除后排平地轮稀释）
        double hullPitchSin = (frontGrounded || rearGrounded)
                ? Math.max(-0.85, Math.min(0.85, hullForward.getY()))
                : 0.0;
        double effectiveSlopeSin;
        if (crestUnload) {
            effectiveSlopeSin = 0.0;
        } else if (throttle > 0.02) {
            double leadTouch = ((rawRise > 0.015 || stepHadSlopedContact) && aheadTerrainRise > rawRise)
                    ? Math.min(aheadTerrainRise * 0.90, rawRise + 0.35)
                    : 0.0;
            effectiveSlopeSin = Math.max(rawRise, Math.max(leadTouch, hullPitchSin * 0.88));
        } else if (throttle < -0.02) {
            effectiveSlopeSin = Math.min(rawRise, hullPitchSin * 0.88);
        } else {
            effectiveSlopeSin = rawRise;
        }

        // 1:1 对齐 SBW 手刹与全倾角（含 45°~63° 陡坡与无人驻车）自动驻车锁止：
        // - 同时支持 Space（ctrl.up）与 Left Shift（ctrl.down）手刹；
        // - 无人驾驶（!powered）、或无油门无转向且车速已停稳（< 0.45 m/s）、或在真实斜坡低速/即将溜坡时
        //   切入完整静摩擦驻车锁地（mu=2.5），彻底根除 45° 斜坡松油/下车溜坡；
        // - 例外：若是在平地（|rawRise| < 0.10）上顶垂直墙蹭起车头（|hullPitchSin| > 0.08），松开油门且未拉手刹时
        //   不锁定自动手刹，让后排负重轮微退泄力、车头凭重力自然落回平地，落平后立刻恢复自动驻车。
        boolean noDriveCommand = !powered || (Math.abs(throttle) <= 0.01 && Math.abs(steer) <= 0.01);
        boolean leaningAgainstWallOnFlat = powered && Math.abs(rawRise) < 0.10 && Math.abs(hullPitchSin) > 0.08;
        boolean onMeaningfulSlope = Math.abs(rawRise) > 0.07 || (!leaningAgainstWallOnFlat && Math.abs(hullPitchSin) > 0.08);
        boolean hillHoldOrPark = noDriveCommand && !leaningAgainstWallOnFlat
                && (!powered || Math.abs(centerSpeed) < 0.45
                || (onMeaningfulSlope && (Math.abs(centerSpeed) < 2.2 || (centerSpeed * hullPitchSin < -0.05))));
        boolean brakeInput = !powered || ctrl.down || ctrl.up || hillHoldOrPark;
        this.lastDriveInput = throttle;
        // 右手系绕 +Y 轴逆时针为正：右转（steer > 0，顺时针）对应 pivotDirection = -1，左转对应 +1
        this.lastPivotDirection = (Math.abs(throttle) < 0.15 && Math.abs(steer) > 0.10) ? (steer > 0.0 ? -1 : 1) : 0;

        if (!loggedFirstDriveInput && (Math.abs(throttle) > 0.1 || Math.abs(steer) > 0.1)) {
            loggedFirstDriveInput = true;
            YwzjPhysicRebuildMod.LOGGER.info(
                    "[YWZJ-Physic-Rebuild] First drive input on {}: throttle={}, steer={}, powered={}, grounded={}/{}",
                    config.vehicleId(), throttle, steer, powered, groundedCount, totalWheelsAndGuides
            );
        }

        double effectiveThrottle = crestUnload ? 0.0 : throttle;
        // 真实持续陡坡双确认：脚下支承坡度 rawRise 与车体真实俯仰 hullPitchSin 同号取绝对值较小者。
        // 彻底免疫 90° 尖锐棱角冲击尖峰（深沟沿 / EsTerrin 层阶楞 / 2m 墙角，车身仍平）与平地顶墙抬头（脚下 rawRise≈0），
        // 仅在真正车身贴合 1:2 (26.6°) 至 45° 陡坡时同步达到 0.45~0.71 并平滑触发陡坡动力链！
        double sustainedSlopeSin = 0.0;
        if (!crestUnload) {
            if (rawRise > 0.0 && hullPitchSin > 0.0) {
                sustainedSlopeSin = Math.min(rawRise, hullPitchSin);
            } else if (rawRise < 0.0 && hullPitchSin < 0.0) {
                sustainedSlopeSin = Math.max(rawRise, hullPitchSin);
            }
        }
        TrackedDriveOutput txOut = transmission.step(
                effectiveThrottle, steer, brakeInput, centerSpeed, totalMassKg, powered, substepDt,
                effectiveSlopeSin, aheadTerrainRise, groundedFraction, null, sustainedSlopeSin
        );

        boolean reversing = effectiveThrottle < -0.02 || (Math.abs(effectiveThrottle) <= 0.02 && centerSpeed < -0.5);
        double enginePowerScale = moduleHealth.getEnginePowerScale();
        double directionalMaxSpeedMps = (reversing ? maxReverseSpeedMps : maxForwardSpeedMps)
                * (enginePowerScale > 0.0 ? Math.max(0.45, Math.sqrt(enginePowerScale)) : 1.0);
        // 严格以纯净脚下已踏支承坡度 sustainedSlopeSin 驱动中陡坡至 45° 陡坡（sin > 0.30）的爬坡保底加速度与单侧推力上限，
        // 平地、垂直墙、跨深沟与 EsTerrin 缓坡（<= 17.5°）100% 保持基线包络零扰动！
        double uphillSinAbs = 0.0;
        if (effectiveThrottle > 0.02 && sustainedSlopeSin > 0.0) {
            uphillSinAbs = sustainedSlopeSin;
        } else if (effectiveThrottle < -0.02 && sustainedSlopeSin < 0.0) {
            uphillSinAbs = -sustainedSlopeSin;
        }
        double steepBoostT = Math.max(0.0, Math.min(1.0, (uphillSinAbs - 0.30) / 0.25));
        double baseSlopeFloor = (Math.abs(effectiveSlopeSin) > 0.05 && Math.abs(centerSpeed) < 3.5) ? 2.0 : 1.25;
        double slopeAccelFloor = baseSlopeFloor;
        if (steepBoostT > 1.0e-3) {
            double steepT = Math.max(0.0, Math.min(1.0, (uphillSinAbs - 0.25) / 0.48));
            double gradeCapMps = directionalMaxSpeedMps * Math.max(0.76, Math.min(0.97, 0.97 - 0.20 * steepT));
            double headroomWeight = Math.max(0.0, Math.min(1.0,
                    (gradeCapMps * 0.96 - Math.abs(centerSpeed)) / Math.max(gradeCapMps * 0.18, 1.5)));
            double targetFloor = Math.abs(centerSpeed) < 5.0 ? 2.15 : 1.70;
            double steepFloor = 1.25 + (targetFloor - 1.25) * headroomWeight;
            slopeAccelFloor = Math.max(baseSlopeFloor, 1.25 + (steepFloor - 1.25) * steepBoostT);
        }
        double availableAccelMps2 = ((Math.abs(effectiveThrottle) > 0.02 && !txOut.getBraking())
                ? Math.max(txOut.getAvailableAccelMps2(), slopeAccelFloor)
                : Math.max(txOut.getAvailableAccelMps2(), 3.2)) * Math.max(0.35, enginePowerScale);
        boolean pivotCommand = Math.abs(effectiveThrottle) < 0.15 && Math.abs(steer) > 0.10;
        double rawPivotMps = config.transmission().getMaxTurnDifferentialSpeedMs();
        double effectivePivotMps = pivotCommand
                ? Math.max(0.35, rawPivotMps)
                : Math.max(1.6, Math.min(
                        Math.max(rawPivotMps * 2.4, 2.2) * txOut.getSteerAgilityScale(),
                        Math.max(directionalMaxSpeedMps * 0.65, 2.2)
                ));

        TrackedDriveController.Demand demand = driveController.resolve(
                effectiveThrottle,
                steer,
                txOut.getBraking(),
                powered,
                directionalMaxSpeedMps,
                availableAccelMps2,
                SERVICE_BRAKE_DECEL_MPS2,
                effectivePivotMps,
                STEER_LEVER_TIME_S,
                substepDt,
                leftDriveRefMps,
                rightDriveRefMps,
                effectiveSlopeSin,
                centerSpeed
        );

        boolean isBraking = brakeInput || txOut.getBraking() || demand.getState() == TrackedDriveController.DriveState.BRAKE;
        boolean isCoasting = !isBraking && demand.getState() == TrackedDriveController.DriveState.COAST;
        boolean passiveWheels = !overturned && isCoasting;

        double leftCmdSpeedMps;
        double rightCmdSpeedMps;
        double leftSteadyMps;
        double rightSteadyMps;
        if (isBraking || passiveWheels) {
            leftCmdSpeedMps = 0.0;
            rightCmdSpeedMps = 0.0;
            leftSteadyMps = 0.0;
            rightSteadyMps = 0.0;
        } else {
            leftCmdSpeedMps = demand.getLeftTargetSpeedMps();
            rightCmdSpeedMps = demand.getRightTargetSpeedMps();
            leftSteadyMps = crestUnload ? 0.0 : demand.getLeftSteadySpeedMps();
            rightSteadyMps = crestUnload ? 0.0 : demand.getRightSteadySpeedMps();
        }
        this.lastLeftSpeedMps = passiveWheels ? leftMeasuredSpeed : leftCmdSpeedMps;
        this.lastRightSpeedMps = passiveWheels ? rightMeasuredSpeed : rightCmdSpeedMps;

        double leftRollSpeed = groundedCount > 0 ? leftMeasuredSpeed : leftCmdSpeedMps;
        double rightRollSpeed = groundedCount > 0 ? rightMeasuredSpeed : rightCmdSpeedMps;
        if (isBraking && Math.abs(leftRollSpeed) < 0.025) leftRollSpeed = 0.0;
        if (isBraking && Math.abs(rightRollSpeed) < 0.025) rightRollSpeed = 0.0;
        this.leftTrackTravelM += leftRollSpeed * substepDt;
        this.rightTrackTravelM += rightRollSpeed * substepDt;

        // 3. 滑行发动机制动阻力（厚重重坦机械传动拖曳，配合接触层 ~0.13 滚阻实现干脆稳健滑行减速，告别冰壶感）
        if (!overturned && passiveWheels && (frontGrounded || rearGrounded) && Math.abs(centerSpeed) > 0.12) {
            double engineBrakeN = Math.max(txOut.getEngineBrakeForceN(), totalMassKg * GRAVITY * 0.065);
            double dragForce = Math.min(
                    engineBrakeN * Math.max(0.45, Math.min(1.0, groundedFraction)),
                    totalMassKg * Math.abs(centerSpeed) / Math.max(substepDt, 1.0e-3) * 0.30
            );
            double dragSign = centerSpeed > 0.0 ? -1.0 : 1.0;
            world.addExternalForceAndTorque(
                    treeHandle, -1,
                    hullForward.times(dragForce * dragSign),
                    Vec3d.Companion.getZERO()
            );
        }

        // 4. 1:1 SBW 椭圆各向异性摩擦锥 + 单向主动驱动配置（彻底解决坡脚与隔行台阶互锁 + 高速漂移手感 + 坡面原地转向防楔紧死锁）
        boolean pivotTurn = !isBraking && powered && Math.abs(effectiveThrottle) < 0.15 && Math.abs(steer) > 0.10;
        boolean movingTurn = !isBraking && powered && !pivotTurn && Math.abs(steer) > 0.10;
        boolean slopeEngaged = Math.abs(rawRise) > 0.04 || aheadTerrainRise > 0.08
                || nearbyGrade || stepHadSlopedContact || Math.abs(hullForward.getY()) > 0.12;
        boolean pivotOnSlope = pivotTurn && slopeEngaged;
        double lateralMu;
        if (pivotOnSlope) {
            // 周围/脚下有坡面执行原地中心转向时释放横向楔紧阻力，防止两侧 45° 斜坡法向反力夹紧后把履带横锁死在坡面上
            lateralMu = 0.09;
        } else if (pivotTurn) {
            lateralMu = TrackedBeltPathDrive.PIVOT_LATERAL_GROUSER_FRICTION;
        } else if (movingTurn) {
            double steerMag = Math.min(1.0, Math.abs(steer));
            lateralMu = TrackedBeltPathDrive.LATERAL_GROUSER_FRICTION
                    + (TrackedBeltPathDrive.STEERING_LATERAL_GROUSER_FRICTION - TrackedBeltPathDrive.LATERAL_GROUSER_FRICTION) * steerMag;
        } else {
            lateralMu = TrackedBeltPathDrive.LATERAL_GROUSER_FRICTION;
        }
        stepHadSlopedContact = false;

        double beltMps = 0.5 * (Math.abs(leftMeasuredSpeed) + Math.abs(rightMeasuredSpeed));
        double lateralMps = Math.abs(hullVel.dot(hullAxle));
        double brakeImpulseNs = serviceBrake.step(isBraking, Math.max(beltMps, lateralMps), substepDt, totalMassKg, SERVICE_BRAKE_DECEL_MPS2);
        double brakeForceLimit = isBraking ? (brakeImpulseNs / Math.max(substepDt, 1.0e-4)) : 0.0;

        double halfWeightN = totalMassKg * GRAVITY * 0.5;
        double cfgFloorN = config.maxTotalDriveForceN() > 1.0 ? (config.maxTotalDriveForceN() * 0.5) : (halfWeightN * 0.70);
        // 1:1 对齐 SBW AnimatedBeltRuntime L961-965：
        // - 直行严格遵循变速箱各挡位物理输出（30% 兜底，不架空换挡与加速度曲线）；
        // - 原地中心转向左右履带一正一反（净推力为零、绝不推车上墙），在坡面周围放宽 1 挡低速静液差速力矩上限至 1.65×halfWeight，
        //   克服对角 45° 斜坡法向楔紧力矩，彻底根除坡面原地转向卡死！
        double baseMinDriveN = pivotOnSlope
                ? Math.max(cfgFloorN * 0.90, halfWeightN * 1.35)
                : cfgFloorN * (pivotTurn ? 0.75 : 0.30);
        double leftFloorN = baseMinDriveN;
        double rightFloorN = baseMinDriveN;
        if (movingTurn) {
            boolean leftIsInner = Math.abs(leftCmdSpeedMps) + 0.05 < Math.abs(rightCmdSpeedMps);
            boolean rightIsInner = Math.abs(rightCmdSpeedMps) + 0.05 < Math.abs(leftCmdSpeedMps);
            leftFloorN = Math.max(baseMinDriveN, leftIsInner ? (halfWeightN * 1.28) : (halfWeightN * 1.02));
            rightFloorN = Math.max(baseMinDriveN, rightIsInner ? (halfWeightN * 1.28) : (halfWeightN * 1.02));
        }
        double parkHoldBudgetN = (onMeaningfulSlope || Math.abs(centerSpeed) < 2.0) ? (halfWeightN * 2.2) : (halfWeightN * 1.35);
        double flatSideCapN = config.maxTotalDriveForceN() > 1.0
                ? Math.max(leftFloorN, Math.max(rightFloorN, config.maxTotalDriveForceN() * 0.5))
                : Double.POSITIVE_INFINITY;
        double sideMaxCapN;
        if (pivotOnSlope) {
            sideMaxCapN = Math.max(cfgFloorN, halfWeightN * 1.65);
        } else if (steepBoostT > 1.0e-3 && Double.isFinite(flatSideCapN)) {
            // 对齐 SBW AnimatedBeltRuntime：中陡坡至 45° 陡坡平滑释放 68% 单侧坡道载荷转移推力，绝不用平地 50% 上限腰斩 45° 爬坡力；
            // 平地、顶垂直墙与 EsTerrin 缓坡（steepBoostT=0）严格保持原版平地推力上限！
            double steepSideCapN = Math.max(flatSideCapN, halfWeightN * 2.05);
            sideMaxCapN = flatSideCapN + (steepSideCapN - flatSideCapN) * steepBoostT;
        } else {
            sideMaxCapN = flatSideCapN;
        }
        double leftBudgetN = isBraking
                ? Math.max(parkHoldBudgetN, brakeForceLimit)
                : Math.min(sideMaxCapN, Math.max(leftFloorN, txOut.getLeftMaxDriveForceN()));
        double rightBudgetN = isBraking
                ? Math.max(parkHoldBudgetN, brakeForceLimit)
                : Math.min(sideMaxCapN, Math.max(rightFloorN, txOut.getRightMaxDriveForceN()));

        // 高仰角顶墙防翻车堵转保护：
        // - 平地/微低头跨深沟（hullForward.y * dir <= 0.30）0% 不触发，保障后排负重轮满推力跨过 3 格以上深沟；
        // - 车头顶在垂直高墙上时，允许 100% 正常推力配合墙面真实履带摩擦力自然把车头蹭起，
        //   仅在非斜坡（rawRise < 0.12）且已仰头超过 ~18° 且车速停滞顶死墙面时，温和限制过剩堵转推力以防后翻。
        wallBlockedTimerS = Math.max(0.0, wallBlockedTimerS - substepDt);
        int throttleDirSign = effectiveThrottle > 0.05 ? 1 : (effectiveThrottle < -0.05 ? -1 : 0);
        double noseLiftSin = throttleDirSign != 0 ? (hullForward.getY() * throttleDirSign) : 0.0;
        boolean pushingBlockedWall = !isBraking && !passiveWheels && powered
                && wallBlockedTimerS > 0.0
                && rawRise < 0.12
                && throttleDirSign != 0
                && throttleDirSign == wallBlockedDirSign
                && noseLiftSin > 0.24
                && Math.abs(centerSpeed) < 1.0;
        double activeLongMu = this.longitudinalFriction;
        if (pushingBlockedWall) {
            double wallSlipCapN = halfWeightN * 0.55;
            leftBudgetN = Math.min(leftBudgetN, wallSlipCapN);
            rightBudgetN = Math.min(rightBudgetN, wallSlipCapN);
            activeLongMu = Math.min(activeLongMu, 0.80);
        }

        int leftDriveSign = 0;
        int rightDriveSign = 0;
        // 原地转向始终保留双边摩擦（driveSign=0），确保左右履带在斜坡上既可双向精准差速推进又不会沿斜坡侧溜
        if (!overturned && powered && !isBraking && !passiveWheels && !pivotTurn) {
            leftDriveSign = TrackedBeltPathDrive.driveGroupDirection(
                    demand.getState(), leftCmdSpeedMps, leftSteadyMps, leftMeasuredSpeed,
                    slopeEngaged, leftFullSpeed, rightCmdSpeedMps
            );
            rightDriveSign = TrackedBeltPathDrive.driveGroupDirection(
                    demand.getState(), rightCmdSpeedMps, rightSteadyMps, rightMeasuredSpeed,
                    slopeEngaged, rightFullSpeed, leftCmdSpeedMps
            );
        }

        // Squad 模块化血量：引擎受损功率衰减 + 单/双侧断履抱死（单断原地画圈，双断定身）
        if (!isBraking && enginePowerScale < 0.999) {
            leftBudgetN *= enginePowerScale;
            rightBudgetN *= enginePowerScale;
        }
        boolean leftTrackDead = moduleHealth.isLeftTrackDisabled();
        boolean rightTrackDead = moduleHealth.isRightTrackDisabled();
        if (leftTrackDead) {
            leftCmdSpeedMps = 0.0;
            leftSteadyMps = 0.0;
            leftBudgetN = Math.max(parkHoldBudgetN, halfWeightN * 2.2);
            leftDriveSign = 0;
        }
        if (rightTrackDead) {
            rightCmdSpeedMps = 0.0;
            rightSteadyMps = 0.0;
            rightBudgetN = Math.max(parkHoldBudgetN, halfWeightN * 2.2);
            rightDriveSign = 0;
        }
        if (leftTrackDead ^ rightTrackDead) {
            // 单侧断履时略降横向抓地允许好履带推动车体原地画圈，还原 Squad 真实断履手感
            lateralMu = Math.min(lateralMu, 0.35);
        }

        world.configureFrictionGroup(treeHandle, new FrictionGroupConfig(
                LEFT_FRICTION_GROUP,
                leftCmdSpeedMps,
                leftBudgetN,
                activeLongMu,
                lateralMu,
                leftDriveSign != 0,
                leftSteadyMps,
                leftDriveSign,
                TrackedBeltPathDrive.ACTIVE_DRIVE_ROLLING_RATIO,
                passiveWheels && !leftTrackDead
        ));
        world.configureFrictionGroup(treeHandle, new FrictionGroupConfig(
                RIGHT_FRICTION_GROUP,
                rightCmdSpeedMps,
                rightBudgetN,
                activeLongMu,
                lateralMu,
                rightDriveSign != 0,
                rightSteadyMps,
                rightDriveSign,
                TrackedBeltPathDrive.ACTIVE_DRIVE_ROLLING_RATIO,
                passiveWheels && !rightTrackDead
        ));

        // 5. 1:1 SBW 双行履带总长耦合 + 求解器内 4 槽凸棱支撑行 + 收集暴露底段面片（供 postSubstep 残余路径助推）
        boolean activeDrive = !overturned && !isBraking && !passiveWheels && powered && !crestUnload
                && (Math.abs(effectiveThrottle) > 0.02 || Math.abs(steer) > 0.02);
        this.stepActiveDrive = activeDrive;
        this.stepLeftTargetMps = leftCmdSpeedMps;
        this.stepRightTargetMps = rightCmdSpeedMps;
        this.stepLeftBudgetNs = leftBudgetN * substepDt;
        this.stepRightBudgetNs = rightBudgetN * substepDt;
        this.stepLateralMu = lateralMu;
        this.stepMaxDeltaMps = Math.max(0.45, availableAccelMps2 * substepDt * 2.5);

        // 同步确保断履侧全部轮子物理碰撞箱严格处于裸轮收缩状态（防止读档或异步修改遗漏）
        setSideWheelsShrunk(true, leftTrackDead);
        setSideWheelsShrunk(false, rightTrackDead);

        if (!overturned) {
            if (!leftTrackDead) {
                this.lastLeftCrestsPacked = stepSideBeltSolverRows(
                        leftBelt, surface, wheelJointCoords, hullPos, hullRot, hullAxle, hullUp, hullForward,
                        activeDrive, leftCmdSpeedMps, leftBudgetN, lateralMu, leftDriveSign, passiveWheels, substepDt
                );
            } else {
                deactivateSideBeltRows(leftBelt);
                this.lastLeftCrestsPacked = new float[0];
            }
            if (!rightTrackDead) {
                this.lastRightCrestsPacked = stepSideBeltSolverRows(
                        rightBelt, surface, wheelJointCoords, hullPos, hullRot, hullAxle, hullUp, hullForward,
                        activeDrive, rightCmdSpeedMps, rightBudgetN, lateralMu, rightDriveSign, passiveWheels, substepDt
                );
            } else {
                deactivateSideBeltRows(rightBelt);
                this.lastRightCrestsPacked = new float[0];
            }
        } else {
            deactivateSideBeltRows(leftBelt);
            deactivateSideBeltRows(rightBelt);
            this.lastLeftCrestsPacked = new float[0];
            this.lastRightCrestsPacked = new float[0];
        }

        // 6. 高速冲坡越顶纯被动姿态/抛射抑制（平地/连续缓坡/静置严格为零）
        GroundDynamicsControl.CrestWrench crestWrench = GroundDynamicsControl.computeCrestDamping(
                totalMassKg,
                GRAVITY,
                pitchInertiaKgM2,
                hullRot,
                hullVel,
                hullAngVel,
                airborneSeconds,
                frontGrounded,
                rearGrounded,
                Math.abs(rawRise) > 0.10,
                overturned,
                externalImpulseCooldownS,
                aheadTerrainRise,
                Math.max(0.0, rawRise)
        );
        if (crestWrench != null && !crestWrench.isZero()) {
            world.addExternalForceAndTorque(treeHandle, -1, crestWrench.getForceWorld(), crestWrench.getTorqueWorld());
        }

        // 7. 炮塔与车长电摇位角度已在子步开头同步，此处无需重复查询
    }

    /**
     * 60 Hz 子步求解后钩子（1:1 复刻 SBW {@code AnimatedBeltRuntime.recordWheelContact + afterSolve + BeltPathTraction}）：
     * 1. 一次零堆分配回读全部轮地真实解出冲量（法向 / 纵向 / 侧向）；
     * 2. 喂给左右 {@code SupportMotion}（驱动下一子步实测坡度与剥离俯仰轮速）；
     * 3. 若本子步在非平地主动驱动，按椭圆摩擦锥扣除车轮已用抓地，对暴露底段面片与凸棱执行左右 2×2 交叉耦合残余路径助推。
     */
    public void postSubstep(double substepDt) {
        if (!terrainReadyThisTick || lastSubstepSlept) {
            return;
        }
        if (!world.readLinkState(treeHandle, -1, scratchRoot) || scratchRoot.isQuarantined()) {
            return;
        }
        Vec3d basePosNow = scratchRoot.position();
        if (leftBelt != null) leftBelt.supportMotion.begin(basePosNow);
        if (rightBelt != null) rightBelt.supportMotion.begin(basePosNow);

        boolean runPathTraction = stepActiveDrive && !stepOverturned && leftBelt != null && rightBelt != null
                && (!leftBelt.stepSurfaceContacts.isEmpty() || !rightBelt.stepSurfaceContacts.isEmpty()
                    || !leftBelt.stepCrestPoints.isEmpty() || !rightBelt.stepCrestPoints.isEmpty());

        TrackedBeltPathDrive.PostSolveBeltPathTraction leftPath = runPathTraction
                ? new TrackedBeltPathDrive.PostSolveBeltPathTraction(
                        leftBelt.roadLinkIndices.length + 2, stepLeftTargetMps, stepLeftBudgetNs,
                        longitudinalFriction, stepLateralMu, stepHullAxle, stepHullForward, stepMaxDeltaMps)
                : null;
        TrackedBeltPathDrive.PostSolveBeltPathTraction rightPath = runPathTraction
                ? new TrackedBeltPathDrive.PostSolveBeltPathTraction(
                        rightBelt.roadLinkIndices.length + 2, stepRightTargetMps, stepRightBudgetNs,
                        longitudinalFriction, stepLateralMu, stepHullAxle, stepHullForward, stepMaxDeltaMps)
                : null;

        int contactCount = world.readWheelContacts(treeHandle, scratchContacts);
        for (int i = 0; i < contactCount; i++) {
            WheelContactData c = scratchContacts.get(i);
            int linkIdx = c.getLinkIndex();
            if (linkIdx < 0 || linkIdx >= linkSideTag.length) continue;
            double normalNs = c.getNormalImpulseNs();
            if (normalNs <= 0.0) continue;

            int sideTag = linkSideTag[linkIdx];
            SideBeltRuntime belt = sideTag == 1 ? leftBelt : (sideTag == 2 ? rightBelt : null);
            if (belt == null) continue;

            Vec3d normal = c.normal();
            if (!c.getSupported() && Math.abs(normal.getY()) < 0.25 && normalNs > 250.0) {
                double nDotFwd = normal.dot(stepHullForward);
                if (nDotFwd < -0.50) {
                    this.wallBlockedTimerS = 0.25;
                    this.wallBlockedDirSign = 1;
                } else if (nDotFwd > 0.50) {
                    this.wallBlockedTimerS = 0.25;
                    this.wallBlockedDirSign = -1;
                }
            }
            if (c.getSupported() && normal.getY() < 0.96) {
                stepHadSlopedContact = true;
            }
            Vec3d tangent = TrackedBeltPathDrive.beltDirection(normal, stepHullAxle, stepHullForward);
            if (tangent != null && c.getSupported()) {
                belt.supportMotion.record(c.point(), tangent, normalNs);
            }
            TrackedBeltPathDrive.PostSolveBeltPathTraction path = sideTag == 1 ? leftPath : rightPath;
            if (path != null) {
                int ord = linkRoadOrdinal[linkIdx];
                path.recordWheel(ord, normalNs, c.getLongImpulseNs(), c.getLatImpulseNs(), c.getSupported() && ord >= 0);
            }
        }

        if (runPathTraction && leftPath != null && rightPath != null) {
            leftPath.includeSurfaces(leftBelt.stepSurfaceContacts);
            rightPath.includeSurfaces(rightBelt.stepSurfaceContacts);

            // 若凸棱托起车底，将少量残余能力分配到凸棱接触点助推防“骑坎”打滑
            includeCrestTraction(leftPath, leftBelt, stepLeftBudgetNs);
            includeCrestTraction(rightPath, rightBelt, stepRightBudgetNs);

            Vec3d velNow = scratchRoot.linearVelocity();
            Vec3d angVelNow = scratchRoot.angularVelocity();
            TrackedBeltPathDrive.PostSolveBeltPathTraction.TractionRequest leftReq = leftPath.buildRequest(
                    basePosNow, velNow, angVelNow, stepHullUp, totalMassKg, yawInertiaKgM2);
            TrackedBeltPathDrive.PostSolveBeltPathTraction.TractionRequest rightReq = rightPath.buildRequest(
                    basePosNow, velNow, angVelNow, stepHullUp, totalMassKg, yawInertiaKgM2);

            double scale = TrackedBeltPathDrive.PostSolveBeltPathTraction.resolveCoupledScale(
                    leftReq, rightReq, totalMassKg, yawInertiaKgM2);
            if (leftReq != null && Math.abs(leftReq.getImpulse() * scale) > 1.0e-3) {
                world.applyPointImpulse(treeHandle, -1,
                        leftReq.getDirection().times(leftReq.getImpulse() * scale), leftReq.getPoint());
            }
            if (rightReq != null && Math.abs(rightReq.getImpulse() * scale) > 1.0e-3) {
                world.applyPointImpulse(treeHandle, -1,
                        rightReq.getDirection().times(rightReq.getImpulse() * scale), rightReq.getPoint());
            }
        }
    }

    private void includeCrestTraction(
            TrackedBeltPathDrive.PostSolveBeltPathTraction path,
            SideBeltRuntime belt,
            double sideBudgetNs
    ) {
        int n = Math.min(belt.stepCrestPoints.size(), belt.stepCrestNormals.size());
        if (n <= 0) return;
        double capPerCrest = (sideBudgetNs * 0.25) / n;
        for (int i = 0; i < n; i++) {
            path.includeCrestPoint(belt.stepCrestPoints.get(i), belt.stepCrestNormals.get(i), capPerCrest);
        }
    }

    /**
     * 1:1 对齐 SBW AnimatedBeltRuntime 单侧履带 60 Hz 求解器内约束：
     * - resolveBareLoop 下沉变动 <= 1.5e-4 m 零重算缓存；
     * - 双行履带总长耦合（softBeltRow + hardBeltRow）；
     * - 最多 4 槽按 depth 降序的求解器内隐式凸棱支撑行（2 mm 接触容差，无求解器外显式硬踹脉冲！）；
     * - 采集非平地暴露底段面片供 postSubstep 执行 Post-Solve BeltPathTraction。
     */
    private float[] stepSideBeltSolverRows(
            @Nullable SideBeltRuntime belt,
            @Nullable TerrainSurfaceQuery surface,
            double[] wheelJointCoords,
            Vec3d hullPos,
            Quatd hullRot,
            Vec3d hullAxle,
            Vec3d hullUp,
            Vec3d hullForward,
            boolean activeDrive,
            double cmdSpeedMps,
            double sideBudgetN,
            double lateralMu,
            int driveSign,
            boolean passiveWheels,
            double dt
    ) {
        if (belt == null) return new float[0];
        belt.stepSurfaceContacts = List.of();
        belt.stepCrestPoints.clear();
        belt.stepCrestNormals.clear();

        for (int i = 0; i < belt.roadLinkIndices.length; i++) {
            belt.droops[i] = -wheelJointCoords[belt.roadLinkIndices[i]];
        }

        BeltTautLoop bare = belt.resolveBareLoop();
        double halfThick = padThicknessM * 0.5;
        AABB bounds = null;
        BeltProbeResult probe = BeltProbeResult.EMPTY;
        if (surface != null && !surface.isUniformFlat()) {
            bounds = BeltTerrainProbe.searchBounds(
                    belt.loopSpec, belt.droops, hullPos, hullRot,
                    belt.planeXMc, trackHalfWidthM, halfThick, 0.05
            );
            probe = BeltTerrainProbe.probeSurface(
                    belt.loopSpec, belt.droops, hullPos, hullRot,
                    belt.planeXMc, trackHalfWidthM, halfThick, CREST_CONTACT_MARGIN_M,
                    surface, bounds, belt.loopSpec.getAnchorWrapRadius(), bare
            );
        }
        BeltTautLoop loop = (probe == BeltProbeResult.EMPTY)
                ? bare
                : BeltLoopSolver.taut(belt.loopSpec, belt.droops, probe.getObstacles());

        // (a) 1:1 对齐 SBW 双行闭环履带总长耦合：
        // softBeltRow（弹性张紧）+ hardBeltRow（强力硬止挡，防止过沟悬空轮深坠撞死对岸垂直沟壁！）
        double[] grad = loop.getDroopGradient();
        double maxAbsGrad = 0.0;
        for (double g : grad) maxAbsGrad = Math.max(maxAbsGrad, Math.abs(g));
        double slack = loop.getSlack();

        if (maxAbsGrad > 1.0e-4 && slack < TrackedBeltPathDrive.BELT_LOOKAHEAD_M) {
            double[] qWeights = new double[grad.length];
            for (int i = 0; i < grad.length; i++) {
                qWeights[i] = -grad[i];
            }
            world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(
                    belt.softRowKey,
                    Vec3d.Companion.getZERO(),
                    Vec3d.Companion.getZERO(),
                    belt.roadLinkIndices,
                    qWeights,
                    -slack,
                    0.0,
                    TrackedBeltPathDrive.BELT_STRETCH_STIFFNESS_N_PER_M,
                    TrackedBeltPathDrive.BELT_STRETCH_DAMPING_NS_PER_M * 1.4,
                    0.0,
                    TrackedBeltPathDrive.BELT_MAX_TENSION_N,
                    0.25,
                    1.0e-5
            ));
            belt.softRowActive = true;

            double hardGap = slack + TrackedBeltPathDrive.BELT_HARD_STRETCH_M;
            if (slack < 0.005) {
                world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(
                        belt.hardRowKey,
                        Vec3d.Companion.getZERO(),
                        Vec3d.Companion.getZERO(),
                        belt.roadLinkIndices,
                        qWeights,
                        -hardGap,
                        0.0,
                        TrackedBeltPathDrive.BELT_STRETCH_STIFFNESS_N_PER_M * 2.4,
                        TrackedBeltPathDrive.BELT_STRETCH_DAMPING_NS_PER_M * 2.8,
                        0.0,
                        TrackedBeltPathDrive.BELT_MAX_TENSION_N * 1.6,
                        0.30,
                        1.0e-5
                ));
                belt.hardRowActive = true;
            } else if (belt.hardRowActive) {
                world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.hardRowKey));
                belt.hardRowActive = false;
            }
        } else {
            if (belt.softRowActive) {
                world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.softRowKey));
                belt.softRowActive = false;
            }
            if (belt.hardRowActive) {
                world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.hardRowKey));
                belt.hardRowActive = false;
            }
        }

        // (b) 1:1 SBW 求解器内 4 槽 × 4 行并行凸棱约束（硬法向 + 柔法向 + 切向履带驱动 + 侧向防滑）
        List<BeltCrest> allCrests = loop.getCrests();
        int usedSlots = 0;
        List<Vec3d> validCrests = new ArrayList<>(Math.max(4, allCrests.size()));
        if (!allCrests.isEmpty()) {
            List<BeltCrest> selected = allCrests.size() <= MAX_CREST_SLOTS
                    ? allCrests
                    : allCrests.stream()
                            .sorted(Comparator.comparingDouble(BeltCrest::getDepth).reversed())
                            .limit(MAX_CREST_SLOTS)
                            .toList();
            for (BeltCrest crest : selected) {
                if (usedSlots >= MAX_CREST_SLOTS) break;
                Vec3d wp = probe.worldPointOf(crest);
                if (wp == null) continue;
                int spanIdx = crest.getSpan();
                if (spanIdx < 0 || spanIdx >= loop.getSpans().size()) continue;
                BeltSpan span = loop.getSpans().get(spanIdx);
                BeltPoint along = span.getEnd().minus(span.getStart()).unitOrNull(1.0e-12);
                if (along == null) continue;
                BeltPoint inward2D = along.rightNormal();
                Vec3d inwardWorld = hullUp.times(inward2D.getY()).plus(hullForward.times(inward2D.getZ())).normalized();

                validCrests.add(wp);
                belt.stepCrestPoints.add(wp);
                belt.stepCrestNormals.add(inwardWorld);

                double gradNormalProj = 0.5;
                for (BeltVertex v : loop.getVertices()) {
                    if (v.getKind() == BeltVertexKind.CREST && v.getIndex() == spanIdx && v.getPoint().equals(crest.getPoint())) {
                        gradNormalProj = v.getGradient().dot(inward2D);
                        break;
                    }
                }
                int linkA = spanIdx <= 0 ? belt.frontGuideLink : belt.roadLinkIndices[Math.min(spanIdx - 1, belt.roadLinkIndices.length - 1)];
                int linkB = spanIdx >= belt.roadLinkIndices.length ? belt.rearGuideLink : belt.roadLinkIndices[spanIdx];

                int slot = usedSlots++;
                int baseKey = belt.crestRowBase + slot * CREST_ROWS_PER_SLOT;
                TrackedBeltPathDrive.CrestSolverRows rows = TrackedBeltPathDrive.buildSolverCrestFourRows(
                        baseKey,
                        crest,
                        wp,
                        inwardWorld,
                        hullAxle,
                        hullUp,
                        hullForward,
                        slack,
                        linkA,
                        linkB,
                        totalMassKg,
                        cmdSpeedMps,
                        sideBudgetN,
                        longitudinalFriction,
                        lateralMu,
                        driveSign,
                        passiveWheels,
                        belt.loopSpec.getAnchorWrapRadius(),
                        gradNormalProj
                );
                upsertCrestSubRow(belt, slot * CREST_ROWS_PER_SLOT, rows.getHardNormal());
                upsertCrestSubRow(belt, slot * CREST_ROWS_PER_SLOT + 1, rows.getSoftNormal());
                upsertCrestSubRow(belt, slot * CREST_ROWS_PER_SLOT + 2, rows.getTraction());
                upsertCrestSubRow(belt, slot * CREST_ROWS_PER_SLOT + 3, rows.getLateral());
            }
            // 将其余非前 4 槽但确实存在拱起的凸棱世界点也发给客户端，让 3D 履带完整贴合所有起伏点
            if (allCrests.size() > MAX_CREST_SLOTS) {
                for (BeltCrest crest : allCrests) {
                    if (validCrests.size() >= 10) break;
                    Vec3d wp = probe.worldPointOf(crest);
                    if (wp != null && !validCrests.contains(wp)) {
                        validCrests.add(wp);
                    }
                }
            }
        }
        // 清理未占用的凸棱槽位全部 4 行
        for (int slot = usedSlots; slot < MAX_CREST_SLOTS; slot++) {
            for (int r = 0; r < CREST_ROWS_PER_SLOT; r++) {
                int idx = slot * CREST_ROWS_PER_SLOT + r;
                if (belt.crestRowActive[idx]) {
                    world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.crestRowBase + idx));
                    belt.crestRowActive[idx] = false;
                }
            }
        }

        // (c) 采集暴露底段面片供 postSubstep 执行 Post-Solve BeltPathTraction
        if (surface != null && !surface.isUniformFlat() && bounds != null) {
            List<BeltSurfaceContact> contacts = belt.surfaceProbe.collect(
                    surface, bounds, loop, hullPos, hullAxle, hullUp, hullForward,
                    belt.planeXMc, trackHalfWidthM, halfThick, CREST_CONTACT_MARGIN_M
            );
            if (activeDrive) {
                belt.stepSurfaceContacts = contacts;
            }
            // 同步暴露底段贴合真实斜坡的世界点给客户端（上限 12 点），彻底取代客户端扫未建坡原版方块！
            for (BeltSurfaceContact c : contacts) {
                if (validCrests.size() >= 12) break;
                validCrests.add(c.getPoint());
            }
        }

        float[] packedCrests = new float[validCrests.size() * 3];
        for (int i = 0; i < validCrests.size(); i++) {
            Vec3d p = validCrests.get(i);
            packedCrests[i * 3] = (float) p.getX();
            packedCrests[i * 3 + 1] = (float) p.getY();
            packedCrests[i * 3 + 2] = (float) p.getZ();
        }
        return packedCrests;
    }

    private void upsertCrestSubRow(SideBeltRuntime belt, int subIdx, PointWeightedRowSpec row) {
        boolean active = row.getMinForceN() != 0.0 || row.getMaxForceN() != 0.0;
        if (active || belt.crestRowActive[subIdx]) {
            world.upsertPointWeightedRow(treeHandle, row);
            belt.crestRowActive[subIdx] = active;
        }
    }

    private void deactivateSideBeltRows(@Nullable SideBeltRuntime belt) {
        if (belt == null) return;
        belt.stepSurfaceContacts = List.of();
        belt.stepCrestPoints.clear();
        belt.stepCrestNormals.clear();
        if (belt.softRowActive) {
            world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.softRowKey));
            belt.softRowActive = false;
        }
        if (belt.hardRowActive) {
            world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.hardRowKey));
            belt.hardRowActive = false;
        }
        for (int idx = 0; idx < belt.crestRowActive.length; idx++) {
            if (belt.crestRowActive[idx]) {
                world.upsertPointWeightedRow(treeHandle, new PointWeightedRowSpec(belt.crestRowBase + idx));
                belt.crestRowActive[idx] = false;
            }
        }
    }

    @Nullable
    private LivingEntity resolveDriver() {
        // 多人真实车组优先由独立 driver 驾驶舱位操控；若 driver 座位无人则无缝回退给 1 号主控位，完美兼顾单人边开边打
        var driverSeat = vehicle.getPartUnit("driver").orElse(null);
        if (driverSeat != null && driverSeat.getOwner() != null) {
            return driverSeat.getOwner();
        }
        LivingEntity driver = vehicle.getDriver();
        if (driver != null) return driver;
        List<Entity> passengers = vehicle.getPassengers();
        if (!passengers.isEmpty() && passengers.get(0) instanceof LivingEntity le) {
            return le;
        }
        return null;
    }

    public void syncAfterStep(long serverTick) {
        // 百车深度休眠 O(1) 零 JNI 快速通道：本 tick 确定休眠且非 2 Hz 错峰心跳 tick 且血量未变时直接返回！
        if (fastSleepingThisTick
                && hasSyncedState
                && !moduleHealth.isCookingOff()
                && vehicle.getPassengers().isEmpty()
                && Math.abs(vehicle.getHealth() - lastSyncedHullHp) <= 1.0e-3f
                && !shouldSendStatePacketThisTick(true, false, false, serverTick, vehicle.getId())) {
            return;
        }
        if (!world.readLinkState(treeHandle, -1, scratchRoot) || scratchRoot.isQuarantined()) {
            return;
        }
        Vec3d comPos = scratchRoot.position();
        Quatd rot = scratchRoot.rotation();
        Vec3d vel = scratchRoot.linearVelocity();
        Vec3d angVel = scratchRoot.angularVelocity();
        Vec3d entityOrigin = comPos.minus(rot.rotate(hullCenterMc));

        // 20 Hz 同步 Squad 总血量 + 模块化血量（推进 20 s 弹药架起火 Cook-off；持续特效全面迁移至客户端 LumenFX）
        boolean wasCookingBeforeTick = moduleHealth.isCookingOff();
        moduleHealth.syncHullHealthFromEntity(vehicle.getHealth(), vehicle.getMaxHealth());
        float cookOffDmg = moduleHealth.stepCookOffTick(0.05);
        if (cookOffDmg > 0.0f && !vehicle.isDestroyed()) {
            float nextHp = Math.max(0.0f, vehicle.getHealth() - cookOffDmg);
            vehicle.setHealth(nextHp);
            if (nextHp <= 0.0f && wasCookingBeforeTick) {
                Vec3d turretWorld = entityOrigin.plus(rot.rotate(toMcLocal(config.turret().turretPivot())));
                YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                        vehicle.getId(),
                        ClientVehicleVfxEventPacket.EventType.AMMO_DETONATION_TOSS,
                        turretWorld.getX(), turretWorld.getY(), turretWorld.getZ(),
                        0f, 1f, 0f, 1.35f, 0f,
                        (int) (serverTick ^ (vehicle.getId() * 31L))
                ));
            }
        }

        // 20 Hz 从 Rapier 多体关节回读真实物理稳定器求解出的炮塔方向角与高低俯仰角，双向写回 YWZJ 炮塔部件
        if (stabilizerAnchored && !lastSubstepSlept) {
            if (world.readLinkState(treeHandle, turretLinkIndex, scratchLink) && !scratchLink.isQuarantined()) {
                measuredTurretYawRad = wrapRadSigned(scratchLink.getJointCoord());
            }
            if (world.readLinkState(treeHandle, cradleLinkIndex, scratchLink) && !scratchLink.isQuarantined()) {
                measuredBarrelPitchRad = Math.max(
                        physicalStabilizer.getPitchMinRad(),
                        Math.min(physicalStabilizer.getPitchMaxRad(), scratchLink.getJointCoord())
                );
            }
            RotatableUnit<?> turretPartSync = findTurretPart();
            if (turretPartSync != null && !turretPartSync.isDestroyed()) {
                float physYDeg = (float) -Math.toDegrees(measuredTurretYawRad);
                float physXDeg = (float) Math.toDegrees(measuredBarrelPitchRad);
                turretPartSync.setYRot(physYDeg);
                turretPartSync.setXRot(physXDeg);
                turretPartSync.updateRot();
            }
        }

        boolean stabOn = isEffectiveStabilizerActive();
        byte packedFlags = moduleHealth.packStatusFlags(stabOn);
        float recoilM = (float) getBarrelRecoilM();
        int moduleHash = (moduleHealth.getEnginePct() << 24)
                ^ (moduleHealth.getLeftTrackPct() << 16)
                ^ (moduleHealth.getRightTrackPct() << 8)
                ^ (moduleHealth.getTurretPct() << 4)
                ^ moduleHealth.getAmmoRackPct();
        boolean hasPassengers = !vehicle.getPassengers().isEmpty();
        boolean stateDirty = !hasSyncedState
                || wasCookingBeforeTick
                || cookOffDmg > 0.0f
                || Math.abs(entityOrigin.getX() - lastSyncedX) > 1.0e-4
                || Math.abs(entityOrigin.getY() - lastSyncedY) > 1.0e-4
                || Math.abs(entityOrigin.getZ() - lastSyncedZ) > 1.0e-4
                || Math.abs((float) measuredTurretYawRad - lastSyncedTurretYaw) > 1.0e-3f
                || Math.abs((float) measuredBarrelPitchRad - lastSyncedBarrelPitch) > 1.0e-3f
                || Math.abs((float) measuredCommanderYawRad - lastSyncedCmdYaw) > 1.0e-3f
                || Math.abs((float) measuredCommanderPitchRad - lastSyncedCmdPitch) > 1.0e-3f
                || Math.abs(moduleHealth.getHullHp() - lastSyncedHullHp) > 1.0e-3f
                || Math.abs(recoilM - lastSyncedRecoilM) > 1.0e-4f
                || engineState.getState() != lastSyncedEngineState
                || packedFlags != lastSyncedFlags
                || moduleHash != lastSyncedModuleHash;

        // 休眠稳态（无人且无位移/无受击/无转炮塔）：跳过重复 setPos / updateOBBs / EntityData 写回，省掉 100 车 2000 次/秒 OBB 重建！
        if (!lastSubstepSlept || stateDirty) {
            localTerrain.publishIntegratedPose(comPos, rot, vel);

            Vec3d fwd = rot.rotate(Vec3d.Companion.getUNIT_Z());
            Vec3d right = rot.rotate(Vec3d.Companion.getUNIT_X());
            Vec3d up = rot.rotate(Vec3d.Companion.getUNIT_Y());
            float yawDeg = (float) Math.toDegrees(Math.atan2(-fwd.getX(), fwd.getZ()));
            float pitchDeg = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, fwd.getY()))));
            float rollDeg = (float) Math.toDegrees(Math.atan2(right.getY(), up.getY()));

            Vec3d ywzjEntityPos = toYwzjEntityPos(entityOrigin, rot, vehicle.centerOffset);
            vehicle.setPos(ywzjEntityPos.getX(), ywzjEntityPos.getY(), ywzjEntityPos.getZ());
            vehicle.setDeltaMovement(vel.getX() / 20.0, vel.getY() / 20.0, vel.getZ() / 20.0);
            vehicle.setOnGround(lastGroundedCount > 0);
            vehicle.setYRot(yawDeg);
            vehicle.setXRot(pitchDeg);
            vehicle.setZRot(rollDeg);
            try {
                vehicle.updateOBBs();
            } catch (Throwable ignored) {
            }

            float forwardPerTick = (float) (vel.dot(fwd) / 20.0);
            float turnDegPerTick = (float) Math.toDegrees(-angVel.getY() / 20.0);
            try {
                if (TrackedVehicle.FORWARD_SPEED != null) {
                    vehicle.getEntityData().set(TrackedVehicle.FORWARD_SPEED, forwardPerTick);
                }
                if (TrackedVehicle.TURN_SPEED != null) {
                    vehicle.getEntityData().set(TrackedVehicle.TURN_SPEED, turnDegPerTick);
                }
            } catch (Throwable ignored) {
            }
        }

        // 20 Hz 同步服务端真实 Rapier 物理体断履链位姿（静止休眠 0 带宽）
        syncBrokenTrackChainPacket(leftBrokenChain, false);
        syncBrokenTrackChainPacket(rightBrokenChain, false);

        // 100+ 载具网络优化：活跃态/有乘客/状态变化当 tick 20 Hz 瞬时满频发送；休眠稳态按实体 ID 错峰 2 Hz 保活（带宽 -90%，起步 0 ms 唤醒！）
        if (!shouldSendStatePacketThisTick(lastSubstepSlept, stateDirty, hasPassengers, serverTick, vehicle.getId())) {
            return;
        }

        float[] wheelOffsets;
        if (lastSubstepSlept && hasSampledWheelOffsets) {
            wheelOffsets = cachedWheelOffsets.clone();
        } else {
            wheelOffsets = new float[wheelCount];
            for (int i = 0; i < wheelCount; i++) {
                if (world.readLinkState(treeHandle, i, scratchLink)) {
                    float q = (float) scratchLink.getJointCoord();
                    wheelOffsets[i] = q;
                    cachedWheelOffsets[i] = q;
                    hasSampledWheelOffsets = true;
                } else {
                    wheelOffsets[i] = cachedWheelOffsets[i];
                }
            }
        }

        hasSyncedState = true;
        lastSyncedX = entityOrigin.getX();
        lastSyncedY = entityOrigin.getY();
        lastSyncedZ = entityOrigin.getZ();
        lastSyncedTurretYaw = (float) measuredTurretYawRad;
        lastSyncedBarrelPitch = (float) measuredBarrelPitchRad;
        lastSyncedCmdYaw = (float) measuredCommanderYawRad;
        lastSyncedCmdPitch = (float) measuredCommanderPitchRad;
        lastSyncedHullHp = moduleHealth.getHullHp();
        lastSyncedRecoilM = recoilM;
        lastSyncedEngineState = engineState.getState();
        lastSyncedFlags = packedFlags;
        lastSyncedModuleHash = moduleHash;

        ClientTrackedStatePacket pkt = new ClientTrackedStatePacket(
                vehicle.getId(), serverTick,
                entityOrigin.getX(), entityOrigin.getY(), entityOrigin.getZ(),
                (float) rot.getX(), (float) rot.getY(), (float) rot.getZ(), (float) rot.getW(),
                (float) vel.getX(), (float) vel.getY(), (float) vel.getZ(),
                (float) measuredTurretYawRad, (float) measuredBarrelPitchRad,
                (float) leftTrackTravelM, (float) rightTrackTravelM,
                (float) lastLeftSpeedMps, (float) lastRightSpeedMps,
                lastWheelGroundedMask,
                wheelOffsets,
                lastLeftCrestsPacked,
                lastRightCrestsPacked,
                recoilM,
                engineState.getState(),
                engineState.getStartProgress(),
                engineState.getRpmNormalized(),
                (byte) transmission.getCurrentGear(),
                moduleHealth.getHullHp(),
                moduleHealth.getHullMaxHp(),
                moduleHealth.getEnginePct(),
                moduleHealth.getLeftTrackPct(),
                moduleHealth.getRightTrackPct(),
                moduleHealth.getTurretPct(),
                moduleHealth.getAmmoRackPct(),
                packedFlags,
                (float) measuredCommanderYawRad,
                (float) measuredCommanderPitchRad
        );
        YwzjPhysNetwork.sendToTracking(vehicle, pkt);
        if (hasPassengers && (serverTick & 3L) == 0L) ClientCrewAmmoPacket.sync(vehicle);
    }

    @Nullable
    public DebugVehicleBodiesPacket buildDebugBodiesPacket() {
        if (!world.readLinkState(treeHandle, -1, scratchRoot) || scratchRoot.isQuarantined()) {
            return null;
        }
        Vec3d rootPos = scratchRoot.position();
        Quatd rootRot = scratchRoot.rotation();

        float[] hullBox = packObb(rootPos, rootRot, hullHalfExtentsMc);

        int totalRollers = wheelCount + fixedRollerLinkIndices.size();
        int stride = DebugVehicleBodiesPacket.FLOATS_PER_WHEEL_CYLINDER;
        float[] cylinders = new float[totalRollers * stride];
        int cursor = 0;
        for (int i = 0; i < wheelCount; i++) {
            if (world.readLinkState(treeHandle, i, scratchLink)) {
                cursor = writeCylinder(cylinders, cursor, scratchLink, wheelContactRadii.get(i).floatValue(), (float) trackHalfWidthM);
            }
        }
        for (int i = 0; i < fixedRollerLinkIndices.size(); i++) {
            int linkIdx = fixedRollerLinkIndices.get(i);
            if (world.readLinkState(treeHandle, linkIdx, scratchLink)) {
                cursor = writeCylinder(cylinders, cursor, scratchLink, fixedRollerRadii.get(i).floatValue(), (float) trackHalfWidthM);
            }
        }
        float[] trimmed = cursor == cylinders.length ? cylinders : Arrays.copyOf(cylinders, cursor);
        return new DebugVehicleBodiesPacket(vehicle.getId(), false, hullBox, new float[0], new float[0], trimmed);
    }

    private static int writeCylinder(float[] dst, int cursor, LinkPoseState link, float radius, float halfWidth) {
        Vec3d p = link.position();
        Quatd q = link.rotation();
        dst[cursor++] = (float) p.getX();
        dst[cursor++] = (float) p.getY();
        dst[cursor++] = (float) p.getZ();
        dst[cursor++] = (float) q.getX();
        dst[cursor++] = (float) q.getY();
        dst[cursor++] = (float) q.getZ();
        dst[cursor++] = (float) q.getW();
        dst[cursor++] = radius;
        dst[cursor++] = halfWidth;
        dst[cursor++] = link.isGrounded() ? 1.0f : 0.0f;
        return cursor;
    }

    private static float[] packObb(Vec3d pos, Quatd rot, Vec3d halfExtents) {
        return new float[]{
                (float) pos.getX(), (float) pos.getY(), (float) pos.getZ(),
                (float) rot.getX(), (float) rot.getY(), (float) rot.getZ(), (float) rot.getW(),
                (float) halfExtents.getX(), (float) halfExtents.getY(), (float) halfExtents.getZ()
        };
    }

    public static final int WEAPON_VFX_MAIN_APFSDS = 0;
    public static final int WEAPON_VFX_MAIN_HE_HEAT = 1;
    public static final int WEAPON_VFX_MACHINE_GUN = 2;
    public static final int WEAPON_VFX_SMOKE_LAUNCHER = 3;

    /**
     * 双端安全（零 client 依赖、零车型硬编码）的武器开火特效分类器：
     * 0=APFSDS 主炮, 1=HEAT/HE/HESH 主炮, 2=7.62/12.7mm 同轴或顶置机枪, 3=炮塔烟幕弹发射器。
     */
    public static int classifyWeaponVfxCode(
            @Nullable ResourceLocation weaponId,
            double caliberMm,
            boolean drivesBarrelSlide
    ) {
        String path = weaponId != null ? weaponId.getPath().toLowerCase(java.util.Locale.ROOT) : "";
        if (path.contains("smoke") || path.contains("decoy") || path.contains("tucha") || path.contains("chaff")) {
            return WEAPON_VFX_SMOKE_LAUNCHER;
        }
        if (caliberMm > 0.0 && caliberMm < 50.0) {
            return WEAPON_VFX_MACHINE_GUN;
        }
        if (caliberMm <= 0.0 && !drivesBarrelSlide) {
            if (path.contains("coax") || path.contains("rws") || path.contains("762") || path.contains("127")
                    || path.contains("7.62") || path.contains("12.7") || path.contains("14.5")
                    || path.contains("mg") || path.contains("gun_") || path.contains("autocannon")) {
                return WEAPON_VFX_MACHINE_GUN;
            }
        }
        boolean explicitAp = path.contains("apfsds") || path.contains("sabot") || path.contains("apds")
                || path.endsWith("_ap") || path.contains("_ap_");
        if (!explicitAp && (path.contains("heat") || path.contains("hesh") || path.contains("frag")
                || path.contains("_he_") || path.endsWith("_he") || path.contains("high_explosive"))) {
            return WEAPON_VFX_MAIN_HE_HEAT;
        }
        return WEAPON_VFX_MAIN_APFSDS;
    }

    public void applyWeaponRecoil(@Nullable ResourceLocation weaponId) {
        queueWeaponRecoil(weaponId, -1.0, -1.0, -1.0, null, null);
    }

    public void queueWeaponRecoil(
            @Nullable ResourceLocation weaponId,
            double fallbackCaliberMm,
            double fallbackVelocityBlocksPerTick,
            double fallbackRecoil
    ) {
        queueWeaponRecoil(weaponId, fallbackCaliberMm, fallbackVelocityBlocksPerTick, fallbackRecoil, null, null);
    }

    /**
     * 线程安全入队一次武器开火事件（物理后坐 + GHPC 全武器分级开火特效）：
     * - 无论武器是否配置了物理后坐力（例如零后坐烟幕弹发射器、同轴 7.62mm 或车长 12.7mm RWS 机枪），
     *   均先精准广播对应的主炮 APFSDS / HEAT-HE-HESH、机枪枪口焰或烟幕弹发射筒爆闪特效；
     * - 随后按 `weapons_recoil[weaponId]` 或 SBW 预封装公式向 60 Hz 物理驻退复进机与车体炮耳注入真实后坐力。
     */
    public void queueWeaponRecoil(
            @Nullable ResourceLocation weaponId,
            double fallbackCaliberMm,
            double fallbackVelocityBlocksPerTick,
            double fallbackRecoil,
            @Nullable Vec3 weaponBoltPosWorld,
            @Nullable Vec3 weaponFireDirWorld
    ) {
        WeaponRecoilSpec recoilSpec = config.getWeaponRecoil(weaponId);
        if (recoilSpec == null && fallbackCaliberMm > 0.0 && fallbackRecoil > 0.0) {
            double velMs = fallbackVelocityBlocksPerTick > 0.0
                    ? Math.max(15.0, Math.min(1800.0, fallbackVelocityBlocksPerTick * 65.0))
                    : (fallbackCaliberMm >= 90.0 ? 1650.0 : 850.0);
            boolean drivesSlide = fallbackCaliberMm >= 50.0;
            recoilSpec = new WeaponRecoilSpec(
                    fallbackRecoil, fallbackCaliberMm, velMs, -1.0, 1.25,
                    WeaponRecoilFormula.MAX_SHOT_IMPULSE_NS, drivesSlide, -1.0
            );
        }

        Quatd hullRot = spawnTransform.getRotation();
        Vec3d hullPos = spawnTransform.getPosition();
        if (world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            hullPos = scratchRoot.position();
            hullRot = scratchRoot.rotation();
        }

        TrackedPhysicsConfig.TurretConfig tc = config.turret();
        RotatableUnit<?> turretPart = findTurretPart();
        double yawRad = turretPart != null ? Math.toRadians(-turretPart.getYRot()) : measuredTurretYawRad;
        double pitchRad = turretPart != null ? Math.toRadians(turretPart.getXRot()) : measuredBarrelPitchRad;
        Vec3d fireDirWorld = null;
        if (weaponFireDirWorld != null && weaponFireDirWorld.lengthSqr() > 1.0e-6) {
            fireDirWorld = new Vec3d(weaponFireDirWorld.x, weaponFireDirWorld.y, weaponFireDirWorld.z).normalized();
        }
        if (fireDirWorld == null && turretPart != null) {
            Vec3 wv = turretPart.worldVec(turretPart.getXRot(), turretPart.getYRot());
            if (wv != null && wv.lengthSqr() > 1.0e-6) {
                fireDirWorld = new Vec3d(wv.x, wv.y, wv.z).normalized();
            }
        }
        var barrelMuzzlePair = BedrockBoneObbAligner.INSTANCE.computeBarrelAndMuzzleTransform(
                new Transformd(hullPos, hullRot),
                toMcLocal(tc.turretPivot()).minus(hullCenterMc),
                yawRad,
                toMcLocal(tc.barrelPivot()).minus(toMcLocal(tc.turretPivot())),
                pitchRad,
                toMcLocal(tc.muzzleOffset())
        );
        if (fireDirWorld == null) {
            fireDirWorld = barrelMuzzlePair.getSecond().getRotation().rotate(Vec3d.Companion.getUNIT_Z()).normalized();
        }

        // 1. 广播 GHPC 全武器分级开火特效（主炮 APFSDS/HEAT-HE-HESH、7.62/12.7mm 机枪、烟幕弹发射器）
        double effectiveCalMm = recoilSpec != null && recoilSpec.getCaliberMm() > 0.0
                ? recoilSpec.getCaliberMm()
                : fallbackCaliberMm;
        boolean drivesBarrelSlide = recoilSpec != null ? recoilSpec.getDrivesBarrelSlide() : (effectiveCalMm >= 50.0);
        int vfxClass = classifyWeaponVfxCode(weaponId, effectiveCalMm, drivesBarrelSlide);

        if (vfxClass == WEAPON_VFX_SMOKE_LAUNCHER) {
            // 炮塔两侧烟幕弹发射筒底火爆闪 + 浓白发射烟柱
            if (weaponBoltPosWorld != null) {
                YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                        vehicle.getId(),
                        ClientVehicleVfxEventPacket.EventType.SMOKE_LAUNCHER_POP,
                        weaponBoltPosWorld.x, weaponBoltPosWorld.y, weaponBoltPosWorld.z,
                        (float) fireDirWorld.getX(), (float) Math.max(0.42, fireDirWorld.getY() + 0.45), (float) fireDirWorld.getZ(),
                        1.15f, 81.0f, WEAPON_VFX_SMOKE_LAUNCHER
                ));
            } else {
                Vec3d entityOrigin = hullPos.minus(hullRot.rotate(hullCenterMc));
                double cosY = Math.cos(yawRad);
                double sinY = Math.sin(yawRad);
                double turretHalfW = Math.max(0.95, config.chassis().halfExtents().getX() * 0.68);
                double ty = tc.turretPivot().getY() + 0.52;
                double tz = tc.turretPivot().getZ() + 0.55;
                for (int side = -1; side <= 1; side += 2) {
                    double lx = side * turretHalfW;
                    double rx = lx * cosY + tz * sinY;
                    double rz = -lx * sinY + tz * cosY;
                    Vec3d tubeWorld = entityOrigin.plus(hullRot.rotate(new Vec3d(rx, ty, rz)));
                    double dxL = side * 0.38 * cosY + 0.85 * sinY;
                    double dzL = -side * 0.38 * sinY + 0.85 * cosY;
                    Vec3d dirWorld = hullRot.rotate(new Vec3d(dxL, 0.55, dzL)).normalized();
                    YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                            vehicle.getId(),
                            ClientVehicleVfxEventPacket.EventType.SMOKE_LAUNCHER_POP,
                            tubeWorld.getX(), tubeWorld.getY(), tubeWorld.getZ(),
                            (float) dirWorld.getX(), (float) dirWorld.getY(), (float) dirWorld.getZ(),
                            1.10f, 81.0f, WEAPON_VFX_SMOKE_LAUNCHER
                    ));
                }
            }
        } else if (vfxClass == WEAPON_VFX_MACHINE_GUN) {
            Vec3d mgPos = weaponBoltPosWorld != null
                    ? new Vec3d(weaponBoltPosWorld.x, weaponBoltPosWorld.y, weaponBoltPosWorld.z)
                    : barrelMuzzlePair.getFirst().getPosition().plus(fireDirWorld.times(1.35));
            float calMm = (float) (effectiveCalMm > 0.0 ? effectiveCalMm : 7.62);
            float mgIntensity = calMm >= 11.0f ? 1.28f : 0.88f;
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.MG_MUZZLE_FLASH,
                    mgPos.getX(), mgPos.getY(), mgPos.getZ(),
                    (float) fireDirWorld.getX(), (float) fireDirWorld.getY(), (float) fireDirWorld.getZ(),
                    mgIntensity, calMm, WEAPON_VFX_MACHINE_GUN
            ));
        } else if (drivesBarrelSlide || effectiveCalMm >= 50.0) {
            Vec3d muzzlePos = barrelMuzzlePair.getSecond().getPosition();
            float calMm = (float) Math.max(75.0, effectiveCalMm > 0.0 ? effectiveCalMm : 120.0);
            float intensity = Math.max(0.85f, Math.min(1.65f, calMm / 115.0f));
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.MUZZLE_BLAST_DUST,
                    muzzlePos.getX(), muzzlePos.getY(), muzzlePos.getZ(),
                    (float) fireDirWorld.getX(), (float) fireDirWorld.getY(), (float) fireDirWorld.getZ(),
                    intensity, calMm, vfxClass
            ));
        }

        // 2. 注入 SBW 同源 60 Hz 物理后坐力（若当前武器带有有效后坐力配置）
        if (recoilSpec == null) return;

        double impulseNs = WeaponRecoilFormula.computeShotImpulseNs(
                recoilSpec, config.recoilFactor(), derivedBarrelRecoil
        );
        if (!Double.isFinite(impulseNs) || impulseNs <= 1.0e-3) return;

        Quatd invHullRot = new Quatd(-hullRot.getX(), -hullRot.getY(), -hullRot.getZ(), hullRot.getW()).normalized();
        Vec3d fireDirHullLocal = invHullRot.rotate(fireDirWorld).normalized();
        pendingRecoils.offer(new PendingRecoil(impulseNs, fireDirHullLocal, recoilSpec.getDrivesBarrelSlide()));
        externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.0);
        requestPhysicsWake();
    }

    /** 将角度差折叠到 (-π, +π]，彻底杜绝 ±180° 处 2π 整圈跳变。 */
    public static double wrapRadSigned(double rad) {
        if (!Double.isFinite(rad)) return 0.0;
        double wrapped = rad % (2.0 * Math.PI);
        if (wrapped > Math.PI) wrapped -= 2.0 * Math.PI;
        if (wrapped <= -Math.PI) wrapped += 2.0 * Math.PI;
        return wrapped;
    }

    /** 将折叠目标角展开至距离连续参考角 referenceRad 最短圆弧的等价角，避免 Rapier 无界 REVOLUTE 伺服倒甩 360°。 */
    public static double unwrapAngleNear(double referenceRad, double wrappedTargetRad) {
        if (!Double.isFinite(referenceRad) || !Double.isFinite(wrappedTargetRad)) {
            return Double.isFinite(referenceRad) ? referenceRad : 0.0;
        }
        return referenceRad + wrapRadSigned(wrappedTargetRad - referenceRad);
    }

    /**
     * 60 Hz 物理双轴火炮稳定器 + 多体驻退复进器步进：
     * 1. 读取 Rapier 方向机/高低机真实连续关节角；
     * 2. 通过 {@link PhysicalGunStabilizer} 计算世界惯性锁定目标角与 2 轴陀螺仪反向前馈角速度（稳定器关闭时锁定车体局部角）；
     * 3. 经 {@code world.setRevoluteServo} 向多体关节施加真实电驱/液压伺服扭矩（带机械限位与车体反作用力矩）；
     * 4. 将主炮开火驻退冲量经复进器分段传递至耳轴与底盘悬挂。
     */
    private void stepWeaponRecoilSubstep(double substepDt, Quatd hullRot, Vec3d hullAngVelWorld) {
        if (substepDt <= 1.0e-6) return;

        double currentTurretQ = world.readLinkState(treeHandle, turretLinkIndex, scratchLink)
                ? scratchLink.getJointCoord()
                : measuredTurretYawRad;
        double currentCradleQ = world.readLinkState(treeHandle, cradleLinkIndex, scratchLink)
                ? scratchLink.getJointCoord()
                : measuredBarrelPitchRad;

        boolean effectiveStab = isEffectiveStabilizerActive();
        boolean hasTurretPower = !vehicle.isDestroyed() && engineState.isRunning();
        double damageScale = moduleHealth.getTurretTraverseScale();

        PhysicalGunStabilizer.ServoCommand cmd = physicalStabilizer.step(
                effectiveStab,
                hasTurretPower,
                damageScale,
                hullRot,
                hullAngVelWorld,
                currentTurretQ,
                currentCradleQ,
                substepDt
        );

        // 战损或无电时按真实物理降级最大输出力矩，体现液压/电驱动受损滞后感
        double torqueScale = hasTurretPower ? Math.max(0.22, damageScale) : 0.35;
        world.setRevoluteServo(
                treeHandle, turretLinkIndex,
                cmd.continuousYawTargetRad(), cmd.yawTargetVelRadPerSec(),
                turretServoStiffness, turretServoDamping, turretServoMaxTorque * torqueScale
        );
        world.setRevoluteServo(
                treeHandle, cradleLinkIndex,
                cmd.pitchTargetRad(), cmd.pitchTargetVelRadPerSec(),
                cradleServoStiffness, cradleServoDamping, cradleServoMaxTorque * torqueScale
        );

        measuredTurretYawRad = wrapRadSigned(currentTurretQ);
        measuredBarrelPitchRad = Math.max(
                physicalStabilizer.getPitchMinRad(),
                Math.min(physicalStabilizer.getPitchMaxRad(), currentCradleQ)
        );

        if (pendingRecoils.isEmpty() && !recuperator.isActive()) return;
        if (!world.readLinkState(treeHandle, cradleLinkIndex, scratchLink) || scratchLink.isQuarantined()) return;
        Vec3d trunnion = scratchLink.position();
        PendingRecoil event;
        while ((event = pendingRecoils.poll()) != null) {
            if (event.drivesBarrelSlide()) {
                recuperator.kick(event.impulseNs(), event.fireDirHullLocal());
            } else {
                applyTrunnionImpulse(hullRot, trunnion, event.fireDirHullLocal(), event.impulseNs());
            }
        }
        double absorbedNs = recuperator.step(substepDt);
        if (Math.abs(absorbedNs) > 1.0e-6) {
            applyTrunnionImpulse(hullRot, trunnion, recuperator.getActiveFireDirHullLocal(), absorbedNs);
        }
    }

    /** 切换玩家物理双轴火炮稳定器开关，并无缝锚定当前物理炮管姿态防止跳变。 */
    public void requestToggleStabilizer() {
        this.stabilizerEnabled = !this.stabilizerEnabled;
        this.stabilizerToggleDirty = true;
        this.externalImpulseCooldownS = Math.max(this.externalImpulseCooldownS, 0.5);
        requestPhysicsWake();
        if (world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            double curYaw = world.readLinkState(treeHandle, turretLinkIndex, scratchLink)
                    ? wrapRadSigned(scratchLink.getJointCoord())
                    : measuredTurretYawRad;
            double curPitch = world.readLinkState(treeHandle, cradleLinkIndex, scratchLink)
                    ? scratchLink.getJointCoord()
                    : measuredBarrelPitchRad;
            physicalStabilizer.anchorToCurrentPose(scratchRoot.rotation(), curYaw, curPitch);
        }
    }

    public boolean isStabilizerEnabled() {
        return stabilizerEnabled;
    }

    /** 稳定器真正生效的条件：玩家开启 + 未摧毁 + 引擎运行供电 + 炮塔环未瘫痪。 */
    public boolean isEffectiveStabilizerActive() {
        return stabilizerEnabled
                && !vehicle.isDestroyed()
                && engineState.isRunning()
                && !moduleHealth.isTurretDisabled();
    }

    private void applyTrunnionImpulse(Quatd hullRot, Vec3d point, Vec3d fireDirection, double impulseNs) {
        Vec3d reaction = hullRot.rotate(fireDirection).times(-impulseNs);
        world.applyPointImpulse(treeHandle, cradleLinkIndex, reaction, point);
    }

    public double getBarrelRecoilM() {
        return recuperator.getPositionM();
    }

    // ---- Squad 引擎状态机接口 ----

    public VehicleEngineState engineState() {
        return engineState;
    }

    public boolean isSyncingEngineEntityFlag() {
        return syncingEngineEntityFlag;
    }

    public void requestToggleEngine() {
        engineState.requestToggle();
        externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 0.40);
        requestPhysicsWake();
    }

    public void setEngineCommand(boolean on) {
        engineState.setUserCommandedOn(on);
        externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 0.40);
        requestPhysicsWake();
    }

    private void handleEngineSoundCue(VehicleEngineState.SoundCue cue) {
        if (cue == VehicleEngineState.SoundCue.NONE) return;
        try {
            SoundEvent sound = cue == VehicleEngineState.SoundCue.ENGINE_START
                    ? vehicle.getEngineStartSound()
                    : vehicle.getEngineStopSound();
            if (sound != null) {
                level.playSound(
                        null,
                        vehicle.getX(), vehicle.getY() + 1.0, vehicle.getZ(),
                        sound, SoundSource.NEUTRAL, 2.2f, 1.0f
                );
            }
        } catch (Throwable ignored) {
        }
    }

    private void syncEngineFlagsToEntity() {
        boolean entityOnWanted = engineState.isRunning() || engineState.isStarting();
        if (vehicle.isEngineOn() != entityOnWanted) {
            syncingEngineEntityFlag = true;
            try {
                vehicle.toggleEngine(entityOnWanted);
            } catch (Throwable ignored) {
            } finally {
                syncingEngineEntityFlag = false;
            }
        }
        try {
            // YWZJ 原生 TrackedVehicle.tickSound() 以 0..100 标尺的 60.0f 为界切换怠速/行驶轰鸣音：
            // 怠速（rpm≈0.25）映射至 ~52 <= 60 稳播 engine_idle，给油/行驶（rpm>0.38）平滑跃过 60 切至浑厚 engine_run 并按转速调音高。
            float ywzjEngineSpeed = engineState.isRunning()
                    ? (36.0f + Math.max(0.0f, Math.min(1.0f, engineState.getRpmNormalized())) * 64.0f)
                    : (engineState.isStarting() ? (engineState.getStartProgress() * 48.0f) : 0.0f);
            boolean speedChanged = Float.isNaN(lastSyncedYwzjEngineSpeed)
                    || (ywzjEngineSpeed == 0.0f && lastSyncedYwzjEngineSpeed != 0.0f)
                    || Math.abs(ywzjEngineSpeed - lastSyncedYwzjEngineSpeed) > 0.25f;
            if (speedChanged) {
                lastSyncedYwzjEngineSpeed = ywzjEngineSpeed;
                vehicle.setEngineSpeed(ywzjEngineSpeed);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- Squad 模块化载具血量与受击/维修接口 ----

    public VehicleModuleHealth moduleHealth() {
        return moduleHealth;
    }

    public VehicleModuleHealth.DamageOutcome applyLocalizedDamageWorld(
            @Nullable Vec3 hitWorld,
            float rawDamage,
            boolean explosive
    ) {
        Vec3d comPos = spawnTransform.getPosition();
        Quatd rot = spawnTransform.getRotation();
        if (world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            comPos = scratchRoot.position();
            rot = scratchRoot.rotation();
        }
        Vec3d entityOrigin = comPos.minus(rot.rotate(hullCenterMc));
        Vec3d localHit = null;
        Vec3d mcLocalHit = null;
        if (hitWorld != null) {
            Quatd invRot = new Quatd(-rot.getX(), -rot.getY(), -rot.getZ(), rot.getW()).normalized();
            mcLocalHit = invRot.rotate(new Vec3d(hitWorld.x, hitWorld.y, hitWorld.z).minus(entityOrigin));
            // 转为标准载具局部系（+X 右 / +Y 上 / +Z 车头，因为 MC 右手系 +X 为左，故取 -mcLocal.x）
            localHit = new Vec3d(-mcLocalHit.getX(), mcLocalHit.getY(), mcLocalHit.getZ());
        }

        boolean wasLeftBroken = moduleHealth.isLeftTrackDisabled();
        boolean wasRightBroken = moduleHealth.isRightTrackDisabled();
        boolean wasEngineDead = moduleHealth.isEngineDisabled();
        boolean wasCooking = moduleHealth.isCookingOff();
        boolean wasAlive = moduleHealth.getHullHp() > 0.0f && !vehicle.isDestroyed();

        VehicleModuleHealth.DamageOutcome outcome = moduleHealth.applyLocalizedDamage(localHit, rawDamage, explosive);
        requestPhysicsWake();

        // 实时向客户端广播 Squad 像素风毁伤 / 断履 / 殉爆飞塔 / 非殉爆阵亡事件
        Vec3d fxPos = hitWorld != null ? new Vec3d(hitWorld.x, hitWorld.y, hitWorld.z) : comPos;
        Vec3d fxDir = fxPos.minus(comPos);
        if (fxDir.length() < 1.0e-3) {
            fxDir = new Vec3d(0.0, 1.0, 0.0);
        } else {
            fxDir = fxDir.normalized();
        }

        // 1. 判定跳弹 vs 击穿火星（小伤害高倾角首上/炮塔掠射触发高速斜向跳弹火花，否则触发击穿火星）
        boolean ricochet = !explosive && rawDamage < 28.0f
                && outcome.primaryModule() == null
                && localHit != null
                && Math.abs(localHit.getZ()) > hullHalfExtentsMc.getZ() * 0.55;
        float hitScale = Math.max(0.65f, Math.min(2.2f, rawDamage / 240.0f));
        YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                vehicle.getId(),
                ricochet ? ClientVehicleVfxEventPacket.EventType.RICOCHET_SPARKS : ClientVehicleVfxEventPacket.EventType.PENETRATION_SPARKS,
                fxPos.getX(), fxPos.getY(), fxPos.getZ(),
                (float) fxDir.getX(), (float) fxDir.getY(), (float) fxDir.getZ(),
                hitScale, rawDamage, explosive ? 1 : 0
        ));

        // 2. 精准断点物理断履：
        //    (a) 将受击点减去 hullCenterMc 后投影至带实时悬架压缩量的同源 BeltLoopSpec 曲线，取得 0 mm 准确断点 breakArcS；
        //    (b) 一瞬间将断履侧全部负重轮与固定前后导轮 Rapier 碰撞箱缩小至严格贴合裸轮并停用该侧履带托举；
        //    (c) 在服务端 Rapier 物理世界生成 16 节真实刚体铰接物理断履链并立刻广播首帧位姿！
        Vec3d hullVelNow = scratchRoot.isQuarantined() ? Vec3d.Companion.getZERO() : scratchRoot.linearVelocity();
        if (!wasLeftBroken && moduleHealth.isLeftTrackDisabled()) {
            float breakS = computeTrackBreakArcS(leftBelt, mcLocalHit);
            setSideWheelsShrunk(true, true);
            spawnBrokenTrackPhysicsChain(true, breakS, entityOrigin, rot, hullVelNow);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.5);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.TRACK_BREAK,
                    fxPos.getX(), fxPos.getY(), fxPos.getZ(),
                    (float) fxDir.getX(), (float) fxDir.getY(), (float) fxDir.getZ(),
                    1.15f, breakS, 0
            ));
        }
        if (!wasRightBroken && moduleHealth.isRightTrackDisabled()) {
            float breakS = computeTrackBreakArcS(rightBelt, mcLocalHit);
            setSideWheelsShrunk(false, true);
            spawnBrokenTrackPhysicsChain(false, breakS, entityOrigin, rot, hullVelNow);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.5);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.TRACK_BREAK,
                    fxPos.getX(), fxPos.getY(), fxPos.getZ(),
                    (float) fxDir.getX(), (float) fxDir.getY(), (float) fxDir.getZ(),
                    1.15f, breakS, 1
            ));
        }

        // 3. 引擎刚瘫痪脉冲爆花
        if (!wasEngineDead && moduleHealth.isEngineDisabled()) {
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.ENGINE_DAMAGE_BURST,
                    fxPos.getX(), fxPos.getY(), fxPos.getZ(),
                    0f, 1f, 0f, 1.2f, 0f, 0
            ));
        }

        // 4. 弹药架首次起火 Cook-off
        if (outcome.cookOffTriggeredNow()) {
            Vec3d turretTop = entityOrigin.plus(rot.rotate(toMcLocal(config.turret().turretPivot()).plus(new Vec3d(0.0, 0.55, 0.0))));
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ClientVehicleVfxEventPacket.EventType.AMMO_COOK_OFF_START,
                    turretTop.getX(), turretTop.getY(), turretTop.getZ(),
                    0f, 1f, 0f, 1.0f, 0f, 0
            ));
        }

        // 5. 车体阵亡分流：弹药架殉爆飞塔（Turret Toss） vs 非殉爆闷燃阵亡（保留炮塔）
        if (wasAlive && moduleHealth.getHullHp() <= 0.0f) {
            boolean ammoDetonation = wasCooking || outcome.cookOffTriggeredNow()
                    || (outcome.primaryModule() == VehicleModuleHealth.Module.AMMO_RACK && moduleHealth.getAmmoRackPct() <= 10);
            Vec3d turretPivotWorld = entityOrigin.plus(rot.rotate(toMcLocal(config.turret().turretPivot())));
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ammoDetonation
                            ? ClientVehicleVfxEventPacket.EventType.AMMO_DETONATION_TOSS
                            : ClientVehicleVfxEventPacket.EventType.HULL_KILL_NON_COOKOFF,
                    turretPivotWorld.getX(), turretPivotWorld.getY(), turretPivotWorld.getZ(),
                    0f, 1f, 0f, ammoDetonation ? 1.4f : 1.05f, 0f,
                    (int) (vehicle.level().getGameTime() ^ (vehicle.getId() * 97L))
            ));
        }

        return outcome;
    }

    /** 裸轮半宽：断履后去掉履带板侧向伸出宽度，紧贴真实双排负重轮/主动轮实体厚度。 */
    public static double computeBareWheelHalfWidth(double trackHalfWidthM) {
        return Math.max(0.14, Math.min(trackHalfWidthM * 0.76, trackHalfWidthM - 0.04));
    }

    /**
     * 一瞬间切换指定侧全部轮子（所有负重轮 + 前后固定导轮）的 Rapier 物理碰撞箱尺寸：
     * - {@code shrunk = true}（断履瞬间）：瞬间缩小至严格贴合裸轮（{@code bareRadius, bareHalfWidth}），
     *   并注销该侧全部履带张力与凸棱托举行，车体立即真实沉降到裸轮高度；
     * - {@code shrunk = false}（修好履带）：瞬间还原含履带厚度的完整外包络圆柱。
     */
    public void setSideWheelsShrunk(boolean leftSide, boolean shrunk) {
        boolean already = leftSide ? leftWheelsShrunk : rightWheelsShrunk;
        if (already == shrunk) return;
        if (leftSide) leftWheelsShrunk = shrunk;
        else rightWheelsShrunk = shrunk;

        double targetHalfW = shrunk ? computeBareWheelHalfWidth(trackHalfWidthM) : trackHalfWidthM;
        for (int i = 0; i < wheelCount; i++) {
            if (wheelIsLeft.get(i) != leftSide) continue;
            double targetR = shrunk ? wheelBareRadii.get(i) : wheelContactRadii.get(i);
            world.setLinkShape(treeHandle, i, new SparkShape.CylinderX(targetR, targetHalfW));
        }
        for (int j = 0; j < fixedRollerLinkIndices.size(); j++) {
            if (fixedRollerIsLeft.get(j) != leftSide) continue;
            int linkIdx = fixedRollerLinkIndices.get(j);
            double targetR = shrunk ? fixedRollerBareRadii.get(j) : fixedRollerRadii.get(j);
            world.setLinkShape(treeHandle, linkIdx, new SparkShape.CylinderX(targetR, targetHalfW));
        }
        if (shrunk) {
            deactivateSideBeltRows(leftSide ? leftBelt : rightBelt);
        }
    }

    public boolean isSideWheelsShrunk(boolean leftSide) {
        return leftSide ? leftWheelsShrunk : rightWheelsShrunk;
    }

    private void spawnBrokenTrackPhysicsChain(
            boolean leftSide,
            float breakArcS,
            Vec3d entityOrigin,
            Quatd hullRot,
            Vec3d hullVelWorld
    ) {
        SideBeltRuntime belt = leftSide ? leftBelt : rightBelt;
        if (belt == null || belt.loopSpec == null) return;
        if (leftSide && leftBrokenChain != null) {
            leftBrokenChain.dispose();
            leftBrokenChain = null;
        } else if (!leftSide && rightBrokenChain != null) {
            rightBrokenChain.dispose();
            rightBrokenChain = null;
        }
        double[] liveDroops = new double[belt.roadLinkIndices.length];
        for (int i = 0; i < belt.roadLinkIndices.length; i++) {
            int li = belt.roadLinkIndices[i];
            if (li >= 0 && li < cachedWheelOffsets.length) {
                liveDroops[i] = cachedWheelOffsets[li];
            }
        }
        BeltTautLoop taut = BeltLoopSolver.taut(belt.loopSpec, liveDroops, BeltObstacles.NONE);
        List<BeltCurveSample> curve = BeltLoopSampler.sampleClosedLoop(taut, 0.0, 0.0, 0.0);
        if (curve.isEmpty()) return;

        double sideBeltMass = Math.max(900.0, config.chassis().beltRunMassKg() * 0.5);
        double freezeTravel = leftSide ? leftTrackTravelM : rightTrackTravelM;
        double trackSpd = leftSide ? lastLeftSpeedMps : lastRightSpeedMps;
        ServerBrokenTrackPhysicsChain chain = new ServerBrokenTrackPhysicsChain(
                world,
                leftSide,
                curve,
                hullCenterMc,
                belt.planeXMc,
                trackHalfWidthM,
                padThicknessM,
                sideBeltMass,
                entityOrigin,
                hullRot,
                hullVelWorld,
                breakArcS,
                freezeTravel,
                trackSpd
        );
        if (leftSide) leftBrokenChain = chain;
        else rightBrokenChain = chain;
        syncBrokenTrackChainPacket(chain, true);
    }

    private void disposeBrokenTrackPhysicsChain(boolean leftSide) {
        if (leftSide) {
            if (leftBrokenChain != null) {
                leftBrokenChain.dispose();
                leftBrokenChain = null;
            }
        } else {
            if (rightBrokenChain != null) {
                rightBrokenChain.dispose();
                rightBrokenChain = null;
            }
        }
        YwzjPhysNetwork.sendToTracking(vehicle, ClientBrokenTrackPosePacket.cleared(vehicle.getId(), leftSide));
    }

    private void syncBrokenTrackChainPacket(@Nullable ServerBrokenTrackPhysicsChain chain, boolean force) {
        if (chain == null || chain.isDisposed()) return;
        ServerBrokenTrackPhysicsChain.PoseSnapshot snap = chain.sampleForNetwork(force);
        if (snap == null) return;
        YwzjPhysNetwork.sendToTracking(vehicle, new ClientBrokenTrackPosePacket(
                vehicle.getId(),
                chain.leftSide,
                true,
                (float) chain.breakArcS,
                (float) chain.freezeTravelM,
                (float) chain.segHalfWidthM,
                (float) chain.segHalfThickM,
                (float) chain.segHalfLenM,
                snap.px(), snap.py(), snap.pz(),
                snap.nx(), snap.ny(), snap.nz()
        ));
    }

    /**
     * 将车体局部受击点精确投影到对应侧的闭合履带包络曲线上，求得毫米级准确的物理断点弧长 breakArcS(m)。
     * 关键修正：{@code belt.loopSpec} 以 {@code hullCenterMc} 为原点，必须先执行 {@code mcLocalHit - hullCenterMc}
     * 并传入当前实时悬架压缩量 {@code cachedWheelOffsets}，彻底消除旧版约 1.16 m 的高度错偏！
     */
    private float computeTrackBreakArcS(@Nullable SideBeltRuntime belt, @Nullable Vec3d mcLocalHit) {
        if (belt == null || belt.loopSpec == null) return 1.5f;
        try {
            double[] liveDroops = new double[belt.roadLinkIndices.length];
            for (int i = 0; i < belt.roadLinkIndices.length; i++) {
                int li = belt.roadLinkIndices[i];
                if (li >= 0 && li < cachedWheelOffsets.length) {
                    liveDroops[i] = cachedWheelOffsets[li];
                }
            }
            BeltTautLoop taut = BeltLoopSolver.taut(belt.loopSpec, liveDroops, BeltObstacles.NONE);
            List<BeltCurveSample> samples = BeltLoopSampler.sampleClosedLoop(taut, 0.0, 0.0, 0.0);
            if (samples.isEmpty()) return 1.5f;
            if (mcLocalHit == null) {
                return (float) (samples.get(samples.size() - 1).getArcS() * 0.25);
            }
            Vec3d comLocalHit = mcLocalHit.minus(hullCenterMc);
            return (float) projectComLocalHitToBreakArcS(samples, comLocalHit.getY(), comLocalHit.getZ());
        } catch (Throwable ignored) {
            return 1.5f;
        }
    }

    /** 纯数学同源投影（供运行时与 JUnit 单元测试直接验证 0 mm 断点精度）。 */
    public static double projectComLocalHitToBreakArcS(List<BeltCurveSample> comLocalSamples, double comHitY, double comHitZ) {
        if (comLocalSamples == null || comLocalSamples.isEmpty()) return 0.0;
        double bestD2 = Double.POSITIVE_INFINITY;
        double bestS = 0.0;
        for (BeltCurveSample s : comLocalSamples) {
            double dy = s.getY() - comHitY;
            double dz = s.getZ() - comHitZ;
            double d2 = dy * dy + dz * dz;
            if (d2 < bestD2) {
                bestD2 = d2;
                bestS = s.getArcS();
            }
        }
        return bestS;
    }

    @Override
    public org.ywzj.vehicle.entity.vehicle.AbstractVehicle getEntity() {
        return vehicle;
    }

    @Override
    public net.minecraft.resources.ResourceLocation getVehicleId() {
        return config.vehicleId();
    }

    @Override
    public VehiclePhysicsModel getPhysicsModel() {
        return config.physicsModel();
    }

    @Override
    public TrackedPhysicsConfig getConfig() {
        return config;
    }

    @Override
    public VehicleModuleHealth getModuleHealth() {
        return moduleHealth;
    }

    @Override
    public VehicleEngineState getEngineState() {
        return engineState;
    }

    @Override
    public VehicleModuleHealth.DamageOutcome applyLocalizedModuleDamage(@Nullable Vec3d localHit, float rawDamage, boolean explosive) {
        return moduleHealth.applyLocalizedDamage(localHit, rawDamage, explosive);
    }

    public void applySquadRepair(float amount) {
        boolean wasLeftBroken = moduleHealth.isLeftTrackDisabled();
        boolean wasRightBroken = moduleHealth.isRightTrackDisabled();
        float healed = moduleHealth.applyRepair(amount);
        if (healed > 0.0f && !vehicle.isDestroyed()) {
            float maxHp = Math.max(1.0f, vehicle.getMaxHealth());
            float syncedEntityHp = Math.min(maxHp, (moduleHealth.getHullHp() / moduleHealth.getHullMaxHp()) * maxHp);
            vehicle.setHealth(syncedEntityHp);
        }
        if (wasLeftBroken && !moduleHealth.isLeftTrackDisabled()) {
            setSideWheelsShrunk(true, false);
            disposeBrokenTrackPhysicsChain(true);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.0);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.TRACK_REPAIR,
                    vehicle.getX(), vehicle.getY(), vehicle.getZ(), 0f, 1f, 0f, 1f, 0f, 0
            ));
        }
        if (wasRightBroken && !moduleHealth.isRightTrackDisabled()) {
            setSideWheelsShrunk(false, false);
            disposeBrokenTrackPhysicsChain(false);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.0);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.TRACK_REPAIR,
                    vehicle.getX(), vehicle.getY(), vehicle.getZ(), 0f, 1f, 0f, 1f, 0f, 1
            ));
        }
    }

    private static Vec3d boxInertiaDiag(double massKg, Vec3d halfExtents) {
        double hx = Math.max(0.15, halfExtents.getX());
        double hy = Math.max(0.15, halfExtents.getY());
        double hz = Math.max(0.15, halfExtents.getZ());
        double c = massKg / 3.0;
        return new Vec3d(
                Math.max(50.0, c * (hy * hy + hz * hz)),
                Math.max(50.0, c * (hx * hx + hz * hz)),
                Math.max(50.0, c * (hx * hx + hy * hy))
        );
    }

    @Nullable
    private RotatableUnit<?> findCommanderPart() {
        for (PartUnit<?> part : vehicle.getPartUnits()) {
            if ("commander".equals(part.getId()) && part instanceof RotatableUnit<?> rot) {
                return rot;
            }
        }
        return null;
    }

    @Nullable
    private RotatableUnit<?> findTurretPart() {
        String turretBone = config.turret().turretBone();
        for (PartUnit<?> part : vehicle.getPartUnits()) {
            if (part instanceof RotatableUnit<?> rot) {
                if (turretBone.equals(part.getRenderBoneName()) || "turret".equals(part.getId())) {
                    return rot;
                }
            }
        }
        return null;
    }

    /**
     * 消费 {@link io.kaguya.ywzjphys.armor.ArmorPenetrationSolver} 精准 3D 破片锥求解出的内部部件损伤，
     * 驱动精准断点物理断履、引擎瘫痪脉冲、弹药架 20 s Cook-off 与殉爆飞塔 / 非殉爆残骸分流。
     */
    public void applyArmorSolveModules(
            io.kaguya.ywzjphys.armor.ArmorPenetrationSolver.SolveReport report,
            float hullDamageApplied
    ) {
        if (report == null || !report.hitAnything()) return;
        boolean wasLeftBroken = moduleHealth.isLeftTrackDisabled();
        boolean wasRightBroken = moduleHealth.isRightTrackDisabled();
        boolean wasEngineDead = moduleHealth.isEngineDisabled();
        boolean wasCooking = moduleHealth.isCookingOff();
        boolean wasAlive = moduleHealth.getHullHp() > 0.0f && !vehicle.isDestroyed();

        Vec3d entityOrigin = getEntityOriginWorld();
        Quatd rot = getHullRotationWorld();
        Vec3d hullVelNow = getLinearVelocityWorld();
        Vec3d leftHitWorld = null;
        Vec3d rightHitWorld = null;
        boolean hitAmmo = false;

        for (io.kaguya.ywzjphys.armor.ArmorPenetrationSolver.ModuleHitDamage mh : report.moduleHits()) {
            String mod = mh.moduleName();
            if ("ENGINE".equals(mod)) {
                moduleHealth.damageModule(VehicleModuleHealth.Module.ENGINE, mh.damage());
            } else if ("LEFT_TRACK".equals(mod)) {
                moduleHealth.damageModule(VehicleModuleHealth.Module.LEFT_TRACK, mh.damage());
                if (leftHitWorld == null) leftHitWorld = mh.hitWorld();
            } else if ("RIGHT_TRACK".equals(mod)) {
                moduleHealth.damageModule(VehicleModuleHealth.Module.RIGHT_TRACK, mh.damage());
                if (rightHitWorld == null) rightHitWorld = mh.hitWorld();
            } else if ("TURRET".equals(mod) || "BREECH".equals(mod)) {
                moduleHealth.damageModule(VehicleModuleHealth.Module.TURRET, mh.damage());
            } else if ("AMMO_RACK".equals(mod)) {
                // 具备炮塔泄压板的尾舱弹药架抗立即殉爆系数略高（0.82x），依然会触发 20s 冲天喷火柱 Cook-off
                float scale = mh.blowoutPanels() ? 0.82f : 1.0f;
                moduleHealth.damageModule(VehicleModuleHealth.Module.AMMO_RACK, mh.damage() * scale);
                hitAmmo = true;
            }
        }

        if (hullDamageApplied > 0.0f) {
            float entityMax = vehicle.getMaxHealth();
            float afterHp = Math.max(0.0f, vehicle.getHealth() - hullDamageApplied);
            moduleHealth.syncHullHealthFromEntity(afterHp, entityMax);
            requestPhysicsWake();
        }

        Vec3d fxPos = report.primaryHitWorld() != null ? report.primaryHitWorld() : entityOrigin;
        Vec3d fxNorm = report.primaryNormalWorld() != null ? report.primaryNormalWorld() : new Vec3d(0.0, 1.0, 0.0);

        if (!wasLeftBroken && moduleHealth.isLeftTrackDisabled()) {
            Vec3d tp = leftHitWorld != null ? leftHitWorld : fxPos;
            Vec3d mcLocalHit = rot.conjugate().rotate(tp.minus(entityOrigin));
            float breakS = computeTrackBreakArcS(leftBelt, mcLocalHit);
            setSideWheelsShrunk(true, true);
            spawnBrokenTrackPhysicsChain(true, breakS, entityOrigin, rot, hullVelNow);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.5);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.TRACK_BREAK,
                    tp.getX(), tp.getY(), tp.getZ(),
                    (float) fxNorm.getX(), (float) fxNorm.getY(), (float) fxNorm.getZ(),
                    1.15f, breakS, 0
            ));
        }
        if (!wasRightBroken && moduleHealth.isRightTrackDisabled()) {
            Vec3d tp = rightHitWorld != null ? rightHitWorld : fxPos;
            Vec3d mcLocalHit = rot.conjugate().rotate(tp.minus(entityOrigin));
            float breakS = computeTrackBreakArcS(rightBelt, mcLocalHit);
            setSideWheelsShrunk(false, true);
            spawnBrokenTrackPhysicsChain(false, breakS, entityOrigin, rot, hullVelNow);
            externalImpulseCooldownS = Math.max(externalImpulseCooldownS, 1.5);
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.TRACK_BREAK,
                    tp.getX(), tp.getY(), tp.getZ(),
                    (float) fxNorm.getX(), (float) fxNorm.getY(), (float) fxNorm.getZ(),
                    1.15f, breakS, 1
            ));
        }

        if (!wasEngineDead && moduleHealth.isEngineDisabled()) {
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.ENGINE_DAMAGE_BURST,
                    fxPos.getX(), fxPos.getY(), fxPos.getZ(),
                    0f, 1f, 0f, 1.2f, 0f, 0
            ));
        }

        if (!wasCooking && moduleHealth.isCookingOff()) {
            Vec3d turretTop = entityOrigin.plus(rot.rotate(toMcLocal(config.turret().turretPivot()).plus(new Vec3d(0.0, 0.55, 0.0))));
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(), ClientVehicleVfxEventPacket.EventType.AMMO_COOK_OFF_START,
                    turretTop.getX(), turretTop.getY(), turretTop.getZ(),
                    0f, 1f, 0f, 1.0f, 0f, 0
            ));
        }

        if (wasAlive && moduleHealth.getHullHp() <= 0.0f) {
            boolean ammoDetonation = wasCooking || moduleHealth.isCookingOff()
                    || (hitAmmo && moduleHealth.getAmmoRackPct() <= 15);
            Vec3d turretPivotWorld = entityOrigin.plus(rot.rotate(toMcLocal(config.turret().turretPivot())));
            YwzjPhysNetwork.sendToTracking(vehicle, new ClientVehicleVfxEventPacket(
                    vehicle.getId(),
                    ammoDetonation
                            ? ClientVehicleVfxEventPacket.EventType.AMMO_DETONATION_TOSS
                            : ClientVehicleVfxEventPacket.EventType.HULL_KILL_NON_COOKOFF,
                    turretPivotWorld.getX(), turretPivotWorld.getY(), turretPivotWorld.getZ(),
                    0f, 1f, 0f, ammoDetonation ? 1.4f : 1.05f, 0f,
                    (int) (vehicle.level().getGameTime() ^ (vehicle.getId() * 97L))
            ));
        }
    }

    public double getMeasuredTurretYawDeg() { return Math.toDegrees(measuredTurretYawRad); }
    public double getMeasuredBarrelPitchDeg() { return Math.toDegrees(measuredBarrelPitchRad); }
    public double getTurretYawRad() { return measuredTurretYawRad; }
    public double getBarrelPitchRad() { return measuredBarrelPitchRad; }

    /** 返回当前 Rapier 底盘 6-DOF 世界线速度（m/s），供物理融合外弹道与跳弹计算读取。 */
    public Vec3d getLinearVelocityWorld() {
        if (treeHandle != 0L && world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            return scratchRoot.linearVelocity();
        }
        return new Vec3d(vehicle.getDeltaMovement().x * 20.0, vehicle.getDeltaMovement().y * 20.0, vehicle.getDeltaMovement().z * 20.0);
    }

    /** 返回当前底盘纯实体原点世界坐标（与 3D 装甲/部件模型坐标 0.000 mm 同源）。 */
    public Vec3d getEntityOriginWorld() {
        if (treeHandle != 0L && world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            return scratchRoot.position().minus(scratchRoot.rotation().rotate(hullCenterMc));
        }
        return new Vec3d(vehicle.getX(), vehicle.getY(), vehicle.getZ());
    }

    /** 返回当前底盘 6-DOF 世界旋转四元数。 */
    public Quatd getHullRotationWorld() {
        if (treeHandle != 0L && world.readLinkState(treeHandle, -1, scratchRoot) && !scratchRoot.isQuarantined()) {
            return scratchRoot.rotation();
        }
        return Quatd.Companion.getIDENTITY();
    }

    public int getGroundedWheelCount() { return lastGroundedCount; }
    public int getTotalWheelCount() { return wheelCount; }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter.clearEntity(vehicle.getId());
        if (leftBrokenChain != null) {
            leftBrokenChain.dispose();
            leftBrokenChain = null;
        }
        if (rightBrokenChain != null) {
            rightBrokenChain.dispose();
            rightBrokenChain = null;
        }
        try {
            localTerrain.close();
        } catch (Throwable ignored) {
        }
        if (treeHandle != 0L) {
            world.removeMultiBody(treeHandle);
        }
    }
}
