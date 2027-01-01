package io.kaguya.ywzjphys.client;

import io.kaguya.ywzjphys.api.VehicleHudConfig;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore.ClientTrackEntry;
import io.kaguya.ywzjphys.runtime.VehicleEngineState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.ywzj.vehicle.all.AllKeys;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;
import org.ywzj.vehicle.vehicle.weapon.VehicleMultiWeapons;

import java.util.Locale;

/**
 * 通用装甲载具 HUD 渲染器：所有车型标题、贴图、座位 ID、方向示意图与弹种图标均由 {@link VehicleHudConfig} 驱动。
 */
final class TankDisplay {
    static final int WHITE = 0xfff3f3ed, DIM = 0xffc2c7bf, GREEN = 0xffa4cb55, AMBER = 0xffffc458,
            RED = 0xffff5345, PANEL = 0x6b101510;
    private final Minecraft mc = Minecraft.getInstance();
    private final TankCanvas c;
    private final TrackedVehicle vehicle;
    private final VehicleHudConfig hud;
    private final ClientTrackEntry state;
    private final WeaponUnit gun, commander;
    private final boolean scoped, sideCam, commanding, gunning;
    private final float partial, cameraYaw;
    private final String role;

    TankDisplay(GuiGraphics graphics, TrackedVehicle vehicle, VehicleHudConfig hud, ClientTrackEntry state, float partial) {
        this.hud = hud;
        this.c = new TankCanvas(graphics, hud);
        this.vehicle = vehicle;
        this.state = state;
        this.partial = partial;
        var view = LocalVehiclePlayer.instance;
        var seat = vehicle.getOwnOperatorUnit(mc.player);
        if (seat == null && view.vehicle == vehicle && view.seat != null) seat = view.seat.partUnit;
        role = seat == null ? "" : seat.getId();
        commanding = hud.commanderPartId().equals(role);
        gunning = hud.gunnerPartId().equals(role);
        scoped = view.vehicle == vehicle && view.viewType == LocalVehiclePlayer.ViewType.SCOPE;
        sideCam = TracksideCameraController.INSTANCE.isActiveFor(vehicle);
        gun = vehicle.getPartUnit(hud.gunnerPartId()).orElse(null) instanceof WeaponUnit w ? w : null;
        commander = vehicle.getPartUnit(hud.commanderPartId()).orElse(null) instanceof WeaponUnit w ? w : null;
        cameraYaw = mc.gameRenderer.getMainCamera().getYRot();
    }

    String tr(String key) {
        String customKey = "hud." + hud.textureNamespace() + "." + key;
        if (I18n.exists(customKey)) {
            return I18n.get(customKey);
        }
        String baseKey = "hud.ywzj_physic_rebuild." + key;
        if (I18n.exists(baseKey)) {
            return I18n.get(baseKey);
        }
        return key;
    }

    static String tr(VehicleHudConfig hud, String key) {
        String customKey = "hud." + hud.textureNamespace() + "." + key;
        if (I18n.exists(customKey)) {
            return I18n.get(customKey);
        }
        String baseKey = "hud.ywzj_physic_rebuild." + key;
        if (I18n.exists(baseKey)) {
            return I18n.get(baseKey);
        }
        return key;
    }

    static String bearing(float degrees) {
        int n = Math.floorMod(Math.round(degrees + 180), 360);
        return n < 10 ? "00" + n : n < 100 ? "0" + n : Integer.toString(n);
    }

    void render() {
        c.begin();
        try {
            if (sideCam) {
                renderSideCameraHint();
                return;
            }
            var main = gun == null ? null : gun.getCurrentWeapon().orElse(null);
            if (main instanceof VehicleMultiWeapons multi) main = multi.getSelectedWeapon();
            var secondary = gun == null ? null : gun.getCurrentSecondaryWeapon().orElse(null);
            boolean coax = gunning && secondary != null
                    && (AllKeys.SECONDARY_WEAPON_SHOOT.isDown() || TrackedGamepad.current().secondaryFire());
            String ammo = ammoType(main);
            if (gunning || commanding) {
                var sight = commanding ? commander : gun;
                var activeWeapon = commanding && commander != null
                        ? commander.getCurrentWeapon().orElse(null)
                        : (coax ? secondary : main);
                if (activeWeapon instanceof VehicleMultiWeapons multiActive) activeWeapon = multiActive.getSelectedWeapon();
                boolean ready = activeWeapon == null || (!activeWeapon.isReloading() && activeWeapon.getRemainAmmo() > 0);
                int ammoCount = activeWeapon == null ? 0 : Math.max(0, activeWeapon.getRemainAmmo());
                if (sight != null) {
                    TankOptics.draw(c, hud, sight, state, scoped, commanding, coax, ammo, ready, ammoCount, partial);
                }
            }
            compass();
            crew();
            instruments();
            if (gunning || commanding) weapons(main, secondary, ammo, coax);
            if (state != null && state.isCookingOff()) {
                c.rect(c.cx - 105, 27, 210, 24, 0xc88a1e0d);
                c.center(tr("fire"), c.cx, 33, WHITE, 1.45f);
            }
        } finally {
            c.end();
        }
    }

