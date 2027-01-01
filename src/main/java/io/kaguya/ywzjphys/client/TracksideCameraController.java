package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.lwjgl.glfw.GLFW;
import org.ywzj.vehicle.custom.part.data.WeaponUnitData;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

/**
 * 通用履带载具“炮手位左右履带侧拍电影机位”控制器（零车型硬编码，彻底替代已移除的座舱内视角）：
 * <ul>
 *   <li>在炮手位按切换视角键（{@code AllKeys.SWITCH_VIEW} / 手柄切视角键）时，在
 *       {@code 第三人称 → 炮镜 → 左侧履带旁高位机位 → 右侧履带旁高位机位 → 第三人称} 间无缝循环；</li>
 *   <li>彻底屏蔽无内构的 {@code OPERATOR} 空壳座舱视角，非炮手位仅在第三人称与光学瞄具（如车长电摇）之间切换；</li>
 *   <li>在左右侧拍机位下：支持 <b>WASD / 手柄左摇杆</b> 沿机位水平朝向无极精调摄像机位置，
 *       支持 <b>方向键 ↑↓←→ / 手柄右摇杆</b> 无极精调摄像机方向（并支持 {@code PageUp/PageDown} 微调高度、
 *       按住 {@code LeftCtrl} 慢速精细推摇、按 {@code R} 一键复原黄金构图），且自动锁定车辆运动与炮塔追踪避免拍片穿帮。</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class TracksideCameraController {
    public static final TracksideCameraController INSTANCE = new TracksideCameraController();

    public enum SideCamMode {
        OFF,
        LEFT,
        RIGHT
    }

    /** 视角切换纯数学输出结果（供运行时与 JUnit 单元测试同源验证）。 */
    public record SwitchOutcome(LocalVehiclePlayer.ViewType targetViewType, SideCamMode targetSideMode) {}

    /** 单侧机位的车体局部位置与相对偏航/俯仰角（单位：m / 度）。 */
    public record CameraRigPose(
            double localX,
            double localY,
            double localZ,
            float relYawDeg,
            float relPitchDeg
    ) {}

    /** 距履带外侧默认水平间距（m）。 */
    public static final double DEFAULT_SIDE_CLEARANCE_M = 1.35;
    /** 履带顶缘上方默认抬高量（m），落在“履带旁边高一点”的黄金俯拍高度。 */
    public static final double DEFAULT_ABOVE_TRACK_TOP_M = 0.58;
    /** 默认沿车长方向微偏后量（m），便于将整条 3D 履带、负重轮与炮塔收入同一画框。 */
    public static final double DEFAULT_LONGITUDINAL_Z_M = -0.35;
    /** 默认水平夹角（度，相对车头向前偏内 22°，正值朝右内侧看、负值朝左内侧看）。 */
    public static final float DEFAULT_INWARD_YAW_DEG = 68.0f;
    /** 默认微俯视倾角（度，正值向下俯视履带与地表扬尘）。 */
    public static final float DEFAULT_PITCH_DEG = 11.0f;

    /** 微调速率与安全范围限制。 */
    public static final double MOVE_SPEED_MPS = 2.4;
    public static final double VERTICAL_SPEED_MPS = 1.8;
    public static final float LOOK_SPEED_DEG_PER_SEC = 55.0f;
    public static final float FINE_SPEED_MULTIPLIER = 0.35f;
    public static final double MAX_HORIZONTAL_OFFSET_M = 10.0;
    public static final double MIN_VERTICAL_OFFSET_M = -1.2;
    public static final double MAX_VERTICAL_OFFSET_M = 6.0;
    public static final float MAX_PITCH_DEG = 75.0f;

    private static final class SideAdjustState {
        double offsetX = 0.0;
        double offsetY = 0.0;
        double offsetZ = 0.0;
        float yawOffsetDeg = 0.0f;
        float pitchOffsetDeg = 0.0f;

        void reset() {
            offsetX = 0.0;
            offsetY = 0.0;
            offsetZ = 0.0;
            yawOffsetDeg = 0.0f;
            pitchOffsetDeg = 0.0f;
        }
    }

    private SideCamMode mode = SideCamMode.OFF;
    private int boundVehicleId = -1;
    private final SideAdjustState leftState = new SideAdjustState();
    private final SideAdjustState rightState = new SideAdjustState();
    private long lastUpdateNanos = 0L;
    private boolean resetKeyWasDown = false;

    // 手柄实时遥测（由 TrackedGamepad 每帧/每 tick 注入）
    private volatile float padLeftX = 0.0f;
    private volatile float padLeftY = 0.0f;
    private volatile float padRightX = 0.0f;
    private volatile float padRightY = 0.0f;

    private TracksideCameraController() {}

    public SideCamMode getMode() {
        return mode;
    }

    public boolean isSideCameraActive() {
        return mode != SideCamMode.OFF && isLocalPlayerInManagedGunnerSeat(LocalVehiclePlayer.instance);
    }

    public boolean isActiveFor(@Nullable AbstractVehicle vehicle) {
        return vehicle != null && isSideCameraActive() && LocalVehiclePlayer.instance.vehicle == vehicle;
    }

    public void setGamepadLeftStick(float rawX, float rawY) {
        this.padLeftX = applyStickDeadzoneAndCurve(rawX, 0.16f, 1.35f);
        this.padLeftY = applyStickDeadzoneAndCurve(rawY, 0.16f, 1.35f);
    }

    public void setGamepadRightStick(float rawX, float rawY, boolean invertYaw, boolean invertPitch) {
        float x = applyStickDeadzoneAndCurve(rawX, 0.16f, 1.35f);
        float y = applyStickDeadzoneAndCurve(rawY, 0.16f, 1.35f);
        this.padRightX = invertYaw ? -x : x;
        this.padRightY = invertPitch ? -y : y;
    }

    public void clearGamepadAxes() {
        this.padLeftX = 0.0f;
        this.padLeftY = 0.0f;
        this.padRightX = 0.0f;
        this.padRightY = 0.0f;
    }

    public void deactivate() {
        this.mode = SideCamMode.OFF;
        this.lastUpdateNanos = 0L;
        clearGamepadAxes();
    }

    public void resetAll() {
        deactivate();
        this.boundVehicleId = -1;
        this.leftState.reset();
        this.rightState.reset();
    }

    public void resetCurrentOffset() {
        if (mode == SideCamMode.LEFT) {
            leftState.reset();
        } else if (mode == SideCamMode.RIGHT) {
            rightState.reset();
        }
    }

    /** 判断指定本地玩家是否正坐在受管履带载具的炮手位（零车型硬编码，按配置 gunnerPartId 识别）。 */
    public static boolean isLocalPlayerInManagedGunnerSeat(@Nullable LocalVehiclePlayer localPlayer) {
        if (localPlayer == null || !(localPlayer.vehicle instanceof TrackedVehicle tank)) {
            return false;
        }
        if (!YwzjPhysicsRegistry.isManaged(tank) || localPlayer.seat == null || localPlayer.seat.partUnit == null) {
            return false;
        }
        return isGunnerPart(tank, localPlayer.seat.partUnit);
    }

    public static boolean isGunnerPart(AbstractVehicle vehicle, @Nullable PartUnit<?> part) {
        if (vehicle == null || part == null) return false;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        String gunnerId = (config != null && config.hud() != null && config.hud().gunnerPartId() != null)
                ? config.hud().gunnerPartId()
                : "turret";
        return gunnerId.equals(part.getId());
    }

    /**
     * 纯函数视角切换状态机（完全移除无内构 {@code OPERATOR} 座舱视角，并在炮手位接入左右履带侧拍机位）：
     * <ul>
     *   <li>炮手位循环（{@code requested == null}）：{@code THIRD_PERSON → SCOPE → SIDE_LEFT → SIDE_RIGHT → THIRD_PERSON}；</li>
     *   <li>非炮手位循环（{@code requested == null}）：有瞄具则 {@code THIRD_PERSON ↔ SCOPE}，无瞄具则保持 {@code THIRD_PERSON}；</li>
     *   <li>显式请求 {@code OPERATOR} 时强制映射回 {@code THIRD_PERSON}（彻底封死空壳座舱内视角）。</li>
     * </ul>
     */
    public static SwitchOutcome computeNextSwitch(
            boolean isGunnerSeat,
            boolean hasOpticalSight,
            LocalVehiclePlayer.ViewType currentViewType,
            SideCamMode currentSideMode,
            @Nullable LocalVehiclePlayer.ViewType requestedViewType
    ) {
        if (requestedViewType != null) {
            if (requestedViewType == LocalVehiclePlayer.ViewType.OPERATOR) {
                return new SwitchOutcome(LocalVehiclePlayer.ViewType.THIRD_PERSON, SideCamMode.OFF);
            }
            return new SwitchOutcome(requestedViewType, SideCamMode.OFF);
        }

        if (isGunnerSeat) {
            if (currentSideMode == SideCamMode.LEFT) {
                return new SwitchOutcome(LocalVehiclePlayer.ViewType.OPERATOR, SideCamMode.RIGHT);
            }
            if (currentSideMode == SideCamMode.RIGHT) {
                return new SwitchOutcome(LocalVehiclePlayer.ViewType.THIRD_PERSON, SideCamMode.OFF);
            }
            if (currentViewType == LocalVehiclePlayer.ViewType.THIRD_PERSON) {
                return hasOpticalSight
                        ? new SwitchOutcome(LocalVehiclePlayer.ViewType.SCOPE, SideCamMode.OFF)
                        : new SwitchOutcome(LocalVehiclePlayer.ViewType.OPERATOR, SideCamMode.LEFT);
            }
            // 从 SCOPE（或任意非侧拍态）下一步进入左侧履带旁拍片机位
            return new SwitchOutcome(LocalVehiclePlayer.ViewType.OPERATOR, SideCamMode.LEFT);
        }

        // 非炮手位（车长电摇位 / 驾驶员位）：彻底跳过 OPERATOR 空壳座舱视角
        if (hasOpticalSight && currentViewType != LocalVehiclePlayer.ViewType.SCOPE) {
            return new SwitchOutcome(LocalVehiclePlayer.ViewType.SCOPE, SideCamMode.OFF);
        }
        return new SwitchOutcome(LocalVehiclePlayer.ViewType.THIRD_PERSON, SideCamMode.OFF);
    }

    /**
     * 在 {@code LocalVehiclePlayer.switchViewType} 入口调用：
     * 决定本次切换后的实际目标 {@link LocalVehiclePlayer.ViewType} 并同步更新侧拍模式。
     */
    public LocalVehiclePlayer.ViewType handleSwitchViewType(
            LocalVehiclePlayer localPlayer,
            @Nullable LocalVehiclePlayer.ViewType requestedViewType
    ) {
        if (localPlayer == null || !(localPlayer.vehicle instanceof TrackedVehicle tank)
                || !YwzjPhysicsRegistry.isManaged(tank)) {
            deactivate();
            return requestedViewType;
        }
        PartUnit<?> part = localPlayer.seat != null ? localPlayer.seat.partUnit : null;
        if (part == null && localPlayer.getPlayer() != null) {
            part = tank.getOwnOperatorUnit(localPlayer.getPlayer());
        }
        boolean isGunner = isGunnerPart(tank, part);
        boolean hasSight = part instanceof WeaponUnit wu
                && wu.getOpticalSightType() != WeaponUnitData.OpticalSightType.NONE;

        if (boundVehicleId != tank.getId()) {
            boundVehicleId = tank.getId();
            leftState.reset();
            rightState.reset();
        }

        SwitchOutcome next = computeNextSwitch(isGunner, hasSight, localPlayer.viewType, this.mode, requestedViewType);
        this.mode = next.targetSideMode();
        this.lastUpdateNanos = 0L;
        if (this.mode == SideCamMode.OFF) {
            clearGamepadAxes();
        }
        return next.targetViewType();
    }

    /** 纯函数计算指定车型左右履带旁高位默认机位（车体局部 MC 右手系：+X 左，+Y 上，+Z 前）。 */
    public static CameraRigPose computeDefaultPose(double hullHalfWidthM, double trackTopYM, SideCamMode mode) {
        double safeHalfW = Math.max(1.2, Math.min(3.5, Double.isFinite(hullHalfWidthM) ? hullHalfWidthM : 1.85));
        double safeTopY = Math.max(0.8, Math.min(2.5, Double.isFinite(trackTopYM) ? trackTopYM : 1.25));
        double sideSign = (mode == SideCamMode.RIGHT) ? -1.0 : 1.0;
        double localX = sideSign * (safeHalfW + DEFAULT_SIDE_CLEARANCE_M);
        double localY = safeTopY + DEFAULT_ABOVE_TRACK_TOP_M;
        double localZ = DEFAULT_LONGITUDINAL_Z_M;
        float relYawDeg = (mode == SideCamMode.RIGHT) ? -DEFAULT_INWARD_YAW_DEG : DEFAULT_INWARD_YAW_DEG;
        return new CameraRigPose(localX, localY, localZ, relYawDeg, DEFAULT_PITCH_DEG);
    }

    private static CameraRigPose computeDefaultPoseForConfig(@Nullable TrackedPhysicsConfig config, SideCamMode mode) {
        double halfW = 1.85;
        double trackTopY = 1.25;
        if (config != null) {
            halfW = config.chassis().halfExtents().getX();
            if (!config.wheels().isEmpty()) {
                double maxTop = 0.0;
                for (var w : config.wheels()) {
                    Vec3d mc = TrackedVehicleController.toMcLocal(w.center());
                    maxTop = Math.max(maxTop, mc.getY() + w.suspensionParams().getWheelRadiusM());
                }
                if (maxTop > 0.4) {
                    trackTopY = maxTop + config.trackBelt().padThicknessM();
                }
            }
        }
        return computeDefaultPose(halfW, trackTopY, mode);
    }

    /**
     * 纯函数微调步进（供运行时 60-240 FPS 渲染帧与单元测试共享）：
     * <ul>
     *   <li>{@code moveForward} (+1 前 / -1 后) 与 {@code moveRight} (+1 右 / -1 左) 沿机位当前水平朝向平移；</li>
     *   <li>{@code yawInput} (+1 右转 / -1 左转) 与 {@code pitchInput} (+1 低头 / -1 抬头) 精调镜头方向。</li>
     * </ul>
     */
    public static CameraRigPose applyFineAdjustment(
            CameraRigPose basePose,
            double curOffX, double curOffY, double curOffZ,
            float curYawOffDeg, float curPitchOffDeg,
            double moveForward, double moveRight, double moveUp,
            double yawInput, double pitchInput,
            double dtSec,
            boolean finePrecision
    ) {
        double scale = finePrecision ? FINE_SPEED_MULTIPLIER : 1.0;
        float nextYawOff = wrapDeg180(curYawOffDeg + (float) (yawInput * LOOK_SPEED_DEG_PER_SEC * scale * dtSec));
        float rawPitch = basePose.relPitchDeg() + curPitchOffDeg + (float) (pitchInput * LOOK_SPEED_DEG_PER_SEC * scale * dtSec);
        float clampedPitch = Math.max(-MAX_PITCH_DEG, Math.min(MAX_PITCH_DEG, rawPitch));
        float nextPitchOff = clampedPitch - basePose.relPitchDeg();

        float totalRelYawDeg = wrapDeg180(basePose.relYawDeg() + nextYawOff);
        double yawRad = Math.toRadians(totalRelYawDeg);
        // MC 水平前向量 = (-sin(yaw), 0, cos(yaw))，右向量 = (-cos(yaw), 0, -sin(yaw))
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        double rightX = -Math.cos(yawRad);
        double rightZ = -Math.sin(yawRad);

        double moveStep = MOVE_SPEED_MPS * scale * dtSec;
        double nextOffX = clamp(curOffX + (fwdX * moveForward + rightX * moveRight) * moveStep, -MAX_HORIZONTAL_OFFSET_M, MAX_HORIZONTAL_OFFSET_M);
        double nextOffZ = clamp(curOffZ + (fwdZ * moveForward + rightZ * moveRight) * moveStep, -MAX_HORIZONTAL_OFFSET_M, MAX_HORIZONTAL_OFFSET_M);
        double nextOffY = clamp(curOffY + moveUp * VERTICAL_SPEED_MPS * scale * dtSec, MIN_VERTICAL_OFFSET_M, MAX_VERTICAL_OFFSET_M);

        return new CameraRigPose(
                basePose.localX() + nextOffX,
                basePose.localY() + nextOffY,
                basePose.localZ() + nextOffZ,
                totalRelYawDeg,
                clampedPitch
        );
    }

    /** 将车体局部侧拍机位坐标变换为当帧同源世界坐标（0 mm / 0 ms 随车稳定同步）。 */
    public static Vec3d computeWorldPosition(Vec3d hullOriginWorld, Quatd hullRot, CameraRigPose rigPose) {
        Vec3d local = new Vec3d(rigPose.localX(), rigPose.localY(), rigPose.localZ());
        return hullOriginWorld.plus(hullRot.rotate(local));
    }

    /** 将相对车体偏航与俯仰合成为锁定水平地平线（roll = 0）的电影防抖相机四元数（对齐 YWZJ CameraMixin）。 */
    public static Quaternionf computeWorldRotation(Quatd hullRot, float relYawDeg, float relPitchDeg) {
        float hullYawDeg = ClientTrackedStateStore.quatToEulerDeg(hullRot)[1];
        float worldYawDeg = wrapDeg180(hullYawDeg + relYawDeg);
        float worldPitchDeg = Math.max(-MAX_PITCH_DEG, Math.min(MAX_PITCH_DEG, relPitchDeg));
        return new Quaternionf()
                .rotateY((float) Math.toRadians(-worldYawDeg))
                .rotateX((float) Math.toRadians(worldPitchDeg));
    }

    @Nullable
    public Vec3 resolveWorldCameraPosition(AbstractVehicle vehicle, float partialTick) {
        if (!isActiveFor(vehicle)) return null;
        CameraRigPose rig = resolveCurrentRigPose(vehicle);
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        Vec3d origin;
        Quatd rot;
        if (snap != null) {
            origin = snap.getPosition();
            rot = snap.getRotation();
        } else {
            Vec3 p = vehicle.position(partialTick);
            origin = new Vec3d(p.x, p.y, p.z);
            Quaternionf qf = vehicle.rotYXZ(partialTick);
            rot = new Quatd(qf.x, qf.y, qf.z, qf.w);
        }
        Vec3d world = computeWorldPosition(origin, rot, rig);
        return new Vec3(world.getX(), world.getY(), world.getZ());
    }

    @Nullable
    public Quaternionf resolveWorldCameraRotation(AbstractVehicle vehicle) {
        if (!isActiveFor(vehicle)) return null;
        CameraRigPose rig = resolveCurrentRigPose(vehicle);
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        Quatd rot;
        if (snap != null) {
            rot = snap.getRotation();
        } else {
            Quaternionf qf = vehicle.rotYXZ();
            rot = new Quatd(qf.x, qf.y, qf.z, qf.w);
        }
        return computeWorldRotation(rot, rig.relYawDeg(), rig.relPitchDeg());
    }

    private CameraRigPose resolveCurrentRigPose(AbstractVehicle vehicle) {
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        CameraRigPose base = computeDefaultPoseForConfig(config, mode);
        SideAdjustState st = (mode == SideCamMode.RIGHT) ? rightState : leftState;
        float yaw = wrapDeg180(base.relYawDeg() + st.yawOffsetDeg);
        float pitch = Math.max(-MAX_PITCH_DEG, Math.min(MAX_PITCH_DEG, base.relPitchDeg() + st.pitchOffsetDeg));
        return new CameraRigPose(
                base.localX() + st.offsetX,
                base.localY() + st.offsetY,
                base.localZ() + st.offsetZ,
                yaw,
                pitch
        );
    }

    /** 每渲染帧 60–240 FPS 平滑轮询 WASD / 方向键 / 左右摇杆，实时驱动电影摇臂微调。 */
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onRenderTickStart(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) return;
        INSTANCE.updateFrameAdjustment();
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        INSTANCE.resetAll();
    }

    private void updateFrameAdjustment() {
        if (mode == SideCamMode.OFF) return;

        LocalVehiclePlayer view = LocalVehiclePlayer.instance;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || !isLocalPlayerInManagedGunnerSeat(view)
                || view.viewType != LocalVehiclePlayer.ViewType.OPERATOR) {
            deactivate();
            return;
        }

        long now = System.nanoTime();
        double dt = lastUpdateNanos == 0L ? (1.0 / 60.0) : clamp((now - lastUpdateNanos) * 1.0e-9, 0.0, 0.05);
        lastUpdateNanos = now;

        if (mc.isPaused() || mc.screen != null || mc.getOverlay() != null || !mc.isWindowActive()) {
            return;
        }

        long win = mc.getWindow().getWindow();
        boolean resetDown = GLFW.glfwGetKey(win, GLFW.GLFW_KEY_R) == GLFW.GLFW_PRESS;
        if (resetDown && !resetKeyWasDown) {
            resetCurrentOffset();
        }
        resetKeyWasDown = resetDown;

        // 位置微调：WASD + 手柄左摇杆（左摇杆 y < 0 为前推，故取 -padLeftY）
        double kbFwd = (isKeyDown(win, GLFW.GLFW_KEY_W) ? 1.0 : 0.0) - (isKeyDown(win, GLFW.GLFW_KEY_S) ? 1.0 : 0.0);
        double kbRight = (isKeyDown(win, GLFW.GLFW_KEY_D) ? 1.0 : 0.0) - (isKeyDown(win, GLFW.GLFW_KEY_A) ? 1.0 : 0.0);
        double kbUp = (isKeyDown(win, GLFW.GLFW_KEY_PAGE_UP) ? 1.0 : 0.0) - (isKeyDown(win, GLFW.GLFW_KEY_PAGE_DOWN) ? 1.0 : 0.0);

        double moveFwd = clamp(kbFwd + (-padLeftY), -1.0, 1.0);
        double moveRight = clamp(kbRight + padLeftX, -1.0, 1.0);

        // 方向微调：上下左右方向键 + 手柄右摇杆
        double kbYaw = (isKeyDown(win, GLFW.GLFW_KEY_RIGHT) ? 1.0 : 0.0) - (isKeyDown(win, GLFW.GLFW_KEY_LEFT) ? 1.0 : 0.0);
        double kbPitch = (isKeyDown(win, GLFW.GLFW_KEY_DOWN) ? 1.0 : 0.0) - (isKeyDown(win, GLFW.GLFW_KEY_UP) ? 1.0 : 0.0);

        double yawIn = clamp(kbYaw + padRightX, -1.0, 1.0);
        double pitchIn = clamp(kbPitch + padRightY, -1.0, 1.0);

        if (Math.abs(moveFwd) < 1e-4 && Math.abs(moveRight) < 1e-4 && Math.abs(kbUp) < 1e-4
                && Math.abs(yawIn) < 1e-4 && Math.abs(pitchIn) < 1e-4) {
            return;
        }

        boolean fine = isKeyDown(win, GLFW.GLFW_KEY_LEFT_CONTROL) || isKeyDown(win, GLFW.GLFW_KEY_RIGHT_CONTROL);
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(view.vehicle.getVehicleId()).orElse(null);
        CameraRigPose base = computeDefaultPoseForConfig(config, mode);
        SideAdjustState st = (mode == SideCamMode.RIGHT) ? rightState : leftState;

        CameraRigPose next = applyFineAdjustment(
                base,
                st.offsetX, st.offsetY, st.offsetZ,
                st.yawOffsetDeg, st.pitchOffsetDeg,
                moveFwd, moveRight, kbUp,
                yawIn, pitchIn,
                dt,
                fine
        );
        st.offsetX = next.localX() - base.localX();
        st.offsetY = next.localY() - base.localY();
        st.offsetZ = next.localZ() - base.localZ();
        st.yawOffsetDeg = wrapDeg180(next.relYawDeg() - base.relYawDeg());
        st.pitchOffsetDeg = next.relPitchDeg() - base.relPitchDeg();
    }

    private static boolean isKeyDown(long windowHandle, int glfwKey) {
        return GLFW.glfwGetKey(windowHandle, glfwKey) == GLFW.GLFW_PRESS;
    }

    private static float applyStickDeadzoneAndCurve(float raw, float deadzone, float exponent) {
        if (!Float.isFinite(raw)) return 0.0f;
        float abs = Math.abs(raw);
        if (abs <= deadzone) return 0.0f;
        float norm = Math.min(1.0f, (abs - deadzone) / (1.0f - deadzone));
        return Math.copySign((float) Math.pow(norm, exponent), raw);
    }

    private static float wrapDeg180(float deg) {
        float r = deg % 360.0f;
        if (r > 180.0f) r -= 360.0f;
        if (r < -180.0f) r += 360.0f;
        return r;
    }

    private static double clamp(double v, double lo, double hi) {
        return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : 0.0;
    }
}
