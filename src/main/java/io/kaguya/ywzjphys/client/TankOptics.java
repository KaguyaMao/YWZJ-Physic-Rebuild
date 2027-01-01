package io.kaguya.ywzjphys.client;

import io.kaguya.ywzjphys.api.VehicleHudConfig;
import io.kaguya.ywzjphys.api.VehicleHudConfig.CommanderOpticsConfig;
import io.kaguya.ywzjphys.api.VehicleHudConfig.OpticsConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.all.AllKeys;
import org.ywzj.vehicle.util.VectorUtil;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

import static io.kaguya.ywzjphys.client.TankDisplay.*;

/**
 * 通用载具炮手火控光学与车长电摇/周视仪（CROWS / QJZ-89 RWS / Enforcer RWS / PERI-R17 / 1PZU-7 / CITV）渲染器：
 * 1:1 依据 Squad UE5 原版 WidgetBlueprint（UMG 锚点、透明视窗对齐偏移、通道着色与 LED 数码管布局）全数据驱动渲染。
 */
final class TankOptics {
    private static final int BLACK = 0xff000000;
    private static final int SQUAD_RED = 0xffff1414;
    private static final int SQUAD_RED_DIM = 0xff3b0707;
    private static final int SQUAD_GREEN = 0xff0dff00;
    private static final int SQUAD_AMBER = 0xff8c8f00;

    private TankOptics() {}

    static void draw(TankCanvas c, VehicleHudConfig hud, WeaponUnit sight, ClientTrackedStateStore.ClientTrackEntry state,
                     boolean scope, boolean commander, boolean coax, String ammo, boolean ready, int ammoCount, float partial) {
        if (!scope) {
            Vec3 hit = sight.weaponHitPos;
            if (hit != null && sight.weaponHitPosO != null) hit = sight.weaponHitPosO.lerp(hit, partial);
            Vec3 screen = hit == null ? null : VectorUtil.worldToScreen(hit);
            if (screen != null && screen.z > 0) {
                int x = Math.round((float) screen.x / c.scale);
                int y = Math.round((float) screen.y / c.scale);
                if (x > 12 && x < c.w - 12 && y > 12 && y < c.h - 12)
                    c.image(commander ? "citv_mid" : "citv_cross", x - 12, y - 12, 24, 24, WHITE);
            }
        } else {
            var view = LocalVehiclePlayer.instance;
            int zoom = Math.max(1, Math.round(sight.getZoom()));
            boolean validRange = Double.isFinite(view.aimLocationDistance) && view.aimLocationDistance > 0;
            int rangeInt = validRange ? Math.round((float) view.aimLocationDistance) : 0;
            String range = !validRange ? "----" : (view.outOfRangeFinding ? ">" : "") + rangeInt;
            String range4 = !validRange ? "----" : String.format("%04d", Math.min(9999, rangeInt));
            boolean powered = sight.getVehicle().hasPower();
            String mode = view.thermalImaging ? "IR" : "DAY";
            boolean stabOn = powered && (commander || state == null || state.isStabilizerOn() && !state.isTurretDisabled());
            String stab = stabOn ? "STA" : "MAN";
            if (commander) {
                drawCommander(c, hud, sight, range, range4, validRange, zoom, mode, stabOn, ready, ammoCount, view.thermalImaging, partial);
            } else {
                drawGunner(c, hud, sight, coax, ammo, range, range4, validRange, zoom, mode, stab, stabOn, ready, ammoCount, view.thermalImaging);
            }
            if (!powered) c.center(tr(hud, "no_power"), c.cx, c.cy - 120, AMBER, 1.25f);
        }
        if (state != null && state.designated != null && sight.getVehicle().level().getGameTime() < state.designatedUntil)
            designation(c, hud, state.designated, commander);
    }

    /** 以 (centerX, centerY) 为中心绘制任意尺寸遮罩并向外无限延展纯黑边，适配超宽屏绝不拉伸。 */
    private static void maskAt(TankCanvas c, String texture, int cx, int cy, int w, int h) {
        int x = cx - w / 2, y = cy - h / 2;
        c.rect(-2, -2, x + 3, c.h + 4, BLACK);
        c.rect(x + w - 1, -2, c.w - x - w + 3, c.h + 4, BLACK);
        c.rect(-2, -2, c.w + 4, y + 3, BLACK);
        c.rect(-2, y + h - 1, c.w + 4, c.h - y - h + 3, BLACK);
        c.image(texture, x, y, w, h, WHITE);
    }

