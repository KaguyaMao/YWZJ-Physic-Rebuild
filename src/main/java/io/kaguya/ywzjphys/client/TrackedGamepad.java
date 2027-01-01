package io.kaguya.ywzjphys.client;

import com.mrcrayfish.controllable.Config;
import com.mrcrayfish.controllable.Controllable;
import com.mrcrayfish.controllable.client.Action;
import com.mrcrayfish.controllable.client.ActionVisibility;
import com.mrcrayfish.controllable.client.binding.BindingContext;
import com.mrcrayfish.controllable.client.binding.BindingRegistry;
import com.mrcrayfish.controllable.client.binding.ButtonBinding;
import com.mrcrayfish.controllable.client.binding.IBindingContext;
import com.mrcrayfish.controllable.client.input.Buttons;
import com.mrcrayfish.controllable.client.input.Controller;
import com.mrcrayfish.controllable.event.ControllerEvents;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.network.ServerToggleEnginePacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.network.Channel;
import org.ywzj.vehicle.network.message.ClientVehicleAction;
import org.ywzj.vehicle.network.message.ClientVehicleChangeSeat;
import org.ywzj.vehicle.network.message.ClientVehicleSwitchWeapon;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.control.InputHandler;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.VehicleDecoyFlare;
import org.ywzj.vehicle.vehicle.weapon.VehicleGrenade;
import org.ywzj.vehicle.vehicle.weapon.VehicleMultiWeapons;