    private void renderSideCameraHint() {
        TracksideCameraController.SideCamMode camMode = TracksideCameraController.INSTANCE.getMode();
        String sideTitle = camMode == TracksideCameraController.SideCamMode.RIGHT
                ? "右侧履带机位 [R]"
                : "左侧履带机位 [L]";
        String banner = sideTitle + " · WASD/左摇杆 移位 · ↑↓←→/右摇杆 转向 · PgUp/Dn 升降 · Ctrl 慢调 · R 复位 · F1 隐藏";
        float scale = 0.88f;
        int bw = Math.min(c.w - 16, Math.max(160, Math.round(c.font.width(banner) * scale) + 18));
        c.rect(c.cx - bw / 2, 6, bw, 15, PANEL);
        c.center(banner, c.cx, 10, WHITE, scale);
    }

    private String resolveVehicleTitle() {
        if (hud.displayName() != null && !hud.displayName().isBlank()) {
            return hud.displayName();
        }
        ResourceLocation id = vehicle.getVehicleId();
        if (id != null) {
            String key = "vehicle." + id.getNamespace() + "." + id.getPath();
            if (I18n.exists(key)) {
                return I18n.get(key);
            }
            return id.getPath().toUpperCase(Locale.ROOT);
        }
        return "";
    }

    // The 4096 px strip contains one complete turn. South is at texel 230, north at 2278.
    private void compass() {
        int y = c.h - 41;
        int half = Math.min(259, (c.w - 454) / 2);
        float u = 230 + Mth.wrapDegrees(cameraYaw) * (4096f / 360f);
        int span = Math.round(half * 2 * 110f / 40);
        u = (u - span * .5f + 4096) % 4096;
        int left = Math.min(span, 4096 - (int) u);
        int pixels = Math.round(half * 2f * left / span);
        c.slice("compass_strip", c.cx - half, y, pixels, 26, u, 0, left, 72, 4096, 110, WHITE);
        if (pixels < half * 2) {
            c.slice("compass_strip", c.cx - half + pixels, y, half * 2 - pixels, 26, 0, 0,
                    span - left, 72, 4096, 110, WHITE);
        }
        // Keep whole labels on both sides of the fixed heading, including the 359°/000° seam.
        float pixelsPerDegree = half * 2f * 4096 / (span * 360f);
        int nearest = Math.round(cameraYaw / 15) * 15;
        for (int mark = nearest - 75; mark <= nearest + 75; mark += 15) {
            int dx = Math.round((mark - cameraYaw) * pixelsPerDegree);
            if (Math.abs(dx) >= 29 && Math.abs(dx) <= half - 11) {
                c.center(bearing(mark), c.cx + dx, y + 28, DIM, 1f);
            }
        }
        c.rect(c.cx - 14, y + 24, 29, 16, 0xff171a16);
        c.center(bearing(cameraYaw), c.cx, y + 27, WHITE, 1.24f);
        for (int i = 0; i < 5; i++) c.rect(c.cx - 4 + i, y + 1 + i, 9 - i * 2, 1, WHITE);
        c.rect(c.cx, y + 6, 1, 4, WHITE);
    }

    private void crew() {
        int rows = Math.max(2, vehicle.seats.size());
        int x = 112, y = c.h - 23 - rows * 18;
        direction(63, c.h - 56);
        c.left(resolveVehicleTitle(), x, y - 22, WHITE, 1.35f);
        for (var seat : vehicle.seats) {
            var part = seat.partUnit;
            var rider = part.getOwner();
            String id = part.getId();
            boolean local = id.equals(role);
            int color = local ? GREEN : rider != null ? WHITE : 0xb6c2c7bf;
            c.rect(x, y - 1, 15, 15, local ? 0xe69dc653 : 0x87141b15);
            c.center(Integer.toString(seat.seatIndex + 1), x + 8, y + 2, local ? 0xff1c2415 : color, 1.12f);
            String seatLabel = tr(id);
            c.left(seatLabel, x + 20, y + 2, color, 1.13f);
            String name = rider == null ? "—" : rider.getName().getString();
            int start = x + 24 + Math.round(c.font.width(seatLabel) * 1.13f);
            int available = Math.max(0, Math.min(113, c.cx - 230 - start));
            c.left(c.font.plainSubstrByWidth(name, available), start, y + 2, color, 1f);
            y += 18;
        }
    }

