package io.kaguya.ywzjphys.armor;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 通用、零车型硬编码的 3D 装甲壳层、可消耗附加防护（ERA/SLAT）与内部功能部件模型。
 * <p>
 * 直接解析由 Blockbench MCP ({@code bbmodel_export_bedrock_geometry}) 导出的标准 Bedrock 1.12.0
 * 几何 JSON ({@code *.armor.json}) 与对应语义材质属性元数据 ({@code *.armor_meta.json})，
 * 将每个 cube 精准还原到 MC 右手局部坐标系（{@code +X} 左 / {@code +Y} 上 / {@code +Z} 车头，单位：米），
 * 支持随底盘 6-DOF、炮塔实时偏航与炮管实时俯仰 0.000 mm 严丝合缝随动！
 */
public final class VehicleArmorModel {
    public enum BoneRole {
        HULL,
        TURRET,
        BARREL;

        public static BoneRole parse(@Nullable String s) {
            if (s == null) return HULL;
            return switch (s.trim().toUpperCase(Locale.ROOT)) {
                case "TURRET" -> TURRET;
                case "BARREL" -> BARREL;
                default -> HULL;
            };
        }
    }

    public enum PartRole {
        ARMOR,
        ERA,
        SLAT,
        MODULE,
        TRACK;

        public static PartRole parse(@Nullable String s) {
            if (s == null) return ARMOR;
            try {
                return PartRole.valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return ARMOR;
            }
        }
    }

    /** 单个 3D 旋转装甲板 / ERA 块 / SLAT 格栅 / 内部功能模块 OBB 定义（MC 局部坐标系，单位：米）。 */
    public record ArmorPartBox(
            String name,
            String boneName,
            BoneRole boneRole,
            PartRole role,
            String zone,
            String material,
            @Nullable String moduleName,
            @Nullable String crewRole,
            /** 相对所属骨骼坐标系（静态绑定姿态下 MC 局部）的盒体中心位置（米）。 */
            Vec3d bindCenterMc,
            /** OBB 局部半边长（米）。 */
            Vec3d halfExtentsMc,
            /** OBB 相对骨骼绑定姿态的局部旋转四元数（精确表达 68°–82° 倾斜首上、箭簇炮塔颊部等）。 */
            Quatd localRotMc,
            float nominalMm,
            float keRhaMm,
            float ceRhaMm,
            float eraKeReductionMm,
            float eraCeReductionMm,
            float slatHeatDefeatChance,
            float spallMult,
            float damageMult,
            boolean blowoutPanels,
            /** 若 role == ERA，则分配唯一的 [0..63] 位索引供单车每块独立消耗追踪；否则为 -1。 */
            int eraBitIndex
    ) {}

    /** 世界空间实时变换后的 3D OBB 瞬时姿态（供精确射线求交）。 */
    public record WorldObb(
            ArmorPartBox part,
            Vec3d centerWorld,
            Quatd rotWorld
    ) {}

    private final String modelKey;
    private final Vec3d turretPivotMc;
    private final Vec3d barrelPivotMc;
    private final List<ArmorPartBox> parts;
    private final int eraTileCount;
    private final double boundingRadiusM;

    public VehicleArmorModel(
            String modelKey,
            Vec3d turretPivotMc,
            Vec3d barrelPivotMc,
            List<ArmorPartBox> parts,
            int eraTileCount
    ) {
        this.modelKey = modelKey;
        this.turretPivotMc = turretPivotMc;
        this.barrelPivotMc = barrelPivotMc;
        this.parts = Collections.unmodifiableList(new ArrayList<>(parts));
        this.eraTileCount = eraTileCount;
        double maxR = 4.0;
        for (ArmorPartBox p : parts) {
            double r = p.bindCenterMc().length() + p.halfExtentsMc().length();
            if (r > maxR) maxR = r;
        }
        this.boundingRadiusM = maxR + 1.5;
    }