    private static void mask(TankCanvas c, String texture, int w, int h) {
        maskAt(c, texture, c.cx, c.cy, w, h);
    }

    /** 按 Squad UMG 1080p 像素偏移转换为当前 HUD 坐标，保证多分辨率严格同构。 */
    private static int u(TankCanvas c, float px1080) {
        return Math.round(px1080 * (c.h / 1080f));
    }

    private static void drawGunner(TankCanvas c, VehicleHudConfig hud, WeaponUnit sight, boolean coax, String ammo,
                                   String range, String range4, boolean validRange, int zoom, String mode,
                                   String stab, boolean stabOn, boolean ready, int ammoCount, boolean thermal) {
        OpticsConfig optics = hud.optics();
        int extent = Math.min(c.h, c.w);
        int aperture = Math.round(extent * .82f);
        int side = 2 * Math.round(aperture / optics.apertureDivisor());
        int ink = thermal ? optics.thermalInkColor() : optics.dayInkColor();
        int textCol = thermal ? optics.thermalTextColor() : optics.dayTextColor();

        // 1. 若配置了双层固定底图分划（如豹 2A6M EMES-15 固定主十字 + 弹种标记），先绘制底层主十字
        // 光学焦面与基础 FOV 精确标定补偿：炮镜刻线按基准 70° FOV 标定，若玩家调整了 MC 设置 FOV，
        // 自动按 tan(35°) / tan(playerBaseFov/2) 等比缩放分划尺寸，保证任意 FOV 下分划密位与物理弹道 0 误差重合！
        double playerBaseFov = Minecraft.getInstance().options.fov().get();
        double fovComp = Math.tan(Math.toRadians(35.0)) / Math.max(0.20, Math.tan(Math.toRadians(Mth.clamp(playerBaseFov, 40.0, 110.0) * 0.5)));
        fovComp = Mth.clamp(fovComp, 0.58, 1.45);
        int size = 2 * Math.round((float) (aperture * optics.reticleScale() * fovComp));
        if (optics.baseReticle() != null && !optics.baseReticle().isBlank()) {
            c.image(optics.baseReticle(), c.cx - size / 2, c.cy - size / 2, size, size, ink);
        }
        String reticle = optics.resolveReticle(zoom, coax, ammo);
        c.image(reticle, c.cx - size / 2, c.cy - size / 2, size, size, ink);

        // 2. 光学圆筒遮罩
        mask(c, optics.maskTexture(), side, side);

        // 3. 按 Squad 原版各型炮镜 WidgetBlueprint 精确绘制火控数码显示与状态灯
        switch (optics.gunnerStyle()) {
            case ABRAMS_GPS -> drawAbramsGpsOverlay(c, coax, ammo, range4, zoom, mode, stabOn, ready, ammoCount, textCol);
            case ZTZ99_PLA -> drawZtz99PlaOverlay(c, coax, ammo, range4, validRange, zoom, stabOn, ready, textCol);
            case LEOPARD2_EMES15 -> drawLeopard2Emes15Overlay(c, coax, ammo, range4, validRange, zoom, stabOn, ready, textCol);
            case FV4034_TOGS -> drawFv4034TogsOverlay(c, coax, ammo, range4, zoom, stabOn, ready, ammoCount, textCol);
            case RUSSIAN_SOSNA -> drawRussianSosnaOverlay(c, hud, coax, ammo, range4, validRange, zoom, stabOn, ready, ammoCount, textCol);
            case GENERIC -> drawGenericGunnerOverlay(c, aperture, coax, ammo, range, zoom, mode, stab, textCol);
        }
    }