    private void drivetrain(int x, int y) {
        int speed = (int) Math.round(vehicle.getDeltaMovement().horizontalDistance() * 72.0);
        c.right(Integer.toString(speed), x + 31, y + 5, WHITE, 1.94f);
        c.left("km/h", x + 36, y + 11, DIM, 1.04f);
        if (state == null) return;
        String gear = state.currentGear < 0 ? "R" + -state.currentGear
                : state.currentGear == 0 ? "N" : Integer.toString(state.currentGear);
        boolean running = state.engineState == VehicleEngineState.STATE_RUNNING;
        boolean starting = state.engineState == VehicleEngineState.STATE_STARTING;
        boolean stopping = state.engineState == VehicleEngineState.STATE_STOPPING;
        int color = state.isEngineDisabled() ? RED : running ? WHITE : AMBER;
        c.center(gear, x + 77, y + 6, color, 1.5f);
        float rpm = starting || stopping ? state.engineStartProgress : state.rpmNormalized;
        c.bar(x + 4, y + 25, 83, 3, rpm, color);
        for (int i = 1; i < 10; i++) c.rect(x + 4 + Math.round(i * 8.3f), y + 25, 1, 3, 0xcf182018);
        if (!running && !state.isEngineDisabled()) {
            String msg = switch (state.engineState) {
                case VehicleEngineState.STATE_STARTING -> tr("starting") + " " + Math.round(rpm * 100) + "%";
                case VehicleEngineState.STATE_STOPPING -> tr("stopping");
                default -> "[" + AllKeys.TOGGLE_ENGINE.getTranslatedKeyMessage().getString() + "] " + tr("start");
            };
            c.center(msg, c.cx, y - 17, color, 1.15f);
        }
    }

    private static int health(int pct, boolean broken) {
        if (broken || pct <= 0) return RED;
        if (pct <= 35) return 0xffff853e;
        if (pct <= 70) return AMBER;
        return WHITE;
    }

    // The same instrument strip is visible from both stations. Network-only instruments
    // stay blank until the first telemetry packet arrives for the current vehicle.
    private void instruments() {
        int x = c.cx, y = c.h - 81;
        if (state != null) {
            module(x - 193, y, "ammo_sabot", state.ammoRackPct, state.isCookingOff());
            module(x - 160, y, "tank_side", state.turretPct, state.isTurretDisabled());
            module(x + 147, y, "component_gear", state.enginePct, state.isEngineDisabled());
            track(x + 176, y, "L", state.leftTrackPct, state.isLeftTrackDisabled());
            track(x + 197, y, "R", state.rightTrackPct, state.isRightTrackDisabled());
        }
        tilt(x - 122, y + 12, vehicle.getXRot(), "tank_side");
        drivetrain(x - 101, y);
        float hp = state == null ? vehicle.getHealth() / Math.max(1f, vehicle.getMaxHealth())
                : state.hullHp / Math.max(1f, state.hullMaxHp);
        int pct = Math.round(100 * Mth.clamp(hp, 0, 1));
        int color = pct > 70 ? GREEN : health(pct, false);
        c.center(pct + "%", x + 20, y + 4, color, 1.26f);
        c.bar(x - 9, y + 19, 59, 8, hp, color);
        for (int i = 1; i < 5; i++) c.rect(x - 9 + 12 * i, y + 19, 1, 8, 0xab162214);
        if (vehicle.energyInfo != null && vehicle.energyInfo.energyCapacity > 0) {
            float fuel = Mth.clamp(vehicle.getEnergy() / vehicle.energyInfo.energyCapacity, 0, 1);
            c.center(tr("fuel"), x + 74, y + 1, DIM, 1f);
            c.center(Math.round(fuel * 100) + "%", x + 74, y + 13, fuel < .15f ? AMBER : WHITE, 1.04f);
            c.bar(x + 59, y + 25, 30, 3, fuel, fuel < .15f ? AMBER : DIM);
        }
        tilt(x + 110, y + 12, vehicle.getZRot(), "tank_front");
        if (state != null && (state.isEngineDisabled() || state.isLeftTrackDisabled() || state.isRightTrackDisabled()
                || state.isTurretDisabled() || state.isCookingOff())) {
            String alert = state.isCookingOff() ? "rack" : state.isEngineDisabled() ? "engine"
                    : state.isLeftTrackDisabled() && state.isRightTrackDisabled() ? "tracks"
                    : state.isLeftTrackDisabled() ? "left" : state.isRightTrackDisabled() ? "right" : "turret_damage";
            c.image("repair_icon", x + 116, y - 22, 18, 18, RED);
            c.left(tr(alert), x + 138, y - 17, RED, 1.13f);
        }
    }