import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * 履带式载具 Controllable 手柄完整适配：
 * - 向 Controllable BindingRegistry 注册全套可改键 ButtonBinding（驾驶、主炮、同轴机枪、炮镜、变倍、
 *   多弹种切换、烟幕/干扰弹、热成像、视角/自由视角、引擎开关、切座位、载具仓库、F6 调试视图）；
 * - 通过 ControllerEvents.UPDATE_CAMERA 路由右摇杆至 LocalVehiclePlayer.handlePlayerTurn，打通
 *   1P / 炮镜 / 3P / 自由视角，并在 10×/12× 高倍炮镜下自动施加精细非线性灵敏度衰减；
 * - 通过 ControllerEvents.UPDATE_MOVEMENT 在乘车时屏蔽原版步行左摇杆输入，通过 GATHER_ACTIONS
 *   替换车内手柄 HUD 提示，确保零冲突、零串扰；
 * - 全部 Controllable 类型引用严格隔离在静态内部类 Adapter 中，未安装 Controllable 或驾驶原版
 *   ywzj_vehicle 载具时零侵入。
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class TrackedGamepad {
    private static boolean installed;
    private static TrackedVehicle riding;
    private static TrackedPadFrame frame = TrackedPadFrame.IDLE;
    private static LocalVehiclePlayer.ViewType returnView;

    private TrackedGamepad() {}

    @SubscribeEvent
    public static void setup(FMLClientSetupEvent event) {
        if (ModList.get().isLoaded("controllable")) {
            event.enqueueWork(() -> {
                Adapter.install();
                installed = true;
                YwzjPhysicRebuildMod.LOGGER.info("[YWZJ-Physic-Rebuild] Controllable gamepad integration enabled for opt-in tracked vehicles.");
            });
        }
    }

    public static boolean isToggleDebugDown() {
        return installed && Adapter.isToggleDebugDown();
    }

    /**
     * 与 SBW ControllableCompatHolder.computeControllerLookDelta 兼容的每帧视角增量公式（度）。
     */
    public static double[] computeControllerLookDelta(
            float stickX,
            float stickY,
            float yawSpeed,
            float pitchSpeed,
            boolean invertYaw,
            boolean invertPitch
    ) {
        return computeControllerLookDelta(stickX, stickY, yawSpeed, pitchSpeed, invertYaw, invertPitch, false, 1.0f);
    }

    /**
     * 带非线性微调曲线与炮镜高倍灵敏度衰减的右摇杆视角增量计算（度）。
     * - 非炮镜状态：使用 1.25 次温和响应曲线，兼顾中低推稳瞄与满推全速拉炮塔；
     * - 炮镜高倍状态：按 {@code zoom^-0.65} 自动衰减灵敏度并使用 1.35 次精细曲线（10× ≈ 0.22×，12× ≈ 0.20×），
     *   解决远距离高倍瞄准过快甩飞的问题。
     */
    public static double[] computeControllerLookDelta(
            float stickX,
            float stickY,
            float yawSpeed,
            float pitchSpeed,
            boolean invertYaw,
            boolean invertPitch,
            boolean inScope,
            float scopeZoom
    ) {
        double sx = Float.isFinite(stickX) ? Math.max(-1.0, Math.min(1.0, stickX)) : 0.0;
        double sy = Float.isFinite(stickY) ? Math.max(-1.0, Math.min(1.0, stickY)) : 0.0;
        double ys = Float.isFinite(yawSpeed) ? yawSpeed : 0.0;
        double ps = Float.isFinite(pitchSpeed) ? pitchSpeed : 0.0;

        double exponent = inScope ? 1.35 : 1.25;
        double curvedX = applyStickCurve(sx, exponent);
        double curvedY = applyStickCurve(sy, exponent);

        double zoomFactor = 1.0;
        if (inScope && Float.isFinite(scopeZoom) && scopeZoom > 1.0f) {
            zoomFactor = Math.max(0.15, 1.0 / Math.pow(scopeZoom, 0.65));
        }

        double yawDeg = ys * curvedX * 0.33 * zoomFactor * (invertYaw ? -1.0 : 1.0);
        double pitchDeg = ps * curvedY * 0.33 * zoomFactor * (invertPitch ? -1.0 : 1.0);
        return new double[]{yawDeg, pitchDeg};
    }

    private static double applyStickCurve(double raw, double exponent) {
        double abs = Math.abs(raw);
        if (abs < 1.0e-4) return 0.0;
        return Math.copySign(Math.pow(abs, exponent), raw);
    }

    /**
     * 决定 LB/RB 肩键应发送的武器切换类型：
     * - 拥有多个独立主武器槽时切换 PRIMARY；
     * - 否则若当前主炮为多弹种武器组（如 M1A2 APFSDS/HEAT、T-72B3 APFSDS/HE）时自动路由 MULTI 切弹种；
     * - 均不满足时返回 null，避免发送无效网络包。
     */
    public static ClientVehicleSwitchWeapon.WeaponSwitchType resolveSwitchType(
            boolean hasMultiplePrimaryWeapons,
            boolean currentIsMultiWeapon
    ) {
        if (hasMultiplePrimaryWeapons) {
            return ClientVehicleSwitchWeapon.WeaponSwitchType.PRIMARY;
        }
        if (currentIsMultiWeapon) {
            return ClientVehicleSwitchWeapon.WeaponSwitchType.MULTI;
        }
        return null;
    }

    /**
     * 从当前座位顺时针查找下一个空闲座位索引；无可用空位返回 -1。
     */
    public static int findNextAvailableSeat(int seatCount, int currentSeat, IntPredicate isOccupied) {
        if (seatCount <= 1) return -1;
        int start = currentSeat >= 0 && currentSeat < seatCount ? currentSeat : -1;
        for (int offset = 1; offset < seatCount; offset++) {
            int candidate = (start + offset) % seatCount;
            if (!isOccupied.test(candidate)) {
                return candidate;
            }
        }
        return -1;
    }

    private static TrackedVehicle activeVehicle() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.isSpectator() || mc.screen != null || mc.getOverlay() != null
                || !mc.isWindowActive() || !(mc.player.getVehicle() instanceof TrackedVehicle tank)
                || LocalVehiclePlayer.instance.lostControl) {
            return null;
        }
        if (YwzjPhysicsRegistry.isManaged(tank)) return tank;
        // 联机客户端仅在收到服务端物理同步包时接管，避免误介入未启用的载具
        if (mc.hasSingleplayerServer()) return null;
        var entry = ClientTrackedStateStore.INSTANCE.getEntry(tank.getId());
        return entry != null && System.currentTimeMillis() - entry.lastPacketMs < 1000L ? tank : null;
    }

    public static TrackedPadFrame current() {
        return frame;
    }

    /** 返回上一 tick 仍在驾驶的载具，仅用于打开 GUI 阻止 YWZJ 发送松键包时补发释放。 */
    public static TrackedVehicle beginTick() {
        if (!installed) return null;
        Minecraft mc = Minecraft.getInstance();
        TrackedVehicle tank = activeVehicle();
        TrackedPadFrame sample = tank == null ? TrackedPadFrame.IDLE : Adapter.read();
        LocalVehiclePlayer view = LocalVehiclePlayer.instance;
        TrackedPadFrame last = frame;
        TrackedVehicle old = riding;
        boolean sameSeat = old != null && mc.player != null && mc.player.getVehicle() == old;

        if (returnView != null && (tank != old || !sample.scope())) {
            if (sameSeat && view.viewType == LocalVehiclePlayer.ViewType.SCOPE) {
                view.switchViewType(returnView);
            }
            returnView = null;
        }
        if (last.freelook() && !sample.freelook()) {
            InputHandler.freeCamera = false;
            if (sameSeat) {
                view.playerLerpXRot = InputHandler.playerXRotO;
                view.playerLerpYRot = InputHandler.playerYRotO;
                view.playerLerpSteps = 8;
            }
        }
        riding = tank;
        frame = sample;

        if (tank == null) {
            TracksideCameraController.INSTANCE.clearGamepadAxes();
            return sameSeat && last.moving() && mc.screen != null && old.getDriver() == mc.player ? old : null;
        }

        if (TracksideCameraController.INSTANCE.isActiveFor(tank)) {
            TracksideCameraController.INSTANCE.setGamepadLeftStick(sample.x(), sample.y());
        } else {
            TracksideCameraController.INSTANCE.clearGamepadAxes();
        }

        // 刚上车或切换目标载具的首帧将 last 对齐为当前采样，防止上车按键（如 LT 交互或误触 B/X）立刻触发动作
        if (old != tank) {
            last = sample;
        }

        if (sample.justPressedLeave(last)) {
            ClientVehicleAction leave = new ClientVehicleAction();
            leave.vehicleEntityId = tank.getId();
            leave.leaveVehicle = true;
            Channel.CHANNEL.sendToServer(leave);
            return null;
        }

        if (sample.justPressedOpenInventory(last) && mc.player != null) {
            mc.player.sendOpenInventory();
            return null;
        }

        if (sample.justPressedSwitchView(last)) {
            returnView = null;
            view.switchViewType(null);
        }

        if (sample.justPressedToggleEngine(last)) {
            if (YwzjPhysicsRegistry.isManaged(tank)) {
                YwzjPhysNetwork.sendToServer(new ServerToggleEnginePacket(tank.getId()));
            } else {
                ClientVehicleAction action = new ClientVehicleAction();
                action.vehicleEntityId = tank.getId();
                action.toggleEngine = true;
                Channel.CHANNEL.sendToServer(action);
            }
        }

        if (sample.justPressedChangeSeat(last) && mc.player != null) {
            int nextSeat = selectNextSeat(tank, mc.player.getId());
            if (nextSeat >= 0) {
                returnView = null;
                ClientVehicleChangeSeat packet = new ClientVehicleChangeSeat();
                packet.vehicleEntityId = tank.getId();
                packet.toSeat = nextSeat;
                Channel.CHANNEL.sendToServer(packet);
                return null;
            }
        }

        WeaponUnit weapon = view.getWeaponUnit();

        // 倍率切换 / 视野缩放（1:1 对齐 YWZJ InputHandler.handleMagnificationChange）
        if (sample.justPressedZoom(last)) {
            if (weapon != null && view.viewType == LocalVehiclePlayer.ViewType.SCOPE) {
                weapon.switchZoom();
            } else if (view.viewType == LocalVehiclePlayer.ViewType.OPERATOR
                    || view.viewType == LocalVehiclePlayer.ViewType.THIRD_PERSON) {
                tank.toggleViewZoom();
            }
        }

        if (weapon == null) return null;

        if (sample.justPressedThermal(last) && weapon.withThermalImager()) {
            view.thermalImaging = !view.thermalImaging;
        }

        if (sample.scope() && !last.scope() && view.viewType != LocalVehiclePlayer.ViewType.SCOPE) {
            returnView = view.viewType;
            view.switchViewType(LocalVehiclePlayer.ViewType.SCOPE);
        }

        boolean currentIsMulti = weapon.getCurrentWeapon()
                .map(w -> w instanceof VehicleMultiWeapons)
                .orElse(false);

        if (sample.justPressedSwitchAmmo(last) && currentIsMulti) {
            Channel.CHANNEL.sendToServer(new ClientVehicleSwitchWeapon(
                    tank.getId(),
                    ClientVehicleSwitchWeapon.WeaponSwitchType.MULTI,
                    true
            ));
        }

        int step = sample.weaponStep(last);
        if (step != 0) {
            var switchType = resolveSwitchType(weapon.weapons.size() >= 2, currentIsMulti);
            if (switchType != null) {
                Channel.CHANNEL.sendToServer(new ClientVehicleSwitchWeapon(
                        tank.getId(),
                        switchType,
                        step > 0
                ));
            }
        }

        if (sample.justPressedSmoke(last)) {
            for (var item : weapon.independentWeapons) {
                if (item instanceof VehicleGrenade grenade && "smoke".equals(grenade.getData().getGrenade())) {
                    grenade.doClientShoot();
                } else if (item instanceof VehicleDecoyFlare flare) {
                    flare.doClientShoot();
                }
            }
        }
        return null;
    }

    private static int selectNextSeat(AbstractVehicle vehicle, int playerEntityId) {
        List<AbstractVehicle.Seat> seats = vehicle.seats;
        if (seats == null || seats.size() <= 1) return -1;
        int currentSeat = -1;
        for (int i = 0; i < seats.size(); i++) {
            Integer pid = seats.get(i).passengerId;
            if (pid != null && pid == playerEntityId) {
                currentSeat = i;
                break;
            }
        }
        return findNextAvailableSeat(seats.size(), currentSeat, idx -> {
            Integer pid = seats.get(idx).passengerId;
            return pid != null && pid >= 0;
        });
    }

    private static final class Adapter {
        private static final String CATEGORY = "key.categories.ywzj_physic_rebuild";

        private static final IBindingContext IN_VEHICLE = new IBindingContext() {
            @Override
            public boolean isActive() {
                return activeVehicle() != null;
            }

            @Override
            public boolean conflicts(IBindingContext other) {
                return other == this;
            }
        };

        private static final ButtonBinding TOGGLE_DEBUG =
                new ButtonBinding(-1, "key.ywzj_physic_rebuild.toggle_physics_debug", CATEGORY, BindingContext.IN_GAME);

        // 武器与瞄具控制
        private static final ButtonBinding VEHICLE_MAIN_FIRE =
                new ButtonBinding(Buttons.RIGHT_TRIGGER, "key.ywzj_physic_rebuild.main_fire", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_SECONDARY_FIRE =
                new ButtonBinding(Buttons.RIGHT_BUMPER, "key.ywzj_physic_rebuild.secondary_fire", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_SCOPE =
                new ButtonBinding(Buttons.LEFT_TRIGGER, "key.ywzj_physic_rebuild.scope_aim", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_ZOOM =
                new ButtonBinding(Buttons.RIGHT_THUMB_STICK, "key.ywzj_physic_rebuild.zoom_magnification", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_PREV_WEAPON =
                new ButtonBinding(-1, "key.ywzj_physic_rebuild.vehicle_prev_weapon", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_NEXT_WEAPON =
                new ButtonBinding(Buttons.LEFT_BUMPER, "key.ywzj_physic_rebuild.vehicle_next_weapon", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_SWITCH_AMMO =
                new ButtonBinding(-1, "key.ywzj_physic_rebuild.switch_ammo", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_DECOY =
                new ButtonBinding(Buttons.X, "key.ywzj_physic_rebuild.release_decoy", CATEGORY, IN_VEHICLE);

        // 驾驶、视角与载具系统控制
        private static final ButtonBinding VEHICLE_SPACE =
                new ButtonBinding(Buttons.A, "key.ywzj_physic_rebuild.move_space", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_BRAKE =
                new ButtonBinding(-1, "key.ywzj_physic_rebuild.move_shift", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_BOOST =
                new ButtonBinding(Buttons.LEFT_THUMB_STICK, "key.ywzj_physic_rebuild.move_ctrl", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_DISMOUNT =
                new ButtonBinding(Buttons.B, "key.ywzj_physic_rebuild.dismount", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_FREE_CAMERA =
                new ButtonBinding(Buttons.DPAD_LEFT, "key.ywzj_physic_rebuild.free_camera", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_THERMAL =
                new ButtonBinding(Buttons.DPAD_UP, "key.ywzj_physic_rebuild.active_thermal_imaging", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_SWITCH_VIEW =
                new ButtonBinding(Buttons.DPAD_RIGHT, "key.ywzj_physic_rebuild.switch_view", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_TOGGLE_ENGINE =
                new ButtonBinding(Buttons.DPAD_DOWN, "key.ywzj_physic_rebuild.toggle_engine", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_CHANGE_SEAT =
                new ButtonBinding(Buttons.SELECT, "key.ywzj_physic_rebuild.change_seat", CATEGORY, IN_VEHICLE);
        private static final ButtonBinding VEHICLE_OPEN_INVENTORY =
                new ButtonBinding(Buttons.Y, "key.ywzj_physic_rebuild.open_inventory", CATEGORY, IN_VEHICLE);

        private static final ButtonBinding[] VEHICLE_BINDINGS = {
                VEHICLE_MAIN_FIRE, VEHICLE_SECONDARY_FIRE, VEHICLE_SCOPE, VEHICLE_ZOOM,
                VEHICLE_PREV_WEAPON, VEHICLE_NEXT_WEAPON, VEHICLE_SWITCH_AMMO, VEHICLE_DECOY,
                VEHICLE_SPACE, VEHICLE_BRAKE, VEHICLE_BOOST, VEHICLE_DISMOUNT,
                VEHICLE_FREE_CAMERA, VEHICLE_THERMAL, VEHICLE_SWITCH_VIEW,
                VEHICLE_TOGGLE_ENGINE, VEHICLE_CHANGE_SEAT, VEHICLE_OPEN_INVENTORY
        };

        static void install() {
            BindingRegistry registry = BindingRegistry.getInstance();
            registry.register(TOGGLE_DEBUG);
            for (ButtonBinding binding : VEHICLE_BINDINGS) {
                registry.register(binding);
            }

            // 仅拦截按下事件，放行松开事件，防止上车前或打开 GUI 前按住的键卡死
            ControllerEvents.INPUT.register((controller, mapped, raw, pressed) -> {
                if (!pressed) return false;
                int button = mapped.get();
                if (button < 0) return false;
                if (button == TOGGLE_DEBUG.getButton()) {
                    return true;
                }
                if (activeVehicle() == null) return false;
                for (ButtonBinding binding : VEHICLE_BINDINGS) {
                    if (button == binding.getButton()) {
                        return true;
                    }
                }
                return false;
            });

            // 乘车时屏蔽 Controllable 对原版步行移动轴的写入，避免与载具控制串扰
            ControllerEvents.UPDATE_MOVEMENT.register(() -> activeVehicle() != null);

            // 将右摇杆输入通过 LocalVehiclePlayer.handlePlayerTurn 路由，打通 1P / 开镜 / 3P / 自由视角并适配炮镜倍率
            ControllerEvents.UPDATE_CAMERA.register((yawSpeed, pitchSpeed) -> {
                if (activeVehicle() == null) return false;
                Controller pad = openController();
                if (pad == null) return false;

                var options = Config.CLIENT.client.options;
                boolean invertYaw = Boolean.TRUE.equals(options.invertRotation.get());
                boolean invertPitch = Boolean.TRUE.equals(options.invertLook.get());
                LocalVehiclePlayer view = LocalVehiclePlayer.instance;
                if (TracksideCameraController.INSTANCE.isSideCameraActive()) {
                    TracksideCameraController.INSTANCE.setGamepadRightStick(
                            pad.getRThumbStickXValue(),
                            pad.getRThumbStickYValue(),
                            invertYaw,
                            invertPitch
                    );
                    return true;
                }
                boolean inScope = view.viewType == LocalVehiclePlayer.ViewType.SCOPE;
                WeaponUnit weapon = inScope ? view.getWeaponUnit() : null;
                float scopeZoom = weapon != null ? Math.max(1.0f, weapon.getZoom()) : 1.0f;

                double[] delta = computeControllerLookDelta(
                        pad.getRThumbStickXValue(),
                        pad.getRThumbStickYValue(),
                        yawSpeed.get(),
                        pitchSpeed.get(),
                        invertYaw,
                        invertPitch,
                        inScope,
                        scopeZoom
                );
                if (Math.abs(delta[0]) > 1.0e-6 || Math.abs(delta[1]) > 1.0e-6) {
                    // Vanilla Entity.turn(yRot, xRot) 乘以 0.15 得到角度，因此除以 0.15 与鼠标路径 1:1 对齐
                    view.handlePlayerTurn(delta[0] / 0.15, delta[1] / 0.15);
                }
                return true;
            });

            // 在车内将 Controllable 屏幕按键提示替换为载具专属提示
            ControllerEvents.RENDER_MINI_PLAYER.register(() -> TankHud.currentTank() != null);
            ControllerEvents.GATHER_ACTIONS.register((actions, visibility) -> {
                if (TankHud.currentTank() != null && Minecraft.getInstance().screen == null) {
                    actions.clear();
                    return;
                }
                if (visibility == ActionVisibility.NONE || activeVehicle() == null) return;
                actions.clear();
                WeaponUnit weapon = LocalVehiclePlayer.instance.getWeaponUnit();
                if (weapon != null) {
                    putAction(actions, VEHICLE_MAIN_FIRE, "action.ywzj_physic_rebuild.main_fire", Action.Side.RIGHT);
                    putAction(actions, VEHICLE_SECONDARY_FIRE, "action.ywzj_physic_rebuild.secondary_fire", Action.Side.RIGHT);
                    putAction(actions, VEHICLE_SCOPE, "action.ywzj_physic_rebuild.scope_aim", Action.Side.LEFT);
                    if (visibility == ActionVisibility.ALL) {
                        putAction(actions, VEHICLE_NEXT_WEAPON, "action.ywzj_physic_rebuild.switch_ammo", Action.Side.LEFT);
                        putAction(actions, VEHICLE_ZOOM, "action.ywzj_physic_rebuild.zoom", Action.Side.LEFT);
                        putAction(actions, VEHICLE_DECOY, "action.ywzj_physic_rebuild.smoke", Action.Side.LEFT);
                        if (weapon.withThermalImager()) {
                            putAction(actions, VEHICLE_THERMAL, "action.ywzj_physic_rebuild.thermal", Action.Side.RIGHT);
                        }
                        putAction(actions, VEHICLE_SWITCH_VIEW, "action.ywzj_physic_rebuild.switch_view", Action.Side.RIGHT);
                        putAction(actions, VEHICLE_CHANGE_SEAT, "action.ywzj_physic_rebuild.change_seat", Action.Side.RIGHT);
                    }
                } else {
                    putAction(actions, VEHICLE_ZOOM, "action.ywzj_physic_rebuild.zoom", Action.Side.LEFT);
                    putAction(actions, VEHICLE_SWITCH_VIEW, "action.ywzj_physic_rebuild.switch_view", Action.Side.RIGHT);
                    putAction(actions, VEHICLE_CHANGE_SEAT, "action.ywzj_physic_rebuild.change_seat", Action.Side.RIGHT);
                }
                putAction(actions, VEHICLE_OPEN_INVENTORY, "action.ywzj_physic_rebuild.open_inventory", Action.Side.RIGHT);
                putAction(actions, VEHICLE_DISMOUNT, "action.ywzj_physic_rebuild.dismount", Action.Side.RIGHT);
            });
        }

        private static void putAction(Map<ButtonBinding, Action> actions, ButtonBinding binding, String key, Action.Side side) {
            if (binding.getButton() >= 0) {
                actions.put(binding, new Action(Component.translatable(key), side));
            }
        }

        private static Controller openController() {
            Controller pad = Controllable.getController();
            return (pad != null && pad.isOpen()) ? pad : null;
        }

        private static boolean isBindingDown(Controller pad, ButtonBinding binding) {
            if (binding.isButtonDown()) return true;
            int btn = binding.getButton();
            return btn >= 0 && pad != null && pad.isButtonPressed(btn);
        }

        private static boolean isTriggerOrBindingDown(Controller pad, ButtonBinding binding) {
            int btn = binding.getButton();
            if (btn < 0) return false;
            if (pad != null) {
                if (btn == Buttons.LEFT_TRIGGER && pad.getLTriggerValue() > TrackedPadFrame.TRIGGER_THRESHOLD) {
                    return true;
                }
                if (btn == Buttons.RIGHT_TRIGGER && pad.getRTriggerValue() > TrackedPadFrame.TRIGGER_THRESHOLD) {
                    return true;
                }
            }
            return isBindingDown(pad, binding);
        }

        static boolean isToggleDebugDown() {
            return isBindingDown(openController(), TOGGLE_DEBUG);
        }

        static TrackedPadFrame read() {
            Controller pad = openController();
            if (pad == null) return TrackedPadFrame.IDLE;
            return new TrackedPadFrame(
                    pad.getLThumbStickXValue(),
                    pad.getLThumbStickYValue(),
                    isTriggerOrBindingDown(pad, VEHICLE_SCOPE),
                    isTriggerOrBindingDown(pad, VEHICLE_MAIN_FIRE),
                    isTriggerOrBindingDown(pad, VEHICLE_SECONDARY_FIRE),
                    isBindingDown(pad, VEHICLE_SPACE),
                    isBindingDown(pad, VEHICLE_BRAKE),
                    isBindingDown(pad, VEHICLE_BOOST),
                    isBindingDown(pad, VEHICLE_DISMOUNT),
                    isBindingDown(pad, VEHICLE_DECOY),
                    isBindingDown(pad, VEHICLE_FREE_CAMERA),
                    isBindingDown(pad, VEHICLE_PREV_WEAPON),
                    isBindingDown(pad, VEHICLE_NEXT_WEAPON),
                    isBindingDown(pad, VEHICLE_SWITCH_AMMO),
                    isBindingDown(pad, VEHICLE_ZOOM),
                    isBindingDown(pad, VEHICLE_THERMAL),
                    isBindingDown(pad, VEHICLE_SWITCH_VIEW),
                    isBindingDown(pad, VEHICLE_TOGGLE_ENGINE),
                    isBindingDown(pad, VEHICLE_CHANGE_SEAT),
                    isBindingDown(pad, VEHICLE_OPEN_INVENTORY)
            );
        }
    }
}
