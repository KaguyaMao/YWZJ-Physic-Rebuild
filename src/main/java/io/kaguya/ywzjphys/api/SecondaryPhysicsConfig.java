package io.kaguya.ywzjphys.api;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 通用载具外挂二次物理配置（对应物理 JSON 中的 {@code "secondary_physics"} 段）：
 * <ul>
 *   <li>{@link StowageBodySpec}：外挂行李、背包、油桶、伪装网卷等刚体挂件的 60 Hz 弹簧-阻尼惯性悬挂物理；</li>
 *   <li>{@link ClothMeshSpec}：伪装网、旗帜、帆布垂帘等柔性网格的 60 Hz XPBD 质点-弹簧 + 气动风场 + 炮口冲击波真实布料物理。</li>
 * </ul>
 * 完全数据驱动、零车型硬编码，任意附属模组载具均可直接声明启用。
 */
public record SecondaryPhysicsConfig(
        boolean enabled,
        List<StowageBodySpec> stowageBodies,
        List<ClothMeshSpec> clothMeshes
) {
    public static final SecondaryPhysicsConfig EMPTY = new SecondaryPhysicsConfig(false, List.of(), List.of());

    /** 二次物理部件所附着的刚体参考坐标系，用于精确投影世界重力、线加速度、角速度与角加速度。 */
    public enum AttachFrame {
        HULL,
        TURRET,
        BARREL,
        COMMANDER_YAW,
        COMMANDER_PITCH;

        public static AttachFrame parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return HULL;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "TURRET", "PAOTA" -> TURRET;
                case "BARREL", "GUN", "CANNON" -> BARREL;
                case "COMMANDER_YAW", "RWS_YAW" -> COMMANDER_YAW;
                case "COMMANDER_PITCH", "RWS_PITCH", "HMG" -> COMMANDER_PITCH;
                default -> HULL;
            };
        }
    }

    /** 伪装网/柔性布料自动挂点锚定模式。 */
    public enum ClothPinMode {
        /** 按每个连通布片高度顶部比例锚定（适合侧裙网、尾篮垂网、首上挂网、流苏垂帘）。 */
        TOP_EDGE,
        /** 顶部与靠近旋转轴/装甲内侧边联合锚定（适合炮塔侧网、尾包覆网）。 */
        TOP_AND_INNER,
        /** 炮管上表面与绑带环锚定，两侧与底缘自由垂摆（适合主炮身管伪装网与散边）。 */
        BARREL_TOP,
        /** 靠近父骨骼轴心半径内圈锚定，外缘自由飘摆（适合武器站底座围网/顶盖网）。 */
        COLLAR_INNER,
        /** 沿旗杆边（最大 Z 或最大 Y 边）锚定，旗面自由迎风飘扬。 */
        FLAG_EDGE;

        public static ClothPinMode parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return TOP_EDGE;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "TOP_AND_INNER" -> TOP_AND_INNER;
                case "BARREL_TOP" -> BARREL_TOP;
                case "COLLAR_INNER" -> COLLAR_INNER;
                case "FLAG_EDGE" -> FLAG_EDGE;
                default -> TOP_EDGE;
            };
        }
    }

    /** 外挂行李 / 背包 / 油桶 / 伪装网卷 6-DOF 弹簧阻尼悬挂参数。 */
    public record StowageBodySpec(
            String bone,
            AttachFrame attachFrame,
            Vec3d anchorLocalM,
            Vec3d comOffsetM,
            double naturalFreqHz,
            double angularFreqHz,
            double dampingRatio,
            Vec3d maxLinearM,
            Vec3d maxAngleDeg,
            Vec3d outwardNormal,
            double blastSensitivity
    ) {}

    /** 伪装网 / 柔性布料 60 Hz XPBD 质点-弹簧仿真参数。 */
    public record ClothMeshSpec(
            String bone,
            AttachFrame attachFrame,
            ClothPinMode pinMode,
            double pinFraction,
            double maxDisplacementM,
            double structuralStiffness,
            double dragCoeff,
            double windScale,
            double gravityScale,
            double blastSensitivity,
            double inwardMarginM,
            @Nullable ResourceLocation texture
    ) {}

    public boolean hasActivePhysics() {
        return enabled && (!stowageBodies.isEmpty() || !clothMeshes.isEmpty());
    }

    public static SecondaryPhysicsConfig fromJson(@Nullable JsonObject obj) {
        if (obj == null) {
            return EMPTY;
        }
        boolean enabled = !obj.has("enabled") || obj.get("enabled").getAsBoolean();
        List<StowageBodySpec> stowage = new ArrayList<>();
        if (obj.has("stowage_bodies") && obj.get("stowage_bodies").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("stowage_bodies")) {
                if (!el.isJsonObject()) continue;
                JsonObject so = el.getAsJsonObject();
                String bone = getString(so, "bone", "");
                if (bone.isBlank()) continue;
                Vec3d outward = getVec3(so, "outward_normal", Vec3d.Companion.getZERO());
                if (outward.length() > 1e-6) {
                    outward = outward.normalized();
                }
                stowage.add(new StowageBodySpec(
                        bone,
                        AttachFrame.parse(getString(so, "attach_frame", "TURRET")),
                        getVec3(so, "anchor_local_m", Vec3d.Companion.getZERO()),
                        getVec3(so, "com_offset_m", new Vec3d(0.0, -0.15, 0.0)),
                        clamp(getDouble(so, "natural_freq_hz", 3.6), 1.0, 12.0),
                        clamp(getDouble(so, "angular_freq_hz", 3.0), 1.0, 12.0),
                        clamp(getDouble(so, "damping_ratio", 0.34), 0.12, 1.5),
                        clampAbsVec(getVec3(so, "max_linear_m", new Vec3d(0.035, 0.045, 0.04)), 0.005, 0.25),
                        clampAbsVec(getVec3(so, "max_angle_deg", new Vec3d(9.0, 6.0, 9.0)), 1.0, 35.0),
                        outward,
                        clamp(getDouble(so, "blast_sensitivity", 0.8), 0.0, 3.0)
                ));
            }
        }

        List<ClothMeshSpec> cloths = new ArrayList<>();
        if (obj.has("cloth_meshes") && obj.get("cloth_meshes").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("cloth_meshes")) {
                if (!el.isJsonObject()) continue;
                JsonObject co = el.getAsJsonObject();
                String bone = getString(co, "bone", "");
                if (bone.isBlank()) continue;
                ResourceLocation tex = co.has("texture") && co.get("texture").isJsonPrimitive()
                        ? ResourceLocation.tryParse(co.get("texture").getAsString())
                        : null;
                cloths.add(new ClothMeshSpec(
                        bone,
                        AttachFrame.parse(getString(co, "attach_frame", "HULL")),
                        ClothPinMode.parse(getString(co, "pin_mode", "TOP_EDGE")),
                        clamp(getDouble(co, "pin_fraction", 0.28), 0.05, 0.85),
                        clamp(getDouble(co, "max_displacement_m", 0.14), 0.015, 0.45),
                        clamp(getDouble(co, "structural_stiffness", 0.88), 0.2, 1.0),
                        clamp(getDouble(co, "drag_coeff", 1.35), 0.1, 5.0),
                        clamp(getDouble(co, "wind_scale", 1.0), 0.0, 4.0),
                        clamp(getDouble(co, "gravity_scale", 0.55), 0.0, 2.0),
                        clamp(getDouble(co, "blast_sensitivity", 1.0), 0.0, 4.0),
                        clamp(getDouble(co, "inward_margin_m", 0.008), 0.0, 0.06),
                        tex
                ));
            }
        }
        return new SecondaryPhysicsConfig(enabled, List.copyOf(stowage), List.copyOf(cloths));
    }

    private static double clamp(double v, double lo, double hi) {
        return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
    }

    private static Vec3d clampAbsVec(Vec3d v, double lo, double hi) {
        return new Vec3d(
                clamp(Math.abs(v.getX()), lo, hi),
                clamp(Math.abs(v.getY()), lo, hi),
                clamp(Math.abs(v.getZ()), lo, hi)
        );
    }

    private static Vec3d getVec3(JsonObject o, String key, Vec3d def) {
        if (!o.has(key) || !o.get(key).isJsonArray()) return def;
        JsonArray a = o.getAsJsonArray(key);
        if (a.size() < 3) return def;
        return new Vec3d(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
    }

    private static double getDouble(JsonObject o, String key, double def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsDouble() : def;
    }

    private static String getString(JsonObject o, String key, String def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }
}