    public String modelKey() { return modelKey; }
    public Vec3d turretPivotMc() { return turretPivotMc; }
    public Vec3d barrelPivotMc() { return barrelPivotMc; }
    public List<ArmorPartBox> parts() { return parts; }
    public int eraTileCount() { return eraTileCount; }
    public double boundingRadiusM() { return boundingRadiusM; }

    /**
     * 计算指定部件在当前帧车辆实时 6-DOF 姿态、炮塔实时偏航角（rad）与炮管实时俯仰角（rad）下的精确世界 OBB。
     * <p>
     * 旋转约定与 {@code TrackedVehicleController} / {@code BedrockBoneObbAligner} 完全一致：
     * <ul>
     *   <li>{@code turretYawRad} 绕底盘局部 {@code +Y} 旋转（右手法则）；</li>
     *   <li>{@code barrelPitchRad} 绕炮塔局部 {@code +X} 旋转（炮管抬升/俯角）。</li>
     * </ul>
     */
    public WorldObb toWorldObb(
            ArmorPartBox part,
            Vec3d entityOriginWorld,
            Quatd hullRotWorld,
            double turretYawRad,
            double barrelPitchRad
    ) {
        Vec3d localPos;
        Quatd boneLocalRot;
        switch (part.boneRole()) {
            case HULL -> {
                localPos = part.bindCenterMc();
                boneLocalRot = Quatd.Companion.getIDENTITY();
            }
            case TURRET -> {
                Quatd qTurret = fromAxisAngle(0.0, 1.0, 0.0, turretYawRad);
                Vec3d rel = part.bindCenterMc().minus(turretPivotMc);
                localPos = turretPivotMc.plus(qTurret.rotate(rel));
                boneLocalRot = qTurret;
            }
            case BARREL -> {
                Quatd qTurret = fromAxisAngle(0.0, 1.0, 0.0, turretYawRad);
                Quatd qBarrel = fromAxisAngle(1.0, 0.0, 0.0, barrelPitchRad);
                Vec3d relBarrel = part.bindCenterMc().minus(barrelPivotMc);
                Vec3d inTurret = barrelPivotMc.plus(qBarrel.rotate(relBarrel));
                Vec3d relTurret = inTurret.minus(turretPivotMc);
                localPos = turretPivotMc.plus(qTurret.rotate(relTurret));
                boneLocalRot = qTurret.times(qBarrel);
            }
            default -> {
                localPos = part.bindCenterMc();
                boneLocalRot = Quatd.Companion.getIDENTITY();
            }
        }
        Vec3d worldCenter = entityOriginWorld.plus(hullRotWorld.rotate(localPos));
        Quatd worldRot = hullRotWorld.times(boneLocalRot).times(part.localRotMc()).normalized();
        return new WorldObb(part, worldCenter, worldRot);
    }