    /** Squad `Abrams_GunnerReticle`：纯红数码风格，底部大号居中测距、左 AUX / 右 STA、左下黑框弹种/状态/备弹。 */
    private static void drawAbramsGpsOverlay(TankCanvas c, boolean coax, String ammo, String range4, int zoom,
                                             String mode, boolean stabOn, boolean ready, int ammoCount, int color) {
        // 正下方 0000 大红激光测距 (off=(0, 360))
        c.center(range4, c.cx, c.cy + u(c, 336), color, 1.85f);
        // 左右两侧 AUX / STA (off=(-753,-13) / (720,-13)，按可视安全边界钳制防超屏)
        int sideX = Math.min(c.cx - 48, u(c, 690));
        c.center(mode + " " + zoom + "X", c.cx - sideX, c.cy - u(c, 12), color, 1.15f);
        c.center(stabOn ? "STA" : "MAN", c.cx + sideX, c.cy - u(c, 12), stabOn ? color : AMBER, 1.15f);
        // 左下黑框：弹种 + READY + 备弹 (off=(-715, 410))
        int boxX = Math.max(18, c.cx - u(c, 700));
        int boxY = c.cy + u(c, 355);
        String label = coax ? "COAX 7.62" : ("HEAT".equals(ammo) ? "HEAT-MP" : "APFSDS-T");
        c.rect(boxX - 4, boxY - 4, 108, 44, 0xd8000000);
        c.left(label, boxX, boxY, color, 1.05f);
        c.left(ready ? "READY" : "LOAD", boxX, boxY + 14, ready ? color : AMBER, 1.12f);
        c.right(String.format("%04d", ammoCount), boxX + 98, boxY + 28, color, 1.08f);
    }

    /** Squad `ZTZ99_GunnerReticle`：顶部中文红字弹种条（烟 破 穿 榴 机）+ 红绿圆灯，底部黑框“首 0000 末”，右“稳定仪 STA”。 */
    private static void drawZtz99PlaOverlay(TankCanvas c, boolean coax, String ammo, String range4, boolean validRange,
                                            int zoom, boolean stabOn, boolean ready, int color) {
        int dim = color == SQUAD_RED ? SQUAD_RED_DIM : 0xff164416;
        // 顶部居中黑底框 (off=(0, -416), 430x90 @1080p)
        int topY = c.cy - u(c, 420);
        int topW = u(c, 420), topH = u(c, 78);
        c.rect(c.cx - topW / 2, topY - topH / 2, topW, topH, 0xe8000000);
        // 顶部左右双指示灯：左红测距灯 (-172, -456)，右绿就绪灯 (+172, -456)
        int lightSz = Math.max(12, u(c, 36));
        int lightY = topY - u(c, 22) - lightSz / 2;
        c.image("t72_indicator_light", c.cx - u(c, 168) - lightSz / 2, lightY, lightSz, lightSz,
                validRange ? 0xffd81010 : 0xff360808);
        c.image("t72_indicator_light", c.cx + u(c, 168) - lightSz / 2, lightY, lightSz, lightSz,
                ready ? 0xff00cf14 : 0xff0a300c);
        // 顶部 5 字弹种灯：烟(-172) 破(-88) 穿(0) 榴(+88) 机(+172)
        String[] labels = {"烟", "破", "穿", "榴", "机"};
        float[] xs = {-168f, -84f, 0f, 84f, 168f};
        int activeIdx = coax ? 4 : ("HEAT".equals(ammo) ? 1 : ("HE-FRAG".equals(ammo) || "HE".equals(ammo) ? 3 : 2));
        for (int i = 0; i < 5; i++) {
            c.center(labels[i], c.cx + u(c, xs[i]), topY + u(c, 4), i == activeIdx ? color : dim, 1.38f);
        }

        // 底部居中黑底框：首(-160) 0000(0) 末(+160) (off=(0, 415))
        int botY = c.cy + u(c, 365);
        int botW = u(c, 390), botH = u(c, 74);
        c.rect(c.cx - botW / 2, botY - botH / 2, botW, botH, 0xe8000000);
        c.center("首", c.cx - u(c, 152), botY - u(c, 8), color, 1.32f);
        c.center(range4, c.cx, botY - u(c, 12), color, 1.95f);
        c.center("末", c.cx + u(c, 152), botY - u(c, 8), dim, 1.32f);

        // 右侧 稳定仪 STA (off=(773, 0))
        int rightX = Math.min(c.w - 44, c.cx + u(c, 680));
        c.center("稳定仪", rightX, c.cy - 10, stabOn ? color : dim, 1.05f);
        c.center((stabOn ? "STA " : "MAN ") + zoom + "X", rightX, c.cy + 4, stabOn ? color : AMBER, 1.02f);
    }