    private void module(int x, int y, String icon, int pct, boolean disabled) {
        int color = health(pct, disabled);
        if ("ammo_sabot".equals(icon)) c.image(icon, x - 15, y + 4, 30, 15, color);
        else {
            int r = "component_gear".equals(icon) ? 23 : 16;
            c.image(icon, x - r, y + 11 - r, 2 * r, 2 * r, color);
        }
        c.bar(x - 12, y + 25, 24, 3, pct / 100f, color);
    }

    private void track(int x, int y, String side, int pct, boolean disabled) {
        int color = health(pct, disabled);
        c.center(side, x, y + 6, color, 1.25f);
        c.bar(x - 8, y + 25, 16, 3, pct / 100f, color);
    }

    private void direction(int x, int y) {
        // Both turret and CITV angles in the snapshot are signed in local physics coordinates.
        // Prefer the interpolated YWZJ world axes, including the commander's turret parent.
        float body = Mth.wrapDegrees(vehicle.getYRot() - cameraYaw);
        float barrel = gun == null ? body : worldYaw(gun) - cameraYaw;
        float optic = commander == null ? barrel : worldYaw(commander) - cameraYaw;
        boolean dial = hud.useScopeCompassDial() && gunning && scoped;
        if (!dial) c.image("instrument_disc", x - 39, y - 39, 78, 78, WHITE);
        c.rotate(x, y, body);
        if (dial) c.image(hud.scopeCompassDialIcon(), -47, -47, 94, 94, WHITE);
        else c.image(hud.directionBodyIcon(), -43, -43, 86, 86, WHITE);
        c.restore();
        c.rotate(x, y, barrel);
        c.image(hud.directionGunIcon(), -43, -43, 86, 86,
                state != null && state.isTurretDisabled() ? RED : WHITE);
        c.restore();
        if (commander != null && commander.getOwner() != null) {
            c.rotate(x, y, optic);
            c.slice("commander_arrow", -5, -36, 10, 14, 56, 38, 16, 28, 128, 128, GREEN);
            c.restore();
        }
        c.rect(x - 1, y - 40, 2, 6, WHITE);
    }

    private float worldYaw(WeaponUnit unit) {
        float pitch = Mth.rotLerp(partial, unit.xRotO, unit.getXRot());
        float yaw = Mth.rotLerp(partial, unit.yRotO, unit.getYRot());
        var v = unit.worldVec(pitch, yaw);
        return (float) Math.toDegrees(Math.atan2(-v.x, v.z));
    }

    private void tilt(int x, int y, float angle, String icon) {
        c.image("tilt_gauge", x - 13, y - 13, 26, 26, 0x80ffffff);
        c.rotate(x, y, angle);
        c.image(icon, -10, -11, 20, 20, Math.abs(angle) >= 35 ? AMBER : WHITE);
        c.restore();
        c.center(Math.round(angle) + "°", x, y + 11, WHITE, 1f);
    }

    private static String ammoType(AbstractVehicleWeapon<?> primary) {
        if (primary == null || primary.getData().getWeaponId() == null) return "";
        String path = primary.getData().getWeaponId().getPath().toLowerCase(Locale.ROOT);
        if (path.contains("hesh")) return "HESH";
        if (path.endsWith("_heat") || path.contains("heat")) return "HEAT";
        if (path.endsWith("_he") || path.contains("he_frag") || path.contains("hefrag")) return "HE-FRAG";
        if (path.contains("atgm") || path.contains("missile")) return "ATGM";
        if (path.contains("apfsds") || path.contains("sabot")) return "APFSDS";
        if (path.contains("apds")) return "APDS";
        if (path.contains("smoke")) return "SMOKE";
        int idx = path.lastIndexOf('_');
        return idx >= 0 && idx + 1 < path.length()
                ? path.substring(idx + 1).toUpperCase(Locale.ROOT)
                : "APFSDS";
    }

