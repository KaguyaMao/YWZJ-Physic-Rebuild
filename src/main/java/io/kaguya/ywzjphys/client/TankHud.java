package io.kaguya.ywzjphys.client;

import com.mojang.blaze3d.platform.InputConstants;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.api.VehicleHudConfig;
import io.kaguya.ywzjphys.network.ServerCommanderDesignatePacket;
import io.kaguya.ywzjphys.network.ServerToggleStabilizerPacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.lwjgl.glfw.GLFW;
import org.ywzj.vehicle.all.AllKeys;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;

import java.util.Set;

/**
 * 通用受管载具 HUD 与光学覆层调度入口：
 * 完全数据驱动，依据载具配置中的 {@code hud.enabled} 自动接管 YWZJ 与原版 HUD，零硬编码特定载具 ID。
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, value = Dist.CLIENT)
public final class TankHud {
    public static final KeyMapping TOGGLE_STABILIZER_KEY = new KeyMapping(
            "key.ywzj_physic_rebuild.toggle_stabilizer",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_G,
            "key.categories.ywzj_physic_rebuild"
    );

    private static final Set<String> REPLACED = Set.of(
            "vehicle", "vehicle_scope", "vehicle_status", "vehicle_aim_at",
            "vehicle_weapon", "vehicle_hit_indicator", "vehicle_radar"
    );
    private static final Set<String> PLAYER_HUD = Set.of(
            "crosshair", "hotbar", "player_health", "armor_level", "food_level",
            "air_level", "mount_health", "jump_bar", "experience_bar", "item_name"
    );
    private static boolean designateDown;

    private TankHud() {}

    public static boolean supportsHud(AbstractVehicle vehicle) {
        if (vehicle == null || !YwzjPhysicsRegistry.isManaged(vehicle)) {
            return false;
        }
        TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        return cfg != null && cfg.hud().enabled();
    }

    public static VehicleHudConfig hudConfigOf(AbstractVehicle vehicle) {
        TrackedPhysicsConfig cfg = vehicle == null ? null
                : YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        return cfg != null ? cfg.hud() : VehicleHudConfig.defaultFor(vehicle == null ? null : vehicle.getVehicleId());
    }

    public static TrackedVehicle currentTank() {
        var mc = Minecraft.getInstance();
        if (mc.player == null || !mc.player.isAlive() || mc.player.isSpectator()
                || !(mc.player.getVehicle() instanceof TrackedVehicle tank)
                || !supportsHud(tank)) return null;
        return tank;
    }

    public static boolean hideVehicleOverlay() {
        if (currentTank() != null) return true;
        var player = Minecraft.getInstance().player;
        return player != null && player.getVehicle() == null
                && LocalVehiclePlayer.instance.vehicle instanceof TrackedVehicle tank
                && supportsHud(tank);
    }

    @SubscribeEvent
    public static void replaceVehicleLayers(RenderGuiOverlayEvent.Pre event) {
        var id = event.getOverlay().id();
        if ("ywzj_vehicle".equals(id.getNamespace()) && REPLACED.contains(id.getPath())) {
            if (hideVehicleOverlay()) event.setCanceled(true);
        } else if ("minecraft".equals(id.getNamespace()) && PLAYER_HUD.contains(id.getPath())) {
            if (currentTank() != null) event.setCanceled(true);
        }
    }

    @Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
    public static final class Registration {
        @SubscribeEvent
        public static void registerKeys(RegisterKeyMappingsEvent event) {
            event.register(TOGGLE_STABILIZER_KEY);
        }

        @SubscribeEvent
        public static void register(RegisterGuiOverlaysEvent event) {
            event.registerBelow(VanillaGuiOverlay.CHAT_PANEL.id(), "tank_instruments", (gui, g, partial, w, h) -> {
                var mc = Minecraft.getInstance();
                if (mc.options.hideGui || w <= 0 || h <= 0) return;
                var tank = currentTank();
                if (tank == null) return;
                var state = ClientTrackedStateStore.INSTANCE.getEntry(tank.getId());
                new TankDisplay(g, tank, hudConfigOf(tank), state, partial).render();
            });
        }
    }

    // Poll after YWZJ/Controllable have sampled the current tick. Holding the key never re-sends.
    @SubscribeEvent
    public static void commanderInput(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        while (TOGGLE_STABILIZER_KEY.consumeClick()) {
            if (mc.screen == null && mc.getOverlay() == null && mc.isWindowActive() && mc.player != null) {
                var tank = currentTank();
                if (tank != null) {
                    YwzjPhysNetwork.sendToServer(new ServerToggleStabilizerPacket(tank.getId()));
                    var st = ClientTrackedStateStore.INSTANCE.getEntry(tank.getId());
                    boolean nextStab = st == null || !st.isStabilizerOn();
                    Component msg = nextStab
                            ? Component.literal("火炮双轴稳定器: 开启 [STAB]").withStyle(ChatFormatting.GREEN)
                            : Component.literal("火炮双轴稳定器: 关闭 [MANUAL]").withStyle(ChatFormatting.GOLD);
                    mc.player.displayClientMessage(msg, true);
                }
            }
        }
        boolean down = AllKeys.UP.isDown() || TrackedGamepad.current().handbrake();
        boolean pressed = down && !designateDown;
        designateDown = down;
        var view = LocalVehiclePlayer.instance;
        if (!pressed || mc.screen != null || mc.getOverlay() != null || !mc.isWindowActive()
                || view.lostControl || view.viewType != LocalVehiclePlayer.ViewType.SCOPE) return;
        var tank = currentTank();
        if (tank == null) return;
        var hud = hudConfigOf(tank);
        var unit = view.getWeaponUnit();
        if (unit == null || !hud.commanderPartId().equals(unit.getId())) return;
        Vec3 target = view.scopeAimPos();
        if (target != null && target.distanceToSqr(mc.gameRenderer.getMainCamera().getPosition()) > 0.01) {
            YwzjPhysNetwork.sendToServer(new ServerCommanderDesignatePacket(tank.getId(), target.x, target.y, target.z));
        }
    }

    public static void acceptTarget(int id, Vec3 target) {
        var tank = currentTank();
        if (tank == null || tank.getId() != id) return;
        var state = ClientTrackedStateStore.INSTANCE.getEntry(id);
        if (state == null) return;
        state.designated = target;
        state.designatedUntil = tank.level().getGameTime() + 80;
        var hud = hudConfigOf(tank);
        var view = LocalVehiclePlayer.instance;
        var unit = view.getWeaponUnit();
        if (unit == null || !hud.gunnerPartId().equals(unit.getId())) return;
        // The owning player normally overwrites server aim every tick. Align once, then return control.
        if (view.viewType != LocalVehiclePlayer.ViewType.SCOPE) view.thirdPersonCameraAimAt(target, tank);
        unit.aim(target);
    }
}