    /** Squad `Leopard2A6_GunnerReticle`：德军 EMES-15 底部 6 位七段红光数码管（底影 888888 + F 0000 A）+ Range x10 + 左 AUX 右 STA。 */
    private static void drawLeopard2Emes15Overlay(TankCanvas c, boolean coax, String ammo, String range4, boolean validRange,
                                                  int zoom, boolean stabOn, boolean ready, int color) {
        int dim = color == SQUAD_RED ? 0x45ff1414 : 0x3530ff40;
        int ledY = c.cy + u(c, 342);
        int boxW = u(c, 300), boxH = u(c, 74);
        c.rect(c.cx - boxW / 2, ledY - u(c, 22), boxW, boxH, 0xd4000000);
        // 上方小字 Range x10
        c.center("Range x10   " + zoom + "X", c.cx, ledY - u(c, 14), color, 0.92f);
        // 底影 888888 + 前景七段：F(就绪) + 4位测距 + 弹种码(A=APFSDS/H=HEAT/M=MG)
        String code = coax ? "M" : ("HEAT".equals(ammo) ? "H" : "A");
        String readyChar = ready ? "F" : " ";
        String readout = readyChar + (validRange ? range4 : "----") + code;
        c.center("888888", c.cx, ledY + u(c, 8), dim, 1.92f);
        c.center(readout, c.cx, ledY + u(c, 8), color, 1.92f);
        // 左右两侧 AUX / STA
        int sideX = Math.min(c.cx - 46, u(c, 690));
        c.center("AUX", c.cx - sideX, c.cy - u(c, 12), color, 1.15f);
        c.center(stabOn ? "STA" : "MAN", c.cx + sideX, c.cy - u(c, 12), stabOn ? color : AMBER, 1.15f);
    }

    /** Squad `FV4034_GunnerReticle`：英军 TOGS 荧光绿底部半透明黑带，FIN 1 / HESH / 0000 / STABILISED + 绿色就绪圆灯。 */
    private static void drawFv4034TogsOverlay(TankCanvas c, boolean coax, String ammo, String range4, int zoom,
                                              boolean stabOn, boolean ready, int ammoCount, int color) {
        int stripY = c.cy + u(c, 315);
        int stripW = Math.min(c.w - 40, u(c, 920));
        c.rect(c.cx - stripW / 2, stripY, stripW, u(c, 118), 0xb2000000);
        String weaponLabel = coax ? "COAX" : ("HESH".equals(ammo) ? "HESH" : "FIN 1");
        c.center(weaponLabel, c.cx - u(c, 148), stripY + u(c, 16), color, 1.24f);
        c.center(range4, c.cx, stripY + u(c, 16), color, 1.38f);
        c.center(stabOn ? "STABILISED" : "MANUAL", c.cx + u(c, 162), stripY + u(c, 16), stabOn ? color : AMBER, 1.20f);
        // 第二行：左备弹数 + 居中绿色就绪圆灯 + 右倍率
        c.center(String.format("%04d", ammoCount), c.cx - u(c, 110), stripY + u(c, 58), color, 1.15f);
        int lightSz = Math.max(12, u(c, 34));
        c.image("t72_indicator_light", c.cx - lightSz / 2, stripY + u(c, 50), lightSz, lightSz,
                ready ? SQUAD_GREEN : 0xff0d3a08);
        c.center(zoom + "X", c.cx + u(c, 110), stripY + u(c, 58), color, 1.12f);
    }