    /** 从 Blockbench MCP 导出的 {@code *.armor.json} 与 {@code *.armor_meta.json} 构造运行时 3D 装甲模型。 */
    public static VehicleArmorModel parse(String modelKey, JsonObject geoRoot, JsonObject metaRoot) {
        Map<String, BoneRole> boneRoles = new HashMap<>();
        if (metaRoot.has("bone_roles") && metaRoot.get("bone_roles").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : metaRoot.getAsJsonObject("bone_roles").entrySet()) {
                boneRoles.put(e.getKey(), BoneRole.parse(e.getValue().getAsString()));
            }
        }
        Map<String, List<String>> boneCubeOrder = new HashMap<>();
        if (metaRoot.has("bone_cube_order") && metaRoot.get("bone_cube_order").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : metaRoot.getAsJsonObject("bone_cube_order").entrySet()) {
                List<String> list = new ArrayList<>();
                if (e.getValue().isJsonArray()) {
                    for (JsonElement el : e.getValue().getAsJsonArray()) list.add(el.getAsString());
                }
                boneCubeOrder.put(e.getKey(), list);
            }
        }
        JsonObject partsMeta = metaRoot.has("parts") && metaRoot.get("parts").isJsonObject()
                ? metaRoot.getAsJsonObject("parts") : new JsonObject();

        JsonArray geos = geoRoot.getAsJsonArray("minecraft:geometry");
        JsonObject geo0 = geos.get(0).getAsJsonObject();
        JsonArray bones = geo0.getAsJsonArray("bones");

        Vec3d turretPivot = new Vec3d(0.0, 1.75, 0.0);
        Vec3d barrelPivot = new Vec3d(0.0, 2.15, 1.40);
        List<ArmorPartBox> outParts = new ArrayList<>();
        int eraCounter = 0;

        for (JsonElement bEl : bones) {
            JsonObject bone = bEl.getAsJsonObject();
            String boneName = bone.get("name").getAsString();
            BoneRole boneRole = boneRoles.getOrDefault(boneName, inferBoneRole(boneName));
            Vec3d bonePivotMc = readBedrockVecAsMcMeters(bone.getAsJsonArray("pivot"));
            if (boneRole == BoneRole.TURRET) turretPivot = bonePivotMc;
            else if (boneRole == BoneRole.BARREL) barrelPivot = bonePivotMc;

            if (!bone.has("cubes") || !bone.get("cubes").isJsonArray()) continue;
            JsonArray cubes = bone.getAsJsonArray("cubes");
            List<String> orderedNames = boneCubeOrder.getOrDefault(boneName, Collections.emptyList());

            for (int i = 0; i < cubes.size(); i++) {
                JsonObject c = cubes.get(i).getAsJsonObject();
                String cname = c.has("name") ? c.get("name").getAsString()
                        : (i < orderedNames.size() ? orderedNames.get(i) : (boneName + "_cube_" + i));
                JsonObject mp = partsMeta.has(cname) && partsMeta.get(cname).isJsonObject()
                        ? partsMeta.getAsJsonObject(cname) : new JsonObject();

                // Bedrock origin/size (px) -> MC 米坐标 (+X 左 = -X_bedrock)
                JsonArray oArr = c.getAsJsonArray("origin");
                JsonArray sArr = c.getAsJsonArray("size");
                double ox = oArr.get(0).getAsDouble() / 16.0;
                double oy = oArr.get(1).getAsDouble() / 16.0;
                double oz = oArr.get(2).getAsDouble() / 16.0;
                double sx = Math.max(0.02, sArr.get(0).getAsDouble() / 16.0);
                double sy = Math.max(0.02, sArr.get(1).getAsDouble() / 16.0);
                double sz = Math.max(0.02, sArr.get(2).getAsDouble() / 16.0);

                // Bedrock 盒中心 -> 镜像 X 得 MC 右手局部坐标中心
                Vec3d centerUnrotMc = new Vec3d(-(ox + sx * 0.5), oy + sy * 0.5, oz + sz * 0.5);
                Vec3d halfExtents = new Vec3d(sx * 0.5, sy * 0.5, sz * 0.5);

                // 若 cube 带有旋转（如倾斜首上、箭簇炮塔颊部），还原 Bedrock 旋转为 MC 右手局部旋转
                Quatd localRotMc = Quatd.Companion.getIDENTITY();
                Vec3d finalCenterMc = centerUnrotMc;
                if (c.has("rotation") && c.get("rotation").isJsonArray()) {
                    JsonArray rArr = c.getAsJsonArray("rotation");
                    double rxB = rArr.get(0).getAsDouble();
                    double ryB = rArr.get(1).getAsDouble();
                    double rzB = rArr.get(2).getAsDouble();
                    if (Math.abs(rxB) > 1e-4 || Math.abs(ryB) > 1e-4 || Math.abs(rzB) > 1e-4) {
                        // Blockbench Bedrock 导出规则: bedrock_rot = [-bb_rx, -bb_ry, +bb_rz]
                        // 逆变换回 MC 右手局部 Euler (Z·Y·X): rx = -rxB, ry = -ryB, rz = +rzB
                        localRotMc = eulerZyxDeg(-rxB, -ryB, rzB);
                        Vec3d cubePivotMc = c.has("pivot") && c.get("pivot").isJsonArray()
                                ? readBedrockVecAsMcMeters(c.getAsJsonArray("pivot"))
                                : centerUnrotMc;
                        finalCenterMc = cubePivotMc.plus(localRotMc.rotate(centerUnrotMc.minus(cubePivotMc)));
                    }
                }

                PartRole role = PartRole.parse(getStr(mp, "role", inferPartRole(cname)));
                int eraBit = -1;
                if (role == PartRole.ERA && eraCounter < 64) {
                    eraBit = eraCounter++;
                }

                outParts.add(new ArmorPartBox(
                        cname,
                        boneName,
                        boneRole,
                        role,
                        getStr(mp, "zone", "GENERIC"),
                        getStr(mp, "material", "RHA"),
                        mp.has("module") ? mp.get("module").getAsString()
                                : (mp.has("damage_module") ? mp.get("damage_module").getAsString() : null),
                        mp.has("crew_role") ? mp.get("crew_role").getAsString() : null,
                        finalCenterMc,
                        halfExtents,
                        localRotMc,
                        getFloat(mp, "nominal_mm", role == PartRole.MODULE ? 10.0f : 80.0f),
                        getFloat(mp, "ke_rha_mm", role == PartRole.MODULE ? 10.0f : 100.0f),
                        getFloat(mp, "ce_rha_mm", role == PartRole.MODULE ? 10.0f : 120.0f),
                        getFloat(mp, "era_ke_reduction", 0.0f),
                        getFloat(mp, "era_ce_reduction", 0.0f),
                        getFloat(mp, "slat_heat_defeat_chance", 0.0f),
                        getFloat(mp, "spall_mult", 1.0f),
                        getFloat(mp, "damage_mult", 1.0f),
                        mp.has("blowout_panels") && mp.get("blowout_panels").getAsBoolean(),
                        eraBit
                ));
            }
        }
        return new VehicleArmorModel(modelKey, turretPivot, barrelPivot, outParts, eraCounter);
    }

    private static BoneRole inferBoneRole(String boneName) {
        String lo = boneName.toLowerCase(Locale.ROOT);
        if (lo.contains("barrel") || lo.contains("gun")) return BoneRole.BARREL;
        if (lo.contains("turret")) return BoneRole.TURRET;
        return BoneRole.HULL;
    }

    private static String inferPartRole(String name) {
        String lo = name.toLowerCase(Locale.ROOT);
        if (lo.startsWith("era_")) return "ERA";
        if (lo.startsWith("slat_")) return "SLAT";
        if (lo.startsWith("mod_track")) return "TRACK";
        if (lo.startsWith("mod_")) return "MODULE";
        return "ARMOR";
    }

    private static Vec3d readBedrockVecAsMcMeters(@Nullable JsonArray arr) {
        if (arr == null || arr.size() < 3) return Vec3d.Companion.getZERO();
        return new Vec3d(
                -arr.get(0).getAsDouble() / 16.0,
                arr.get(1).getAsDouble() / 16.0,
                arr.get(2).getAsDouble() / 16.0
        );
    }

    private static String getStr(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }

    private static float getFloat(JsonObject o, String k, float def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsFloat() : def;
    }

    public static Quatd fromAxisAngle(double ax, double ay, double az, double rad) {
        double half = 0.5 * rad;
        double s = Math.sin(half);
        double c = Math.cos(half);
        return new Quatd(ax * s, ay * s, az * s, c).normalized();
    }

    public static Quatd eulerZyxDeg(double rxDeg, double ryDeg, double rzDeg) {
        Quatd qx = fromAxisAngle(1.0, 0.0, 0.0, Math.toRadians(rxDeg));
        Quatd qy = fromAxisAngle(0.0, 1.0, 0.0, Math.toRadians(ryDeg));
        Quatd qz = fromAxisAngle(0.0, 0.0, 1.0, Math.toRadians(rzDeg));
        return qz.times(qy).times(qx).normalized();
    }
}
