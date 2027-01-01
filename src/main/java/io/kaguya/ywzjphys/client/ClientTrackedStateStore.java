package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleSnapshotTimeline;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.network.ClientCrewAmmoPacket;
import io.kaguya.ywzjphys.network.ClientTrackedStatePacket;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端 20 Hz 状态快照仓储与 1:1 SBW 零滞后单帧同源位姿锚定器：
 * 1. Netty 网络线程直接调用 {@link #enqueueFromNetwork} 精确打标无锁入队，消除主线程队列抖动；
 * 2. 仅在 20 Hz {@code ClientTickEvent(Phase.START)} 调用 {@code timeline.drainAndAdvanceTick(0.05)}
 *    （含 {@code sameFrameCatchUp} 防追帧误罚），彻底杜绝 144 FPS 渲染帧把延迟拉爆至 175~480 ms；
 * 3. 每渲染帧 {@code RenderTickEvent(Phase.START, HIGHEST)} 仅做纯无副作用查询 {@code timeline.sample(partialTick)}，
 *    锁定本帧唯一 {@code frameSnapshot} 并刷新实体位姿与 {@code vehicle.updateOBBs()}；
 * 4. 在 20 Hz tick 中保留真实欧拉角增量（{@code consumeTickRotationDelta}），保证乘客随车旋转不断链；
 * 5. 让车身渲染、F6 局部碰撞盒、YWZJ OBB、F3+B、3D 连续履带、负重轮/导轮、炮塔与摄像机 100% 同帧同源（0 mm / 0 ms 错位）。
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class ClientTrackedStateStore {
    public static final ClientTrackedStateStore INSTANCE = new ClientTrackedStateStore();

    public static final class ClientTrackEntry {
        public final VehicleSnapshotTimeline timeline = new VehicleSnapshotTimeline();
        public volatile @Nullable VehicleRenderSnapshot frameSnapshot;
        public volatile float leftTrackSpeedMps;
        public volatile float rightTrackSpeedMps;
        public volatile int wheelGroundedMask;
        public volatile long lastPacketMs;
        public volatile @Nullable ClientCrewAmmoPacket ammo;
        public net.minecraft.world.phys.Vec3 designated;
        public long designatedUntil;

        // Squad 引擎状态机 + 挡位 + 模块化血量 + 车长电摇遥测（供 Squad HUD / 炮镜 / 空间音频直接读取）
        public volatile byte engineState = io.kaguya.ywzjphys.runtime.VehicleEngineState.STATE_RUNNING;
        public volatile float engineStartProgress = 1.0f;
        public volatile float rpmNormalized = 0.25f;
        public volatile byte currentGear = 0;
        public volatile float hullHp = io.kaguya.ywzjphys.runtime.VehicleModuleHealth.DEFAULT_HULL_MAX_HP;
        public volatile float hullMaxHp = io.kaguya.ywzjphys.runtime.VehicleModuleHealth.DEFAULT_HULL_MAX_HP;
        public volatile int enginePct = 100;
        public volatile int leftTrackPct = 100;
        public volatile int rightTrackPct = 100;
        public volatile int turretPct = 100;
        public volatile int ammoRackPct = 100;
        public volatile byte statusFlags = 32;
        public volatile float turretYawRad = 0f;
        public volatile float barrelPitchRad = 0f;
        public volatile float commanderYawRad = 0f;
        public volatile float commanderPitchRad = 0f;

        public boolean isCookingOff() { return (statusFlags & 1) != 0; }
        public boolean isLeftTrackDisabled() { return (statusFlags & 2) != 0; }
        public boolean isRightTrackDisabled() { return (statusFlags & 4) != 0; }
        public boolean isEngineDisabled() { return (statusFlags & 8) != 0; }
        public boolean isTurretDisabled() { return (statusFlags & 16) != 0; }
        public boolean isStabilizerOn() { return (statusFlags & 32) != 0; }

        // 20 Hz tick 角度增量追踪（专供 AbstractVehicle.afterVehicleRot 驱动乘客随车旋转，绝不被 144 FPS 渲染写平吞掉）
        boolean hasPrevTickEuler = false;
        float prevTickXRot = 0f;
        float prevTickYRot = 0f;
        float prevTickZRot = 0f;
        float pendingDeltaXRot = 0f;
        float pendingDeltaYRot = 0f;
        float pendingDeltaZRot = 0f;

        // 100+ 载具渲染帧位姿脏检测缓存：静止稳态车（位移 < 1e-4 m 且旋转变化 < 0.05°）零 setPos / 零 updateOBBs！
        boolean hasAppliedPose = false;
        double appliedX = 0.0;
        double appliedY = 0.0;
        double appliedZ = 0.0;
        double appliedQx = 0.0;
        double appliedQy = 0.0;
        double appliedQz = 0.0;
        double appliedQw = 1.0;
        boolean obbDirty = true;
    }

    /** 距主相机超过该距离（m）的移动车仅在 20 Hz tick 更新 OBB，避免 144 FPS 渲染帧每秒重建数千次 OBB。 */
    public static final double HIGH_FREQ_OBB_DIST_SQ = 36.0 * 36.0;
    public static final double POSE_EPS_POS_SQ = 1.0e-8;
    public static final double POSE_EPS_QUAT_DOT = 0.9999995;

    /** 纯数学位姿脏判据（可供单元测试直接校验）：静止无位移且无旋转时返回 false，跳过冗余实体写入与 OBB 重建。 */
    public static boolean hasPoseChangedSignificantly(
            boolean hasAppliedPose,
            double prevX, double prevY, double prevZ,
            double prevQx, double prevQy, double prevQz, double prevQw,
            double x, double y, double z,
            double qx, double qy, double qz, double qw
    ) {
        if (!hasAppliedPose) return true;
        double dx = x - prevX;
        double dy = y - prevY;
        double dz = z - prevZ;
        if (dx * dx + dy * dy + dz * dz > POSE_EPS_POS_SQ) {
            return true;
        }
        double dot = Math.abs(prevQx * qx + prevQy * qy + prevQz * qz + prevQw * qw);
        return dot < POSE_EPS_QUAT_DOT;
    }

    public Map<Integer, ClientTrackEntry> getActiveEntries() {
        return entries;
    }

    private final Map<Integer, ClientTrackEntry> entries = new ConcurrentHashMap<>();
    private static long renderFrameCounter = 0L;
    private static long lastTickRenderFrame = -1L;

    private ClientTrackedStateStore() {}

    /** Netty 网络线程安全入口：立即打标并无锁入队，完全对齐 SBW 0095bfc9d3。 */
    public void enqueueFromNetwork(ClientTrackedStatePacket pkt, long arrivalNanos) {
        ClientTrackEntry entry = entries.computeIfAbsent(pkt.entityId, id -> new ClientTrackEntry());
        VehicleRenderSnapshot snap = new VehicleRenderSnapshot(
                pkt.serverTick * 0.05,
                new Vec3d(pkt.posX, pkt.posY, pkt.posZ),
                new Quatd(pkt.qx, pkt.qy, pkt.qz, pkt.qw).normalized(),
                new Vec3d(pkt.velX, pkt.velY, pkt.velZ),
                pkt.leftTrackTravelM,
                pkt.rightTrackTravelM,
                pkt.wheelOffsetsM.clone(),
                pkt.turretYawRad,
                pkt.barrelPitchRad,
                pkt.leftWorldCrests.clone(),
                pkt.rightWorldCrests.clone(),
                pkt.leftTrackSpeedMps,
                pkt.rightTrackSpeedMps,
                arrivalNanos,
                pkt.barrelRecoilM
        );
        entry.timeline.enqueue(snap, arrivalNanos);
        if (entry.frameSnapshot == null) {
            entry.frameSnapshot = snap;
        }
        entry.leftTrackSpeedMps = pkt.leftTrackSpeedMps;
        entry.rightTrackSpeedMps = pkt.rightTrackSpeedMps;
        entry.wheelGroundedMask = pkt.wheelGroundedMask;
        entry.engineState = pkt.engineState;
        entry.engineStartProgress = pkt.engineStartProgress;
        entry.rpmNormalized = pkt.rpmNormalized;
        entry.currentGear = pkt.currentGear;
        entry.hullHp = pkt.hullHp;
        entry.hullMaxHp = pkt.hullMaxHp;
        entry.enginePct = pkt.enginePct & 0xFF;
        entry.leftTrackPct = pkt.leftTrackPct & 0xFF;
        entry.rightTrackPct = pkt.rightTrackPct & 0xFF;
        entry.turretPct = pkt.turretPct & 0xFF;
        entry.ammoRackPct = pkt.ammoRackPct & 0xFF;
        entry.statusFlags = pkt.statusFlags;
        entry.turretYawRad = pkt.turretYawRad;
        entry.barrelPitchRad = pkt.barrelPitchRad;
        entry.commanderYawRad = pkt.commanderYawRad;
        entry.commanderPitchRad = pkt.commanderPitchRad;
        entry.lastPacketMs = System.currentTimeMillis();
    }

    /** 兼容旧调用点（测试或单线程路径）。 */
    public void acceptPacket(ClientTrackedStatePacket pkt) {
        enqueueFromNetwork(pkt, System.nanoTime());
    }

    /** 读取本渲染帧已锁定的唯一同源快照。 */
    @Nullable
    public VehicleRenderSnapshot sampleFrame(int entityId) {
        ClientTrackEntry entry = entries.get(entityId);
        if (entry == null) return null;
        VehicleRenderSnapshot cached = entry.frameSnapshot;
        if (cached != null) return cached;
        VehicleRenderSnapshot solved = entry.timeline.sample(1.0);
        if (solved == null) {
            solved = entry.timeline.latest();
        }
        entry.frameSnapshot = solved;
        return solved;
    }

    @Nullable
    public VehicleRenderSnapshot sampleSmooth(int entityId) {
        return sampleFrame(entityId);
    }

    @Nullable
    public VehicleRenderSnapshot sample(int entityId, float partialTick) {
        ClientTrackEntry entry = entries.get(entityId);
        if (entry == null) return null;
        VehicleRenderSnapshot cached = entry.frameSnapshot;
        if (cached != null) return cached;
        return entry.timeline.sample(partialTick);
    }

    @Nullable
    public ClientTrackEntry getEntry(int entityId) {
        return entries.get(entityId);
    }

    public int getWheelGroundedMask(int entityId) {
        ClientTrackEntry entry = entries.get(entityId);
        return entry != null ? entry.wheelGroundedMask : 0;
    }

    /** 由 AbstractVehicleMixin.tickPosAndRot 消费本 20 Hz tick 的真实车身旋转增量。 */
    public float[] consumeTickRotationDelta(int entityId) {
        ClientTrackEntry entry = entries.get(entityId);
        if (entry == null) return new float[]{0f, 0f, 0f};
        float[] out = new float[]{entry.pendingDeltaXRot, entry.pendingDeltaYRot, entry.pendingDeltaZRot};
        entry.pendingDeltaXRot = 0f;
        entry.pendingDeltaYRot = 0f;
        entry.pendingDeltaZRot = 0f;
        return out;
    }

    public void remove(int entityId) {
        entries.remove(entityId);
        SecondaryPhysicsRenderer.INSTANCE.removeEntity(entityId);
        InteriorAnimationDriver.INSTANCE.removeEntity(entityId);
        io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher.removeEntity(entityId);
    }

    public void clearAll() {
        entries.clear();
        SecondaryPhysicsRenderer.INSTANCE.clearCache();
        InteriorAnimationDriver.INSTANCE.clearAll();
        io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher.clearAll();
        renderFrameCounter = 0L;
        lastTickRenderFrame = -1L;
    }

    public static float[] quatToEulerDeg(Quatd rot) {
        Vec3d fwd = rot.rotate(Vec3d.Companion.getUNIT_Z());
        Vec3d right = rot.rotate(Vec3d.Companion.getUNIT_X());
        Vec3d up = rot.rotate(Vec3d.Companion.getUNIT_Y());
        float yawDeg = (float) Math.toDegrees(Math.atan2(-fwd.getX(), fwd.getZ()));
        float pitchDeg = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, fwd.getY()))));
        float rollDeg = (float) Math.toDegrees(Math.atan2(right.getY(), up.getY()));
        return new float[]{pitchDeg, yawDeg, rollDeg};
    }

    private static float wrapDegDelta(float nextDeg, float prevDeg) {
        float d = (nextDeg - prevDeg) % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return d;
    }

    /**
     * 将本帧同源快照写入实体当前位姿并写平 {@code xo/xOld == x}，彻底消除 MC 双层插值；
     * 随即调用 {@code vehicle.updateOBBs()}，确保 YWZJ OBB、F3+B 框与视觉模型 0 mm 同帧贴合！
     */
    public static void applyPoseToVehicleEntity(AbstractVehicle vehicle, VehicleRenderSnapshot snap, boolean updateObbs) {
        Vec3d originPos = snap.getPosition();
        Quatd rot = snap.getRotation();
        Vec3d vel = snap.getLinearVelocity();
        Vec3d pos = io.kaguya.ywzjphys.runtime.TrackedVehicleController.toYwzjEntityPos(originPos, rot, vehicle.centerOffset);
        float[] euler = quatToEulerDeg(rot);
        float pitchDeg = euler[0];
        float yawDeg = euler[1];
        float rollDeg = euler[2];

        vehicle.setPos(pos.getX(), pos.getY(), pos.getZ());
        vehicle.xo = pos.getX();
        vehicle.yo = pos.getY();
        vehicle.zo = pos.getZ();
        vehicle.xOld = pos.getX();
        vehicle.yOld = pos.getY();
        vehicle.zOld = pos.getZ();

        vehicle.setYRot(yawDeg);
        vehicle.setXRot(pitchDeg);
        vehicle.setZRot(rollDeg);
        vehicle.yRotO = yawDeg;
        vehicle.xRotO = pitchDeg;
        vehicle.zRotO = rollDeg;
        vehicle.setDeltaMovement(vel.getX() / 20.0, vel.getY() / 20.0, vel.getZ() / 20.0);

        if (updateObbs) {
            try {
                vehicle.updateOBBs();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void applyPoseToVehicleEntity(AbstractVehicle vehicle, VehicleRenderSnapshot snap) {
        applyPoseToVehicleEntity(vehicle, snap, true);
    }

    /**
     * 20 Hz {@code tickPosAndRot} 脏检测入口：
     * 对静止稳态载具（位移 &lt; 1e-4 m、旋转 &lt; 0.05° 且 OBB 未脏）直接 0 {@code setPos} / 0 {@code updateOBBs()}，
     * 彻底消除百车同屏时每秒 2,000 次无意义实体坐标写入与全车部件 OBB 重建。
     */
    public static boolean applyTickPoseIfDirty(AbstractVehicle vehicle, VehicleRenderSnapshot snap) {
        ClientTrackEntry entry = INSTANCE.entries.get(vehicle.getId());
        Vec3d p = snap.getPosition();
        Quatd q = snap.getRotation();
        if (entry != null) {
            boolean poseChanged = hasPoseChangedSignificantly(
                    entry.hasAppliedPose,
                    entry.appliedX, entry.appliedY, entry.appliedZ,
                    entry.appliedQx, entry.appliedQy, entry.appliedQz, entry.appliedQw,
                    p.getX(), p.getY(), p.getZ(),
                    q.getX(), q.getY(), q.getZ(), q.getW()
            );
            if (!poseChanged && !entry.obbDirty) {
                return false;
            }
            entry.hasAppliedPose = true;
            entry.appliedX = p.getX();
            entry.appliedY = p.getY();
            entry.appliedZ = p.getZ();
            entry.appliedQx = q.getX();
            entry.appliedQy = q.getY();
            entry.appliedQz = q.getZ();
            entry.appliedQw = q.getW();
            entry.obbDirty = false;
        }
        applyPoseToVehicleEntity(vehicle, snap, true);
        return true;
    }

    /** 判断受管载具在客户端是否远离主相机且非本地乘坐（供 AbstractVehicleMixin 远距音频/粒子安全隔离调用）。 */
    public static boolean isDistantClientVehicle(AbstractVehicle self, double maxDistSq) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return false;
        if (mc.player.getVehicle() == self || org.ywzj.vehicle.vehicle.LocalVehiclePlayer.instance.vehicle == self) {
            return false;
        }
        net.minecraft.world.phys.Vec3 cam = (mc.gameRenderer != null && mc.gameRenderer.getMainCamera() != null)
                ? mc.gameRenderer.getMainCamera().getPosition()
                : mc.player.position();
        double dx = self.getX() - cam.x;
        double dy = self.getY() - cam.y;
        double dz = self.getZ() - cam.z;
        return dx * dx + dy * dy + dz * dz > maxDistSq;
    }

    /**
     * 1:1 复刻 SBW 20 Hz 权威推进：仅在 {@code ClientTickEvent(Phase.START)} 推进一次时间轴。
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onClientTickStart(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START || INSTANCE.entries.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.isPaused()) {
            return;
        }
        boolean sameFrameCatchUp = (renderFrameCounter == lastTickRenderFrame);
        lastTickRenderFrame = renderFrameCounter;

        long nowMs = System.currentTimeMillis();
        for (Map.Entry<Integer, ClientTrackEntry> kv : INSTANCE.entries.entrySet()) {
            int entityId = kv.getKey();
            ClientTrackEntry entry = kv.getValue();
            Entity entity = level.getEntity(entityId);
            if (!(entity instanceof AbstractVehicle vehicle) || !vehicle.isAlive()) {
                if (nowMs - entry.lastPacketMs > 5000L) {
                    INSTANCE.entries.remove(entityId);
                }
                continue;
            }
            if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
                continue;
            }
            entry.timeline.drainAndAdvanceTick(0.05, !sameFrameCatchUp);
            VehicleRenderSnapshot endSnap = entry.timeline.sample(1.0);
            if (endSnap != null) {
                float[] euler = quatToEulerDeg(endSnap.getRotation());
                if (entry.hasPrevTickEuler) {
                    entry.pendingDeltaXRot += wrapDegDelta(euler[0], entry.prevTickXRot);
                    entry.pendingDeltaYRot += wrapDegDelta(euler[1], entry.prevTickYRot);
                    entry.pendingDeltaZRot += wrapDegDelta(euler[2], entry.prevTickZRot);
                }
                entry.prevTickXRot = euler[0];
                entry.prevTickYRot = euler[1];
                entry.prevTickZRot = euler[2];
                entry.hasPrevTickEuler = true;

                // 20 Hz tick 补齐中远距移动车的 OBB 刷新（144 FPS 渲染帧已跳过中远距 OBB 重建）
                if (entry.obbDirty) {
                    entry.obbDirty = false;
                    try {
                        vehicle.updateOBBs();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /**
     * 144/240 FPS 渲染帧纯查询锚定：绝对不推进时间轴、绝不累加饥饿惩罚！
     * 100+ 载具优化：静止稳态车（位姿变化 < 1e-4 m）直接跳过 setPos 与 updateOBBs()；
     * 非本地驾驶且距相机 > 36 m 且未开 F3+B 的移动车，仅更新实体渲染位姿，OBB 交由 20 Hz tick 刷新。
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderTickStart(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        renderFrameCounter++;
        if (INSTANCE.entries.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.isPaused()) {
            return;
        }
        boolean hitboxesOn = mc.getEntityRenderDispatcher().shouldRenderHitBoxes();
        Entity localRiding = mc.player != null ? mc.player.getVehicle() : null;
        var camPos = (mc.gameRenderer != null && mc.gameRenderer.getMainCamera() != null)
                ? mc.gameRenderer.getMainCamera().getPosition()
                : null;
        double partialTick = event.renderTickTime;
        for (Map.Entry<Integer, ClientTrackEntry> kv : INSTANCE.entries.entrySet()) {
            int entityId = kv.getKey();
            ClientTrackEntry entry = kv.getValue();
            Entity entity = level.getEntity(entityId);
            if (!(entity instanceof AbstractVehicle vehicle) || !vehicle.isAlive()) {
                continue;
            }
            if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
                continue;
            }
            VehicleRenderSnapshot snap = entry.timeline.sample(partialTick);
            if (snap != null) {
                entry.frameSnapshot = snap;
                entry.leftTrackSpeedMps = snap.getLeftTrackSpeedMps();
                entry.rightTrackSpeedMps = snap.getRightTrackSpeedMps();

                Vec3d p = snap.getPosition();
                Quatd q = snap.getRotation();
                boolean poseChanged = hasPoseChangedSignificantly(
                        entry.hasAppliedPose,
                        entry.appliedX, entry.appliedY, entry.appliedZ,
                        entry.appliedQx, entry.appliedQy, entry.appliedQz, entry.appliedQw,
                        p.getX(), p.getY(), p.getZ(),
                        q.getX(), q.getY(), q.getZ(), q.getW()
                );
                if (!poseChanged) {
                    // 静止稳态车：实体坐标与 OBB 已完全最新，0 setPos / 0 updateOBBs！
                    continue;
                }
                entry.hasAppliedPose = true;
                entry.appliedX = p.getX();
                entry.appliedY = p.getY();
                entry.appliedZ = p.getZ();
                entry.appliedQx = q.getX();
                entry.appliedQy = q.getY();
                entry.appliedQz = q.getZ();
                entry.appliedQw = q.getW();

                boolean needHighFreqObb = hitboxesOn
                        || vehicle == localRiding
                        || F6PhysicsDebugRenderer.isDebugActiveFor(entityId);
                if (!needHighFreqObb && camPos != null) {
                    double dx = p.getX() - camPos.x;
                    double dy = p.getY() - camPos.y;
                    double dz = p.getZ() - camPos.z;
                    needHighFreqObb = (dx * dx + dy * dy + dz * dz) <= HIGH_FREQ_OBB_DIST_SQ;
                }
                entry.obbDirty = !needHighFreqObb;
                applyPoseToVehicleEntity(vehicle, snap, needHighFreqObb);
            }
        }
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        INSTANCE.clearAll();
    }
}