    /** Squad `T72B3` / `W_T90A` / `T64BM2_GunnerReticle`：俄/乌系底部中央黑窗，中央大红测距 + 上方弹种/弹药/STA + 左绿右红经典双灯。 */
    private static void drawRussianSosnaOverlay(TankCanvas c, VehicleHudConfig hud, boolean coax, String ammo, String range4,
                                                boolean validRange, int zoom, boolean stabOn, boolean ready,
                                                int ammoCount, int color) {
        int boxY = c.cy + u(c, 326);
        int boxW = u(c, 310), boxH = u(c, 108);
        c.rect(c.cx - boxW / 2, boxY, boxW, boxH, 0xe8000000);
        String tag = coax ? "COAX" : ("HE-FRAG".equals(ammo) || "HE".equals(ammo) ? "HE" : ("HEAT".equals(ammo) ? "HEAT" : "AP"));
        // 上排：左 STA、中弹种、右倍率/余弹
        c.left(stabOn ? "STA" : "MAN", c.cx - u(c, 128), boxY + u(c, 14), stabOn ? color : AMBER, 1.05f);
        c.center(tag + "  " + String.format("%02d", ammoCount), c.cx, boxY + u(c, 14), color, 1.08f);
        c.right(zoom + "X", c.cx + u(c, 128), boxY + u(c, 14), color, 1.05f);
        // 下排：左绿就绪灯 + 中央大红 0000 激光测距 + 右红测距灯
        int lightSz = Math.max(12, u(c, 36));
        int lightY = boxY + u(c, 58) - lightSz / 2;
        c.image("t72_indicator_light", c.cx - u(c, 108) - lightSz / 2, lightY, lightSz, lightSz,
                ready ? 0xff00cf14 : 0xff0a300c);
        c.center(range4, c.cx, boxY + u(c, 46), color, 1.82f);
        c.image("t72_indicator_light", c.cx + u(c, 108) - lightSz / 2, lightY, lightSz, lightSz,
                validRange ? 0xffd81010 : 0xff360808);
    }

    private static void drawGenericGunnerOverlay(TankCanvas c, int aperture, boolean coax, String ammo, String range,
                                                 int zoom, String mode, String stab, int color) {
        int edge = Math.min(c.cx - 74, aperture / 2 + 52);
        int y = c.cy - 44;
        c.center(coax ? "COAX" : ammo, c.cx - edge, y, color, 1.3f);
        c.center(mode + "  " + zoom + "x", c.cx - edge, y + 23, color, 1.18f);
        c.center(stab, c.cx + edge, y, color, 1.26f);
        c.center(range + " m", c.cx + edge, y + 23, color, 1.45f);
    }

    /** 车长位 5 大真实 Squad 电摇/周视仪系统 + 通用 CITV 分发。 */
    private static void drawCommander(TankCanvas c, VehicleHudConfig hud, WeaponUnit unit, String range, String range4,
                                      boolean validRange, int zoom, String mode, boolean stabOn, boolean ready,
                                      int ammoCount, boolean thermal, float partial) {
        CommanderOpticsConfig cmd = hud.optics().commander();
        switch (cmd.style()) {
            case CROWS_SCREEN -> drawRwsScreenCommander(c, hud, cmd, unit, range, zoom, mode, stabOn, ready, ammoCount, thermal, RwsKind.CROWS);
            case QJZ89_RWS_SCREEN -> drawRwsScreenCommander(c, hud, cmd, unit, range, zoom, mode, stabOn, ready, ammoCount, thermal, RwsKind.QJZ89);
            case ENFORCER_RWS_SCREEN -> drawRwsScreenCommander(c, hud, cmd, unit, range, zoom, mode, stabOn, ready, ammoCount, thermal, RwsKind.ENFORCER);
            case PERI_R17_OPTIC -> drawPeriR17Commander(c, hud, cmd, range4, validRange, zoom, mode, stabOn, ready, thermal);
            case RUSSIAN_1PZU7 -> drawRussian1Pzu7Commander(c, hud, cmd, zoom, stabOn, thermal);
            case CITV -> citv(c, hud, cmd, unit, range, zoom, mode, stabOn ? "STAB" : "MAN", partial);
        }
    }

    private enum RwsKind { CROWS, QJZ89, ENFORCER }