    private void weapons(AbstractVehicleWeapon<?> main, AbstractVehicleWeapon<?> secondary, String type, boolean coax) {
        if (gun == null) return;
        var stock = state == null ? null : state.ammo;
        int y = c.h - 58;
        int x = c.w - 23;
        var cmdWeapon = commanding && commander != null ? commander.getCurrentWeapon().orElse(null) : null;
        if (cmdWeapon instanceof VehicleMultiWeapons multi) cmdWeapon = multi.getSelectedWeapon();
        String shell = hud.resolveAmmoIcon(type);
        String mg = hud.coaxIcon();
        if (cmdWeapon != null) {
            int color = ammoColor(cmdWeapon);
            c.image(mg, x - 190, y - 5, 61, 31, color);
            c.left(commanderWeaponLabel(cmdWeapon), x - 122, y + 4, color, 1.29f);
            Integer reserve = stock == null ? null : stock.coax();
            c.right(count(cmdWeapon, reserve), x, y + 2, color, 1.45f);
            float progress = cmdWeapon.getRemainAmmo() > 0 ? 1 : 0;
            if (cmdWeapon.isReloading() && cmdWeapon.getData().getReload() != null) {
                int duration = Math.max(1, cmdWeapon.getData().getReload().getTime());
                progress = 1 - Math.max(0, cmdWeapon.getReloadTime() - partial) / duration;
            }
            c.bar(x - 120, y + 20, 120, 3, progress, color);
            compactAmmo(main, shell, x - 190, y + 28, stock == null ? null : stock.cannon());
            if (!gun.independentWeapons.isEmpty()) compactAmmo(gun.independentWeapons.get(0),
                    "ammo_smoke", x - 83, y + 28, stock == null ? null : stock.smoke());
            return;
        }
        var active = coax ? secondary : main;
        if (active != null) {
            int color = ammoColor(active);
            c.image(coax ? mg : shell, x - 190, y - 5, 61, 31, color);
            c.left(coax ? hud.coaxLabel() : type, x - 122, y + 4, color, 1.29f);
            Integer reserve = stock == null ? null : coax ? stock.coax() : stock.cannon();
            c.right(count(active, reserve), x, y + 2, color, 1.45f);
            float progress = active.getRemainAmmo() > 0 ? 1 : 0;
            if (active.isReloading() && active.getData().getReload() != null) {
                int duration = Math.max(1, active.getData().getReload().getTime());
                progress = 1 - Math.max(0, active.getReloadTime() - partial) / duration;
            }
            c.bar(x - 120, y + 20, 120, 3, progress, color);
        }
        compactAmmo(coax ? main : secondary, coax ? shell : mg, x - 190, y + 28,
                stock == null ? null : coax ? stock.cannon() : stock.coax());
        if (!gun.independentWeapons.isEmpty()) compactAmmo(gun.independentWeapons.get(0),
                "ammo_smoke", x - 83, y + 28, stock == null ? null : stock.smoke());
    }

    private static String commanderWeaponLabel(AbstractVehicleWeapon<?> weapon) {
        if (weapon == null || weapon.getData().getWeaponId() == null) return "RWS";
        String path = weapon.getData().getWeaponId().getPath().toLowerCase(Locale.ROOT);
        int sep = path.indexOf('_');
        String head = sep > 0 ? path.substring(0, sep) : path;
        return head.isBlank() ? "RWS" : head.toUpperCase(Locale.ROOT) + " RWS";
    }

    private int ammoColor(AbstractVehicleWeapon<?> weapon) {
        return weapon.isReloading() ? AMBER : weapon.getRemainAmmo() <= 0 ? RED : WHITE;
    }

    private String count(AbstractVehicleWeapon<?> weapon, Integer stock) {
        String reserve = stock == null ? "--" : stock < 0 ? "∞" : Integer.toString(stock);
        return Math.max(0, weapon.getRemainAmmo()) + " / " + reserve;
    }

    private void compactAmmo(AbstractVehicleWeapon<?> weapon, String icon, int x, int y, Integer stock) {
        if (weapon == null) return;
        int color = ammoColor(weapon);
        c.image(icon, x, y, 37, 18, color);
        c.left(count(weapon, stock), x + 40, y + 5, color, 1.03f);
    }
}
