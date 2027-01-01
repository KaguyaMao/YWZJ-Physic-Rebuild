package io.kaguya.ywzjphys.api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 通用载具 HUD 仪表与火控光学配置（对应物理 JSON 中的 {@code "hud"} 段）。
 *
 * 所有车型名称、贴图命名空间、炮塔/车长座位 ID、方向盘/炮塔示意图、同轴武器标签与图标、
 * 炮镜遮罩/分划/变倍阈值/日夜配色均完全数据驱动，供任意附属模组与新载具即插即用。
 */
public record VehicleHudConfig(
        boolean enabled,
        @Nullable String displayName,
        String textureNamespace,
        String texturePathPrefix,
        String gunnerPartId,
        String commanderPartId,
        String coaxLabel,
        String coaxIcon,
        String directionBodyIcon,
        String directionGunIcon,
        boolean useScopeCompassDial,
        String scopeCompassDialIcon,
        Map<String, String> ammoIcons,
        OpticsConfig optics
) {
    public enum GunnerStyle {
        GENERIC,
        ABRAMS_GPS,
        ZTZ99_PLA,
        LEOPARD2_EMES15,
        FV4034_TOGS,
        RUSSIAN_SOSNA;

        public static GunnerStyle parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return GENERIC;
            try {
                return GunnerStyle.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return GENERIC;
            }
        }
    }

    public enum CommanderStyle {
        CITV,
        CROWS_SCREEN,
        QJZ89_RWS_SCREEN,
        ENFORCER_RWS_SCREEN,
        PERI_R17_OPTIC,
        RUSSIAN_1PZU7;

        public static CommanderStyle parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return CITV;
            try {
                return CommanderStyle.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return CITV;
            }
        }
    }

    /** 通用车长电摇/独立周视仪光学配置（完全数据驱动，支持 CROWS/QJZ-89/EnforcerRWS/PERI-R17/1PZU-7/CITV）。 */
    public record CommanderOpticsConfig(
            CommanderStyle style,
            String maskTexture,
            float screenCenterX,
            float screenCenterY,
            float screenViewportHeightRatio,
            float apertureDivisor,
            float reticleScale,
            int dayInkColor,
            int thermalInkColor,
            int dayTextColor,
            int thermalTextColor,
            int midZoomThreshold,
            int highZoomThreshold,
            String unzoomReticle,
            @Nullable String midZoomReticle,
            @Nullable String zoomReticle,
            String weaponLabel
    ) {
        public static final CommanderOpticsConfig DEFAULT = new CommanderOpticsConfig(
                CommanderStyle.CITV,
                "mask_commander_citv",
                0.5f,
                0.5f,
                0.76f,
                1.65f,
                0.52f,
                0xfff3f3ed,
                0xff80ff90,
                0xfff3f3ed,
                0xff93ffa1,
                4,
                8,
                "citv_cross",
                null,
                null,
                "CITV"
        );

        public String resolveReticle(int zoom) {
            if (highZoomThreshold > 0 && zoom >= highZoomThreshold && zoomReticle != null && !zoomReticle.isBlank()) {
                return zoomReticle;
            }
            if (midZoomThreshold > 0 && zoom >= midZoomThreshold && midZoomReticle != null && !midZoomReticle.isBlank()) {
                return midZoomReticle;
            }
            return unzoomReticle;
        }

        public static CommanderOpticsConfig fromJson(@Nullable JsonObject obj, String fallbackMask) {
            if (obj == null) {
                return new CommanderOpticsConfig(
                        DEFAULT.style,
                        fallbackMask != null && !fallbackMask.isBlank() ? fallbackMask : DEFAULT.maskTexture,
                        DEFAULT.screenCenterX,
                        DEFAULT.screenCenterY,
                        DEFAULT.screenViewportHeightRatio,
                        DEFAULT.apertureDivisor,
                        DEFAULT.reticleScale,
                        DEFAULT.dayInkColor,
                        DEFAULT.thermalInkColor,
                        DEFAULT.dayTextColor,
                        DEFAULT.thermalTextColor,
                        DEFAULT.midZoomThreshold,
                        DEFAULT.highZoomThreshold,
                        DEFAULT.unzoomReticle,
                        DEFAULT.midZoomReticle,
                        DEFAULT.zoomReticle,
                        DEFAULT.weaponLabel
                );
            }
            String defMask = fallbackMask != null && !fallbackMask.isBlank() ? fallbackMask : DEFAULT.maskTexture;
            return new CommanderOpticsConfig(
                    CommanderStyle.parse(getNullableString(obj, "style")),
                    getString(obj, "mask_texture", defMask),
                    getFloat(obj, "screen_center_x", DEFAULT.screenCenterX),
                    getFloat(obj, "screen_center_y", DEFAULT.screenCenterY),
                    Math.max(0.25f, getFloat(obj, "screen_viewport_height_ratio", DEFAULT.screenViewportHeightRatio)),
                    Math.max(0.2f, getFloat(obj, "aperture_divisor", DEFAULT.apertureDivisor)),
                    Math.max(0.1f, getFloat(obj, "reticle_scale", DEFAULT.reticleScale)),
                    parseColor(obj, "day_ink_color", DEFAULT.dayInkColor),
                    parseColor(obj, "thermal_ink_color", DEFAULT.thermalInkColor),
                    parseColor(obj, "day_text_color", DEFAULT.dayTextColor),
                    parseColor(obj, "thermal_text_color", DEFAULT.thermalTextColor),
                    getInt(obj, "mid_zoom_threshold", DEFAULT.midZoomThreshold),
                    getInt(obj, "high_zoom_threshold", DEFAULT.highZoomThreshold),
                    getString(obj, "unzoom_reticle", DEFAULT.unzoomReticle),
                    getNullableString(obj, "mid_zoom_reticle"),
                    getNullableString(obj, "zoom_reticle"),
                    getString(obj, "weapon_label", DEFAULT.weaponLabel)
            );
        }
    }

    public record OpticsConfig(
            GunnerStyle gunnerStyle,
            String maskTexture,
            float apertureDivisor,
            float reticleScale,
            int dayInkColor,
            int thermalInkColor,
            int dayTextColor,
            int thermalTextColor,
            int lowZoomThreshold,
            @Nullable String lowZoomReticle,
            @Nullable String baseReticle,
            int highZoomThreshold,
            @Nullable String highZoomReticle,
            @Nullable String coaxReticle,
            String defaultReticle,
            Map<String, String> ammoReticles,
            String commanderMaskTexture,
            CommanderOpticsConfig commander
    ) {
        public static final OpticsConfig DEFAULT = new OpticsConfig(
                GunnerStyle.GENERIC,
                "optic_shade",
                1.822f,
                0.545f,
                0xff100f0d,
                0xff80ff90,
                0xfff3f3ed,
                0xff93ffa1,
                0,
                null,
                null,
                12,
                null,
                null,
                "citv_cross",
                Map.of(),
                "mask_commander_citv",
                CommanderOpticsConfig.DEFAULT
        );

        public String resolveReticle(int zoom, boolean coax, String ammoType) {
            if (lowZoomThreshold > 0 && zoom <= lowZoomThreshold && !coax && lowZoomReticle != null && !lowZoomReticle.isBlank()) {
                return lowZoomReticle;
            }
            if (highZoomThreshold > 0 && zoom >= highZoomThreshold && highZoomReticle != null && !highZoomReticle.isBlank()) {
                return highZoomReticle;
            }
            if (coax && coaxReticle != null && !coaxReticle.isBlank()) {
                return coaxReticle;
            }
            if (ammoType != null && !ammoType.isBlank()) {
                String matched = ammoReticles.get(ammoType.toUpperCase(Locale.ROOT));
                if (matched != null && !matched.isBlank()) {
                    return matched;
                }
            }
            return defaultReticle;
        }

        public static OpticsConfig fromJson(@Nullable JsonObject obj) {
            if (obj == null) {
                return DEFAULT;
            }
            Map<String, String> reticles = new LinkedHashMap<>();
            if (obj.has("ammo_reticles") && obj.get("ammo_reticles").isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : obj.getAsJsonObject("ammo_reticles").entrySet()) {
                    if (e.getValue().isJsonPrimitive()) {
                        reticles.put(e.getKey().trim().toUpperCase(Locale.ROOT), e.getValue().getAsString());
                    }
                }
            }
            String cmdMask = getString(obj, "commander_mask_texture", DEFAULT.commanderMaskTexture);
            JsonObject cmdObj = obj.has("commander") && obj.get("commander").isJsonObject()
                    ? obj.getAsJsonObject("commander") : null;
            CommanderOpticsConfig cmdCfg = CommanderOpticsConfig.fromJson(cmdObj, cmdMask);
            return new OpticsConfig(
                    GunnerStyle.parse(getNullableString(obj, "gunner_style")),
                    getString(obj, "mask_texture", DEFAULT.maskTexture),
                    Math.max(0.2f, getFloat(obj, "aperture_divisor", DEFAULT.apertureDivisor)),
                    Math.max(0.1f, getFloat(obj, "reticle_scale", DEFAULT.reticleScale)),
                    parseColor(obj, "day_ink_color", DEFAULT.dayInkColor),
                    parseColor(obj, "thermal_ink_color", DEFAULT.thermalInkColor),
                    parseColor(obj, "day_text_color", DEFAULT.dayTextColor),
                    parseColor(obj, "thermal_text_color", DEFAULT.thermalTextColor),
                    getInt(obj, "low_zoom_threshold", DEFAULT.lowZoomThreshold),
                    getNullableString(obj, "low_zoom_reticle"),
                    getNullableString(obj, "base_reticle"),
                    getInt(obj, "high_zoom_threshold", DEFAULT.highZoomThreshold),
                    getNullableString(obj, "high_zoom_reticle"),
                    getNullableString(obj, "coax_reticle"),
                    getString(obj, "default_reticle", DEFAULT.defaultReticle),
                    Collections.unmodifiableMap(reticles),
                    cmdCfg.maskTexture(),
                    cmdCfg
            );
        }
    }

    public static VehicleHudConfig defaultFor(ResourceLocation vehicleId) {
        String ns = vehicleId == null ? "ywzj_physic_rebuild" : vehicleId.getNamespace();
        return new VehicleHudConfig(
                false,
                null,
                ns,
                "textures/gui/squad/",
                "turret",
                "commander",
                "COAX",
                "ammo_coax",
                "dir_body",
                "dir_gun",
                false,
                "compass_dial",
                Map.of(
                        "HEAT", "ammo_heat",
                        "HE-FRAG", "ammo_he",
                        "HE", "ammo_he",
                        "APFSDS", "ammo_sabot"
                ),
                OpticsConfig.DEFAULT
        );
    }

    public String resolveAmmoIcon(String ammoType) {
        if (ammoType != null && !ammoType.isBlank()) {
            String mapped = ammoIcons.get(ammoType.toUpperCase(Locale.ROOT));
            if (mapped != null && !mapped.isBlank()) {
                return mapped;
            }
        }
        return "ammo_sabot";
    }

    /** 将贴图名解析为完整 {@link ResourceLocation}：支持带命名空间完整路径，或使用配置的命名空间与前缀。 */
    public ResourceLocation resolveTexture(String key) {
        if (key == null || key.isBlank()) {
            return new ResourceLocation(textureNamespace, texturePathPrefix + "citv_cross.png");
        }
        if (key.indexOf(':') >= 0) {
            ResourceLocation rl = ResourceLocation.tryParse(key);
            if (rl != null) {
                if (!rl.getPath().endsWith(".png")) {
                    return new ResourceLocation(rl.getNamespace(), rl.getPath() + ".png");
                }
                return rl;
            }
        }
        String path = key.endsWith(".png") ? key : (key + ".png");
        if (path.startsWith("textures/")) {
            return new ResourceLocation(textureNamespace, path);
        }
        return new ResourceLocation(textureNamespace, texturePathPrefix + path);
    }

    public static VehicleHudConfig fromJson(@Nullable JsonObject obj, ResourceLocation vehicleId) {
        VehicleHudConfig base = defaultFor(vehicleId);
        if (obj == null) {
            return base;
        }
        Map<String, String> ammoIcons = new LinkedHashMap<>(base.ammoIcons);
        if (obj.has("ammo_icons") && obj.get("ammo_icons").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : obj.getAsJsonObject("ammo_icons").entrySet()) {
                if (e.getValue().isJsonPrimitive()) {
                    ammoIcons.put(e.getKey().trim().toUpperCase(Locale.ROOT), e.getValue().getAsString());
                }
            }
        }
        String prefix = getString(obj, "texture_path_prefix", base.texturePathPrefix);
        if (!prefix.isEmpty() && !prefix.endsWith("/")) {
            prefix = prefix + "/";
        }
        OpticsConfig optics = OpticsConfig.fromJson(
                obj.has("optics") && obj.get("optics").isJsonObject() ? obj.getAsJsonObject("optics") : null
        );
        return new VehicleHudConfig(
                getBoolean(obj, "enabled", true),
                getNullableString(obj, "display_name"),
                getString(obj, "texture_namespace", base.textureNamespace),
                prefix,
                getString(obj, "gunner_part_id", base.gunnerPartId),
                getString(obj, "commander_part_id", base.commanderPartId),
                getString(obj, "coax_label", base.coaxLabel),
                getString(obj, "coax_icon", base.coaxIcon),
                getString(obj, "direction_body_icon", base.directionBodyIcon),
                getString(obj, "direction_gun_icon", base.directionGunIcon),
                getBoolean(obj, "use_scope_compass_dial", base.useScopeCompassDial),
                getString(obj, "scope_compass_dial_icon", base.scopeCompassDialIcon),
                Collections.unmodifiableMap(ammoIcons),
                optics
        );
    }

    private static String getString(JsonObject o, String key, String def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    @Nullable
    private static String getNullableString(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) return null;
        String s = o.get(key).getAsString();
        return s.isBlank() ? null : s;
    }

    private static float getFloat(JsonObject o, String key, float def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsFloat() : def;
    }

    private static int getInt(JsonObject o, String key, int def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : def;
    }

    private static boolean getBoolean(JsonObject o, String key, boolean def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsBoolean() : def;
    }

    private static int parseColor(JsonObject o, String key, int def) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) return def;
        JsonElement el = o.get(key);
        if (el.getAsJsonPrimitive().isNumber()) {
            return el.getAsInt();
        }
        String raw = el.getAsString().trim();
        if (raw.startsWith("#")) raw = raw.substring(1);
        else if (raw.startsWith("0x") || raw.startsWith("0X")) raw = raw.substring(2);
        try {
            long val = Long.parseLong(raw, 16);
            if (raw.length() <= 6) val |= 0xff000000L;
            return (int) val;
        } catch (NumberFormatException ignored) {
            return def;
        }
    }
}