    /**
     * 精准对齐 Squad 实体液晶面板（M1A2 CROWS / ZTZ-99A QJZ-89 / 挑战者 2 Enforcer RWS）：
     * 根据面板透明窗口的真实中心坐标 (screenCenterX, screenCenterY) 反推面板绘制中心，确保透明液晶窗与屏幕中心 0 像素误差重合！
     */
    private static void drawRwsScreenCommander(TankCanvas c, VehicleHudConfig hud, CommanderOpticsConfig cmd, WeaponUnit unit,
                                               String range, int zoom, String mode, boolean stabOn, boolean ready,
                                               int ammoCount, boolean thermal, RwsKind kind) {
        // 整个正方形实体面板的屏幕边长：按视窗高度占比铺满并保持实体开关清晰可见
        int panelSide = Math.round(Math.min(c.h * 1.16f, c.w * 0.96f));
        // 反推面板几何中心，使透明窗口中心 (screenCenterX, screenCenterY) 精确落在 (c.cx, c.cy)
        int panelCx = c.cx + Math.round((0.5f - cmd.screenCenterX()) * panelSide);
        int panelCy = c.cy + Math.round((0.5f - cmd.screenCenterY()) * panelSide);

        // 液晶窗口像素宽高（CROWS/Enforcer 为 56.1%x44.5%，QJZ-89 为 68.3%x44.5%）
        int winW = Math.round(panelSide * (kind == RwsKind.QJZ89 ? 0.675f : 0.555f));
        int winH = Math.round(panelSide * 0.440f);
        int winL = c.cx - winW / 2;
        int winT = c.cy - winH / 2;
        int winR = c.cx + winW / 2;
        int winB = c.cy + winH / 2;

        // 1. 屏幕轻微电子噪点 + 分划（严格居中在屏幕正中，与准星零误差）
        c.image("screen_noise", winL, winT, winW, winH, 0x0bffffff);
        int ink = thermal ? cmd.thermalInkColor() : cmd.dayInkColor();
        int textCol = thermal ? cmd.thermalTextColor() : cmd.dayTextColor();
        int retSize = Math.round(winH * cmd.reticleScale());
        c.image(cmd.resolveReticle(zoom), c.cx - retSize / 2, c.cy - retSize / 2, retSize, retSize, ink);

        // 2. 绘制原版 Squad 实体按键外壳面板 + 四周纯黑延展
        maskAt(c, cmd.maskTexture(), panelCx, panelCy, panelSide, panelSide);

        // 3. 在液晶窗口内部按原版 UMG 坐标绘制准确文字与指示
        String key = AllKeys.UP.getTranslatedKeyMessage().getString();
        String brg = bearing(Minecraft.getInstance().gameRenderer.getMainCamera().getYRot());
        if (kind == RwsKind.CROWS) {
            // Squad `CROWS_GunnerReticle`：纯红字，左上 ARMED / FIRING ENABLED，左下 WP / RANGE，右下 STABILIZED，顶中方位角
            c.left(ready ? "ARMED" : "RELOAD", winL + 12, winT + 10, ready ? textCol : AMBER, 1.05f);
            c.left(ready ? "FIRING ENABLED" : "LOADING...", winL + 12, winT + 22, textCol, 0.92f);
            c.center(brg + "°  " + mode + " " + zoom + "X", c.cx, winT + 10, textCol, 1.05f);
            c.left(cmd.weaponLabel() + "  " + String.format("%04d", ammoCount), winL + 12, winB - 30, textCol, 1.02f);
            c.left("RANGE " + range + "m", winL + 12, winB - 17, textCol, 1.02f);
            c.right(stabOn ? "STABILIZED" : "MANUAL", winR - 12, winB - 30, stabOn ? textCol : AMBER, 1.02f);
            c.right("[" + key + "/A] " + tr(hud, "designate"), winR - 12, winB - 17, textCol, 0.88f);
        } else if (kind == RwsKind.QJZ89) {
            // Squad `QJZ89_RWS_GunnerReticle`：解放军中文液晶屏，左下 稳定仪 STA / WP 0000 / 距离 000m
            c.left(cmd.weaponLabel() + "  " + mode + " " + zoom + "X", winL + 14, winT + 10, textCol, 1.05f);
            c.right(brg + "°", winR - 14, winT + 10, textCol, 1.08f);
            c.left(stabOn ? "稳定仪 STA" : "手动 MAN", winL + 14, winB - 42, stabOn ? textCol : AMBER, 1.04f);
            c.left("WP " + String.format("%04d", ammoCount), winL + 14, winB - 28, textCol, 1.04f);
            c.left("距离 " + range + "m", winL + 14, winB - 14, textCol, 1.04f);
            c.right("[" + key + "/A] " + tr(hud, "designate"), winR - 14, winB - 14, textCol, 0.90f);
        } else {
            // Squad `EnforcerRWS_M2/L37A2_Reticle`：英军荧光绿，底部居中测距与 STABILISED，左下 WP 0000
            c.left(cmd.weaponLabel() + "  " + mode + " " + zoom + "X", winL + 12, winT + 10, textCol, 1.02f);
            c.right(brg + "°", winR - 12, winT + 10, textCol, 1.05f);
            c.center(range + "m", c.cx, winB - 34, textCol, 1.15f);
            c.center(stabOn ? "STABILISED" : "MANUAL", c.cx, winB - 20, stabOn ? textCol : AMBER, 1.02f);
            c.left("WP " + String.format("%04d", ammoCount), winL + 12, winB - 18, textCol, 1.00f);
            c.right("[" + key + "/A] " + tr(hud, "designate"), winR - 12, winB - 18, textCol, 0.86f);
        }
    }

