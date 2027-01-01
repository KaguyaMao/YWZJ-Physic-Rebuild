package io.kaguya.ywzjphys.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 通用载具悬挂机械结构联动配置与精确运动学求解器（对应物理 JSON 中的 {@code "suspension_linkages"} 数组）：
 * <ul>
 *   <li>{@link LinkageKind#SWING_ARM}：扭杆平衡肘 / 拖臂 / 纵臂，绕车体铰点做刚体保长圆弧 IK 摆动，
 *       并可选将圆弧水平位移 {@code Δz} 同步回对应负重轮与轮轴套，确保轮-轴-臂 0.00 mm 咬合；</li>
 *   <li>{@link LinkageKind#HUB_FOLLOW}：独立轮轴套 / 轮毂支架，精确跟随负重轮与摇臂的圆弧 {@code (Δy, Δz)} 平动；</li>
 *   <li>{@link LinkageKind#DAMPER_LINK}：液压减震器连杆 / 活塞杆，下端精确铰接跟随摇臂平动，
 *       同时绕下端铰点精准转向瞄准车体侧壁固定液压减震缸中心，实现零拉伸切变的真实活塞伸缩运动。</li>
 * </ul>
 * 所有坐标均使用 Bedrock 实体模型像素系（{@code /16.0} 为米，{@code +Y} 向上、{@code +Z} 向前），完全零车型硬编码。
 */
public record SuspensionLinkageConfig(
        String bone,
        String wheelId,
        LinkageKind kind,
        double pivotYPx,
        double pivotZPx,
        double wheelYPx,
        double wheelZPx,
        double targetYPx,
        double targetZPx,
        boolean driveWheelArcZ
) {
    public enum LinkageKind {
        SWING_ARM,
        HUB_FOLLOW,
        DAMPER_LINK;

        public static LinkageKind parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return SWING_ARM;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "HUB", "HUB_FOLLOW", "AXLE_HUB" -> HUB_FOLLOW;
                case "DAMPER", "DAMPER_LINK", "SHOCK", "SHOCK_LINK", "PISTON" -> DAMPER_LINK;
                default -> SWING_ARM;
            };
        }
    }

    /** 扭杆平衡肘摇臂单帧精确圆弧 IK 求解结果（单位：弧度、模型像素）。 */
    public record SwingArmPose(float rotXRad, float wheelDyPx, float wheelDzPx) {}

    /** 液压减震器活塞连杆单帧精确两点瞄准求解结果（单位：模型像素、弧度）。 */
    public record DamperLinkPose(float dispYPx, float dispZPx, float rotXRad) {}

    /**
     * 刚体保长圆弧逆运动学：
     * 给定负重轮垂向压缩量 {@code dyPx}（{@code >0} 表示相对车体向上压缩），求解摇臂绕车体铰点 {@code (pivotYPx, pivotZPx)}
     * 绕 {@code +X} 轴的旋转角 {@code rotXRad}（严格匹配 JOML / SimpleBedrockModel 右手系
     * {@code y' = y cos α - z sin α, z' = y sin α + z cos α}），以及轮轴端在圆弧上产生的精确位移 {@code (wheelDyPx, wheelDzPx)}。
     */
    public SwingArmPose solveSwingArm(double dyPx) {
        double dy0 = wheelYPx - pivotYPx;
        double dz0 = wheelZPx - pivotZPx;
        double len = Math.hypot(dy0, dz0);
        if (!Double.isFinite(len) || len < 1.0e-4 || !Double.isFinite(dyPx)) {
            return new SwingArmPose(0.0f, (float) (Double.isFinite(dyPx) ? dyPx : 0.0), 0.0f);
        }
        double maxAbsDy = len * 0.94;
        double dy1 = Math.max(-maxAbsDy, Math.min(maxAbsDy, dy0 + dyPx));
        double zSign = dz0 < 0.0 ? -1.0 : 1.0;
        double dz1 = zSign * Math.sqrt(Math.max(0.0, len * len - dy1 * dy1));
        double phi0 = Math.atan2(-dy0, dz0);
        double phi1 = Math.atan2(-dy1, dz1);
        double rotX = wrapSignedRad(phi1 - phi0);
        double actualDyPx = dy1 - dy0;
        double arcDzPx = dz1 - dz0;
        return new SwingArmPose((float) rotX, (float) actualDyPx, (float) arcDzPx);
    }

    /**
     * 液压减震器连杆两点瞄准运动学：
     * 骨骼 {@code pivot} 位于下端摇臂耳座 {@code (pivotYPx, pivotZPx)}，跟随摇臂末端平动 {@code (attachDyPx, attachDzPx)}，
     * 并绕该动铰点旋转 {@code rotXRad} 使连杆轴线始终严格对准车体固定液压减震缸中心 {@code (targetYPx, targetZPx)}。
     */
    public DamperLinkPose solveDamperLink(double attachDyPx, double attachDzPx) {
        if (!Double.isFinite(attachDyPx)) attachDyPx = 0.0;
        if (!Double.isFinite(attachDzPx)) attachDzPx = 0.0;
        double dy0 = targetYPx - pivotYPx;
        double dz0 = targetZPx - pivotZPx;
        double dy1 = targetYPx - (pivotYPx + attachDyPx);
        double dz1 = targetZPx - (pivotZPx + attachDzPx);
        if (Math.hypot(dy0, dz0) < 1.0e-4 || Math.hypot(dy1, dz1) < 1.0e-4) {
            return new DamperLinkPose((float) attachDyPx, (float) attachDzPx, 0.0f);
        }
        double phi0 = Math.atan2(-dy0, dz0);
        double phi1 = Math.atan2(-dy1, dz1);
        double rotX = wrapSignedRad(phi1 - phi0);
        return new DamperLinkPose((float) attachDyPx, (float) attachDzPx, (float) rotX);
    }

    public static double wrapSignedRad(double rad) {
        double r = (rad + Math.PI) % (2.0 * Math.PI);
        if (r < 0.0) r += 2.0 * Math.PI;
        return r - Math.PI;
    }

    public static List<SuspensionLinkageConfig> listFromJson(@Nullable JsonArray arr) {
        if (arr == null || arr.isEmpty()) {
            return List.of();
        }
        List<SuspensionLinkageConfig> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            String bone = getString(o, "bone", "");
            String wheelId = getString(o, "wheel_id", "");
            if (bone.isBlank() || wheelId.isBlank()) continue;
            LinkageKind kind = LinkageKind.parse(getString(o, "kind", "SWING_ARM"));
            double[] pivotYz = getVec2(o, "pivot_yz_px", 0.0, 0.0);
            double[] wheelYz = getVec2(o, "wheel_yz_px", 0.0, 0.0);
            double[] targetYz = o.has("hull_anchor_yz_px")
                    ? getVec2(o, "hull_anchor_yz_px", 0.0, 0.0)
                    : getVec2(o, "target_yz_px", 0.0, 0.0);
            boolean driveArcZ = !o.has("drive_wheel_arc_z") || o.get("drive_wheel_arc_z").getAsBoolean();
            out.add(new SuspensionLinkageConfig(
                    bone, wheelId, kind,
                    pivotYz[0], pivotYz[1],
                    wheelYz[0], wheelYz[1],
                    targetYz[0], targetYz[1],
                    driveArcZ
            ));
        }
        return List.copyOf(out);
    }

    private static double[] getVec2(JsonObject o, String key, double def0, double def1) {
        if (!o.has(key) || !o.get(key).isJsonArray()) return new double[]{def0, def1};
        JsonArray a = o.getAsJsonArray(key);
        if (a.size() < 2) return new double[]{def0, def1};
        return new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble()};
    }

    private static String getString(JsonObject o, String key, String def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }
}