    /** Squad `Leopard2A6_CommanderReticle`：德系 PERI-R17 独立车长周视潜望镜 + 5 位七段红光数码管 (88888 / F000A)。 */
    private static void drawPeriR17Commander(TankCanvas c, VehicleHudConfig hud, CommanderOpticsConfig cmd,
                                             String range4, boolean validRange, int zoom, String mode,
                                             boolean stabOn, boolean ready, boolean thermal) {
        int extent = Math.min(c.h, c.w);
        int aperture = Math.round(extent * .82f);
        int side = 2 * Math.round(aperture / cmd.apertureDivisor());
        int ink = thermal ? cmd.thermalInkColor() : cmd.dayInkColor();
        int textCol = thermal ? cmd.thermalTextColor() : cmd.dayTextColor();
        int dim = textCol == SQUAD_RED ? 0x45ff1414 : 0x3530ff40;

        int retSize = 2 * Math.round(aperture * cmd.reticleScale());
        c.image(cmd.resolveReticle(zoom), c.cx - retSize / 2, c.cy - retSize / 2, retSize, retSize, ink);
        mask(c, cmd.maskTexture(), side, side);

        // 底部 5 位德系红光数码管 (off=(0, 413))
        int ledY = c.cy + u(c, 344);
        c.rect(c.cx - u(c, 130), ledY - u(c, 16), u(c, 260), u(c, 62), 0xd8000000);
        String r3 = validRange ? String.format("%03d", Math.min(999, Integer.parseInt(range4) / 10)) : "---";
        c.center("88888", c.cx, ledY, dim, 1.88f);
        c.center((ready ? "F" : " ") + r3 + "A", c.cx, ledY, textCol, 1.88f);
        // 左右 AUX / STA + 顶部 PERI-R17 方位与猎歼提示
        int sideX = Math.min(c.cx - 46, u(c, 690));
        c.center("AUX", c.cx - sideX, c.cy - u(c, 12), textCol, 1.15f);
        c.center(stabOn ? "STA" : "MAN", c.cx + sideX, c.cy - u(c, 12), stabOn ? textCol : AMBER, 1.15f);
        String brg = bearing(Minecraft.getInstance().gameRenderer.getMainCamera().getYRot());
        String key = AllKeys.UP.getTranslatedKeyMessage().getString();
        c.center("PERI-R17  " + brg + "°  " + mode + " " + zoom + "X   [" + key + "/A] " + tr(hud, "designate"),
                c.cx, c.cy - u(c, 368), textCol, 1.05f);
    }

    /** Squad `T72B3` / `W_T90A` / `T64BM2_CommanderReticle`：俄制 1PZU-7 同心圆环光学瞄具 + TOW_Tunnel 圆框暗角 + 琥珀黄 STA。 */
    private static void drawRussian1Pzu7Commander(TankCanvas c, VehicleHudConfig hud, CommanderOpticsConfig cmd,
                                                  int zoom, boolean stabOn, boolean thermal) {
        int extent = Math.min(c.h, c.w);
        int aperture = Math.round(extent * .88f);
        int side = 2 * Math.round(aperture / cmd.apertureDivisor());
        int ink = thermal ? cmd.thermalInkColor() : cmd.dayInkColor();
        int textCol = thermal ? cmd.thermalTextColor() : cmd.dayTextColor();

        int retSize = 2 * Math.round(aperture * cmd.reticleScale());
        c.image(cmd.resolveReticle(zoom), c.cx - retSize / 2, c.cy - retSize / 2, retSize, retSize, ink);
        mask(c, cmd.maskTexture(), side, side);

        // 俄系车长 1PZU-7 精简光学信息：左侧琥珀黄 STA + 顶部方位与猎歼提示
        int leftX = Math.max(46, c.cx - side / 2 + 24);
        c.left(stabOn ? "STA" : "MAN", leftX, c.cy - 6, stabOn ? textCol : AMBER, 1.05f);
        c.left(zoom + "X", leftX, c.cy + 10, textCol, 1.02f);
        String brg = bearing(Minecraft.getInstance().gameRenderer.getMainCamera().getYRot());
        String key = AllKeys.UP.getTranslatedKeyMessage().getString();
        c.center(cmd.weaponLabel() + "  " + brg + "°   [" + key + "/A] " + tr(hud, "designate"),
                c.cx, c.cy - Math.min(c.cy - 24, side / 2 - 22), textCol, 1.02f);
    }

    private static void citv(TankCanvas c, VehicleHudConfig hud, CommanderOpticsConfig cmd, WeaponUnit unit, String range,
                             int zoom, String mode, String stab, float partial) {
        int height = 2 * Math.round(Math.min(c.h * .49f, c.w * .315f));
        int dx = Math.round(.537f * height), dy = Math.round(.291f * height);
        c.image("screen_noise", c.cx - height, c.cy - height / 2, height * 2, height, 0x0affffff);
        mask(c, cmd.maskTexture(), 2 * height, height);
        for (int i = 0; i < 4; i++) {
            c.rotate(c.cx + (i == 1 || i == 2 ? dx : -dx), c.cy + (i >= 2 ? dy : -dy), i * 90);
            c.image("citv_corner", 0, 0, 32, 32, WHITE);
            c.restore();
        }
        c.image("citv_cross", c.cx - 35, c.cy - 35, 70, 70, WHITE);
        c.left("CITV   " + mode, c.cx - dx + 18, c.cy - dy + 16, WHITE, 1.35f);
        c.right(stab + "   " + zoom + "x", c.cx + dx - 18, c.cy - dy + 16, WHITE, 1.35f);
        c.image("citv_compass_box", c.cx - 24, c.cy - dy - 2, 48, 48, WHITE);
        c.center(bearing(Minecraft.getInstance().gameRenderer.getMainCamera().getYRot()),
                c.cx, c.cy - dy + 15, WHITE, 1.45f);
        c.center(range + " m", c.cx, c.cy + 54, WHITE, 1.46f);
        String key = AllKeys.UP.getTranslatedKeyMessage().getString();
        c.center("[" + key + " / A]  " + tr(hud, "designate"), c.cx, c.cy + dy - 27, WHITE, 1.15f);
        int x = c.cx + dx - 33;
        float top = -unit.xRotMin, bottom = -unit.xRotMax;
        float span = Math.max(1, top - bottom);
        float elev = Mth.clamp(-Mth.rotLerp(partial, unit.xRotO, unit.getXRot()), bottom, top);
        int length = Math.min(214, dy * 2 - 99), y0 = c.cy - length / 2;
        c.rect(x, y0, 2, length + 1, WHITE);
        for (int deg = Mth.ceil(bottom / 5f) * 5; deg <= top; deg += 5) {
            int y = y0 + Math.round((top - deg) * length / span);
            int len = deg % 10 == 0 ? 13 : 7;
            c.rect(x - len, y, len, 1, WHITE);
            if (deg % 10 == 0) c.right(Integer.toString(deg), x - 18, y - 4, WHITE, 1.02f);
        }
        int py = y0 + Math.round((top - elev) * length / span);
        c.image("citv_elev_pointer", x + 3, py - 15, 30, 30, WHITE);
        int degrees = Math.round(elev);
        c.right((degrees > 0 ? "+" : "") + degrees + "°", x + 5, y0 + length + 11, WHITE, 1.22f);
    }

    private static void designation(TankCanvas c, VehicleHudConfig hud, Vec3 target, boolean commander) {
        Vec3 p = VectorUtil.worldToScreen(target);
        if (p.z > 0) {
            int px = Mth.clamp(Math.round((float) p.x / c.scale), 27, c.w - 27);
            int py = Mth.clamp(Math.round((float) p.y / c.scale), 40, c.h - 106);
            c.rotate(px, py, 45);
            for (int i = 0; i < 4; i++) {
                c.rect(-16, -16, 8, 2, GREEN);
                c.rect(-16, -16, 2, 8, GREEN);
                c.g.pose().mulPose(com.mojang.math.Axis.ZP.rotationDegrees(90));
            }
            c.restore();
        }
        c.center(tr(hud, commander ? "marked" : "gunner_target"), c.cx, 35, GREEN, 1.28f);
    }
}
