package io.kaguya.ywzjphys.armor;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import io.github.sweetzonzi.ballistics_framework.api.PenetrationResult;
import io.kaguya.ywzjphys.armor.VehicleArmorModel.ArmorPartBox;
import io.kaguya.ywzjphys.armor.VehicleArmorModel.PartRole;
import io.kaguya.ywzjphys.armor.VehicleArmorModel.WorldObb;
import io.kaguya.ywzjphys.ballistics.BallisticShellSpec;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 严谨的三维旋转 OBB 多层装甲穿透、临界跳弹、过口径碾压、独立 ERA 爆轰消耗、SLAT 格栅切破引信、
 * 内部破片锥（Spall Cone）模块毁伤与背甲过穿（Over-penetration）物理求解器。
 * <p>
 * 纯静态无状态算法内核，100% 与 MC 运行时解耦，可供服务端 {@code BallisticsFramework} 协议管线与
 * JUnit 单元测试直接驱动。
 */
public final class ArmorPenetrationSolver {
    private static final double RAY_MAX_LEN_M = 18.0;
    private static final int SPALL_CONICAL_RAYS = 8;

    public record RayHit(
            WorldObb obb,
            double tEnter,
            double tExit,
            Vec3d entryWorld,
            Vec3d exitWorld,
            Vec3d normalWorld,
            double impactAngleDeg
    ) {}

    public record ModuleHitDamage(
            String partName,
            String moduleName,
            @Nullable String crewRole,
            float damage,
            Vec3d hitWorld,
            boolean blowoutPanels
    ) {}

    public record SolveReport(
            boolean hitAnything,
            PenetrationResult outcome,
            boolean overmatch,
            boolean eraDetonated,
            int detonatedEraBit,
            @Nullable Vec3d eraDetonationPos,
            @Nullable Vec3d eraDetonationNormal,
            boolean slatDefeatedHeat,
            boolean overPenetrated,
            @Nullable Vec3d exitWorldPos,
            @Nullable Vec3d exitDirWorld,
            @Nullable Vec3d primaryHitWorld,
            @Nullable Vec3d primaryNormalWorld,
            @Nullable Vec3d ricochetDirWorld,
            @Nullable ArmorPartBox primaryArmorPart,
            double impactAngleDeg,
            float effectiveRhaMm,
            float initialPenMm,
            float remainingPenMm,
            float hullDamage,
            List<ModuleHitDamage> moduleHits
    ) {
        public static SolveReport miss() {
            return new SolveReport(
                    false, PenetrationResult.BLOCKED, false,
                    false, -1, null, null, false,
                    false, null, null, null, null, null, null,
                    0.0, 0.0f, 0.0f, 0.0f, 0.0f, List.of()
            );
        }
    }

    private ArmorPenetrationSolver() {}

    /**
     * 对指定 3D 装甲模型执行完整射线-多层装甲-内部破片锥甲弹对抗解算。
     *
     * @param model             目标载具 3D 装甲/部件模型
     * @param entityOriginWorld 目标载具底盘纯实体原点（世界坐标）
     * @param hullRotWorld      目标载具 6-DOF 底盘旋转四元数
     * @param turretYawRad      炮塔实时相对偏航角（弧度）
     * @param barrelPitchRad    炮管实时相对俯仰角（弧度）
     * @param destroyedEraMask  本车已爆毁消耗的独立 ERA 位图（bit i == 1 表示该块已失效）
     * @param rayOriginWorld    弹丸射线起点（世界坐标，建议从命中点向来袭反方向回退 ~1.5 m 确保穿透表层 ERA）
     * @param rayDirWorld       弹丸飞行方向单位向量
     * @param currentSpeedMs    命中瞬间弹丸实际瞬时速率（m/s）
     * @param spec              弹药物理与穿深规格
     * @param deterministicRoll [0, 1) 之间的随机/确定性值（用于概率跳弹区间与 SLAT 切破引信判定）
     */
    public static SolveReport solve(
            VehicleArmorModel model,
            Vec3d entityOriginWorld,
            Quatd hullRotWorld,
            double turretYawRad,
            double barrelPitchRad,
            long destroyedEraMask,
            Vec3d rayOriginWorld,
            Vec3d rayDirWorld,
            double currentSpeedMs,
            BallisticShellSpec spec,
            double deterministicRoll
    ) {
        Vec3d dir = rayDirWorld.normalized();
        if (dir.length() < 1.0e-4) return SolveReport.miss();

        // 1. 构建全车所有实时随动世界 OBB 并收集全部主射线交点
        List<WorldObb> worldObbs = new ArrayList<>(model.parts().size());
        List<RayHit> hits = new ArrayList<>();
        for (ArmorPartBox part : model.parts()) {
            WorldObb obb = model.toWorldObb(part, entityOriginWorld, hullRotWorld, turretYawRad, barrelPitchRad);
            worldObbs.add(obb);
            RayHit rh = intersectRayObb(rayOriginWorld, dir, obb, RAY_MAX_LEN_M);
            if (rh != null) {
                hits.add(rh);
            }
        }
        if (hits.isEmpty()) {
            return SolveReport.miss();
        }
        hits.sort(Comparator.comparingDouble(RayHit::tEnter));

        float initialPen = spec.computePenetrationAtSpeed(currentSpeedMs);
        float remPen = initialPen;
        boolean chemical = spec.shellType().chemical;
        boolean isHeat = spec.shellType() == BallisticShellSpec.ShellType.HEAT;
        boolean isHesh = spec.shellType() == BallisticShellSpec.ShellType.HESH;
        boolean isHe = spec.shellType() == BallisticShellSpec.ShellType.HE;

        boolean eraDetonated = false;
        int detonatedEraBit = -1;
        Vec3d eraPos = null;
        Vec3d eraNormal = null;
        boolean slatDefeated = false;
        boolean anyOvermatch = false;
        boolean penetratedMainHull = false;

        ArmorPartBox primaryPart = null;
        Vec3d primaryHitPos = hits.get(0).entryWorld();
        Vec3d primaryNormal = hits.get(0).normalWorld();
        double primaryAngle = hits.get(0).impactAngleDeg();
        float primaryEffRha = 0.0f;

        Vec3d spallOrigin = null;
        float spallPlateMult = 1.0f;
        Vec3d lastArmorExitPos = null;

        Map<String, ModuleHitDamage> moduleDamageMap = new LinkedHashMap<>();
        int armorLayersPenetrated = 0;

        // 2. 沿主射线从外向内逐层结算：SLAT -> ERA -> 外裙/主装甲 -> 内部功能部件 -> 背甲过穿
        for (RayHit rh : hits) {
            ArmorPartBox part = rh.obb().part();
            PartRole role = part.role();

            if (role == PartRole.SLAT) {
                if (primaryPart == null) {
                    primaryPart = part;
                    primaryHitPos = rh.entryWorld();
                    primaryNormal = rh.normalWorld();
                    primaryAngle = rh.impactAngleDeg();
                    primaryEffRha = part.keRhaMm();
                }
                if (isHeat && deterministicRoll < part.slatHeatDefeatChance()) {
                    slatDefeated = true;
                    remPen *= 0.15f; // 格栅切破压电引信，破甲射流失效仅剩微弱机械撞击
                } else {
                    remPen = Math.max(0.0f, remPen - (chemical ? part.ceRhaMm() * 0.25f : part.keRhaMm()));
                }
                continue;
            }

            if (role == PartRole.ERA) {
                int bit = part.eraBitIndex();
                if (bit >= 0 && ((destroyedEraMask >>> bit) & 1L) != 0L) {
                    continue; // 该块 ERA 已在先前战斗中引爆消耗，射线直接穿透空位打主甲！
                }
                // 仅大口径穿甲/破甲/高爆能引爆重型反应装甲（7.62/12.7 机枪弹无法引爆重型 ERA）
                if (spec.caliberMm() >= 30.0f && !eraDetonated) {
                    eraDetonated = true;
                    detonatedEraBit = bit;
                    eraPos = rh.entryWorld();
                    eraNormal = rh.normalWorld();
                    float reduction = chemical ? part.eraCeReductionMm() : part.eraKeReductionMm();
                    remPen = Math.max(0.0f, remPen - reduction);
                } else {
                    float eraBase = chemical ? part.ceRhaMm() * 0.20f : part.nominalMm();
                    if (remPen < eraBase) {
                        return blockedOrRicochet(
                                rh, part, eraBase, initialPen, remPen, dir, spec, deterministicRoll,
                                eraDetonated, detonatedEraBit, eraPos, eraNormal, slatDefeated, false, moduleDamageMap
                        );
                    }
                    remPen -= eraBase * 0.5f;
                }
                continue;
            }

            if (role == PartRole.TRACK) {
                // 履带独立判定：直接累积履带毁伤，同时扣除薄钢板等效穿深后炮弹可继续击穿后方车体侧甲！
                if (primaryPart == null) {
                    primaryPart = part;
                    primaryHitPos = rh.entryWorld();
                    primaryNormal = rh.normalWorld();
                    primaryAngle = rh.impactAngleDeg();
                    primaryEffRha = part.keRhaMm();
                }
                float trackDmg = spec.baseDamage() * part.damageMult() * (chemical ? 1.15f : 0.85f);
                accumulateModule(moduleDamageMap, part, trackDmg, rh.entryWorld());
                float trackRha = computeEffectiveThickness(part, rh.impactAngleDeg(), spec, false);
                if (remPen < trackRha) {
                    // 未打穿履带后面的侧甲，但履带本身已承受直击高伤（大口径 HE/APFSDS 依然能直接打断履带！）
                    return new SolveReport(
                            true, PenetrationResult.PENETRATED, false,
                            eraDetonated, detonatedEraBit, eraPos, eraNormal, slatDefeated,
                            false, null, null, rh.entryWorld(), rh.normalWorld(), null, part,
                            rh.impactAngleDeg(), trackRha, initialPen, 0.0f,
                            spec.baseDamage() * 0.22f, new ArrayList<>(moduleDamageMap.values())
                    );
                }
                remPen -= trackRha * 0.65f;
                continue;
            }

            if (role == PartRole.MODULE) {
                if (penetratedMainHull || armorLayersPenetrated > 0) {
                    float directModDmg = spec.baseDamage() * part.damageMult() * 0.95f;
                    accumulateModule(moduleDamageMap, part, directModDmg, rh.entryWorld());
                    // 发动机/炮闩/传动厚重机械本体会吸收大量残余动能
                    if ("ENGINE".equals(part.moduleName()) || "BREECH".equals(part.moduleName())) {
                        remPen = Math.max(0.0f, remPen - 110.0f);
                    } else if ("FUEL".equals(part.moduleName())) {
                        remPen = Math.max(0.0f, remPen - 35.0f);
                    } else {
                        remPen = Math.max(0.0f, remPen - 20.0f);
                    }
                }
                continue;
            }

            // role == PartRole.ARMOR（主装甲 / 侧裙 / 炮塔颊部 / 首上 / 首下 / 炮盾 / 炮管）
            // 现实脱壳穿甲弹（APFSDS）实际撞击装甲的钨/贫铀长杆直径仅约为炮管口径的 25%（~27-31 mm），
            // 绝不可拿 125 mm 全口径套用 2x/3x 过口径去碾压 M1A2 82° 首上大斜坡！
            float overmatchCaliberMm = spec.shellType() == BallisticShellSpec.ShellType.APFSDS
                    ? spec.caliberMm() * 0.25f
                    : (spec.shellType() == BallisticShellSpec.ShellType.APDS ? spec.caliberMm() * 0.45f : spec.caliberMm());
            boolean overmatch3x = overmatchCaliberMm >= 3.0f * Math.max(1.0f, part.nominalMm());
            boolean overmatch2x = !overmatch3x && overmatchCaliberMm >= 2.0f * Math.max(1.0f, part.nominalMm());
            if (overmatch3x || overmatch2x) anyOvermatch = true;

            float effRha = computeEffectiveThickness(part, rh.impactAngleDeg(), spec, overmatch3x || overmatch2x);

            // 记录第一道实质装甲作为主击点
            if (primaryPart == null || primaryPart.role() != PartRole.ARMOR) {
                primaryPart = part;
                primaryHitPos = rh.entryWorld();
                primaryNormal = rh.normalWorld();
                primaryAngle = rh.impactAngleDeg();
                primaryEffRha = effRha;
            }

            // 第一道外甲尚未击穿时，先检查临界跳弹（3× 过口径强制不跳弹！）
            if (!penetratedMainHull && !overmatch3x) {
                float startRico = spec.ricochetStartDeg() + (overmatch2x ? 6.0f : 0.0f);
                float autoRico = spec.autoRicochetDeg() + (overmatch2x ? 5.0f : 0.0f);
                if (rh.impactAngleDeg() >= autoRico) {
                    Vec3d refl = reflect(dir, rh.normalWorld());
                    return new SolveReport(
                            true, PenetrationResult.RICOCHET, false,
                            eraDetonated, detonatedEraBit, eraPos, eraNormal, slatDefeated,
                            false, null, null, rh.entryWorld(), rh.normalWorld(), refl, part,
                            rh.impactAngleDeg(), effRha, initialPen, remPen, 0.0f, new ArrayList<>(moduleDamageMap.values())
                    );
                }
                if (rh.impactAngleDeg() >= startRico) {
                    double prob = (rh.impactAngleDeg() - startRico) / Math.max(1.0, autoRico - startRico);
                    if (deterministicRoll < prob && remPen < effRha * 1.45f) {
                        Vec3d refl = reflect(dir, rh.normalWorld());
                        return new SolveReport(
                                true, PenetrationResult.RICOCHET, false,
                                eraDetonated, detonatedEraBit, eraPos, eraNormal, slatDefeated,
                                false, null, null, rh.entryWorld(), rh.normalWorld(), refl, part,
                                rh.impactAngleDeg(), effRha, initialPen, remPen, 0.0f, new ArrayList<>(moduleDamageMap.values())
                        );
                    }
                }
            }

            // 特殊直击炮管逻辑：命中 GUN_BARREL 时大口径直接破坏炮闩
            if ("GUN_BARREL".equals(part.zone()) && spec.caliberMm() >= 30.0f) {
                accumulateModule(moduleDamageMap, new ArmorPartBox(
                        "mod_breech", part.boneName(), part.boneRole(), PartRole.MODULE,
                        "GUN_BARREL", "GUN_STEEL", "BREECH", null,
                        part.bindCenterMc(), part.halfExtentsMc(), part.localRotMc(),
                        90, 90, 90, 0, 0, 0, 0.5f, 1.0f, false, -1
                ), spec.baseDamage() * 0.75f, rh.entryWorld());
            }

            // 穿深判定
            if (remPen >= effRha) {
                remPen = Math.max(0.0f, remPen - effRha);
                armorLayersPenetrated++;
                lastArmorExitPos = rh.exitWorld();
                if (!penetratedMainHull && !part.zone().startsWith("SIDE_SKIRT")) {
                    penetratedMainHull = true;
                    spallOrigin = rh.exitWorld();
                    spallPlateMult = part.spallMult();
                } else if (spallOrigin == null) {
                    spallOrigin = rh.exitWorld();
                    spallPlateMult = part.spallMult();
                }
            } else {
                // 未击穿该层：
                if (!penetratedMainHull) {
                    // HESH 碎甲弹虽然不靠穿杆钻孔，但若击中非复合均质钢板且厚度在 HESH 剥落区间内，会在背甲激发强力内壁崩落破片！
                    if (isHesh && "RHA".equals(part.material()) && part.nominalMm() <= spec.penetration0mMm() * 1.15f) {
                        penetratedMainHull = true;
                        spallOrigin = rh.exitWorld();
                        spallPlateMult = 1.45f;
                        remPen = 0.0f;
                        break;
                    }
                    // 大口径 HE 虽未穿主甲但产生车外溅射冲击（可能震损炮塔环/外露履带并造成少量震荡伤）
                    float nonPenHullDmg = (isHe || isHesh) ? spec.baseDamage() * 0.16f : 0.0f;
                    return new SolveReport(
                            true, PenetrationResult.BLOCKED, anyOvermatch,
                            eraDetonated, detonatedEraBit, eraPos, eraNormal, slatDefeated,
                            false, null, null, primaryHitPos, primaryNormal, null, primaryPart,
                            primaryAngle, primaryEffRha, initialPen, remPen, nonPenHullDmg,
                            new ArrayList<>(moduleDamageMap.values())
                    );
                } else {
                    // 已经击穿外主甲，停在内部隔板或对侧背甲上（未过穿，全部动能释放在车舱内！）
                    remPen = 0.0f;
                    break;
                }
            }
        }

        // 3. 若已击穿车体/炮塔主甲，在车舱内投射 8 束 3D 破片锥（Spall Cone）精确遍历所有内部功能模块！
        if (penetratedMainHull && spallOrigin != null) {
            traceInternalSpallCone(worldObbs, spallOrigin, dir, spec, spallPlateMult, moduleDamageMap);
        }

        // 4. 判定是否过穿背甲（穿透 >= 2 道装甲板且离开车体后仍保留 > 35 mm 余穿）
        boolean overPen = penetratedMainHull && armorLayersPenetrated >= 2 && remPen > 35.0f && lastArmorExitPos != null;

        // 5. 结算车体主结构总伤（对齐 Squad 3000 HP 主战坦克 3–4 炮主甲击穿或弹药架一发 Cook-off 的严谨对抗节奏）
        float hullDmg;
        if (!penetratedMainHull) {
            // 仅击穿最外层轻侧裙但未触及主车体（例如打在车头侧裙边缘空气处）
            hullDmg = moduleDamageMap.isEmpty() ? spec.baseDamage() * 0.12f : spec.baseDamage() * 0.25f;
        } else {
            // 过穿薄甲无内部高价值模块命中时车体结构伤适度下调（0.72x）；完全在舱内释放能量或爆毁关键部件为全额 1.0x
            hullDmg = overPen && moduleDamageMap.isEmpty() ? spec.baseDamage() * 0.72f : spec.baseDamage();
            if (anyOvermatch) hullDmg *= 1.08f;
        }

        return new SolveReport(
                true,
                penetratedMainHull || !moduleDamageMap.isEmpty() ? PenetrationResult.PENETRATED : PenetrationResult.BLOCKED,
                anyOvermatch,
                eraDetonated,
                detonatedEraBit,
                eraPos,
                eraNormal,
                slatDefeated,
                overPen,
                overPen ? lastArmorExitPos : null,
                overPen ? dir : null,
                primaryHitPos,
                primaryNormal,
                null,
                primaryPart,
                primaryAngle,
                primaryEffRha,
                initialPen,
                remPen,
                hullDmg,
                new ArrayList<>(moduleDamageMap.values())
        );
    }

    private static SolveReport blockedOrRicochet(
            RayHit rh, ArmorPartBox part, float effRha, float initPen, float remPen,
            Vec3d dir, BallisticShellSpec spec, double roll,
            boolean eraDet, int eraBit, Vec3d eraPos, Vec3d eraNorm, boolean slatDef,
            boolean overmatch, Map<String, ModuleHitDamage> modMap
    ) {
        if (rh.impactAngleDeg() >= spec.ricochetStartDeg() && roll < 0.75) {
            return new SolveReport(
                    true, PenetrationResult.RICOCHET, overmatch,
                    eraDet, eraBit, eraPos, eraNorm, slatDef,
                    false, null, null, rh.entryWorld(), rh.normalWorld(), reflect(dir, rh.normalWorld()), part,
                    rh.impactAngleDeg(), effRha, initPen, remPen, 0.0f, new ArrayList<>(modMap.values())
            );
        }
        return new SolveReport(
                true, PenetrationResult.BLOCKED, overmatch,
                eraDet, eraBit, eraPos, eraNorm, slatDef,
                false, null, null, rh.entryWorld(), rh.normalWorld(), null, part,
                rh.impactAngleDeg(), effRha, initPen, remPen, 0.0f, new ArrayList<>(modMap.values())
        );
    }

    /** 计算在给定入射角、弹种转正与过口径规则下的有效视线等效厚度（mm RHA）。 */
    public static float computeEffectiveThickness(
            ArmorPartBox part,
            double impactAngleDeg,
            BallisticShellSpec spec,
            boolean overmatch
    ) {
        float baseRha = spec.shellType().chemical ? part.ceRhaMm() : part.keRhaMm();
        // 复合/大倾角首上等建模时 keRhaMm 已为垂直等效或标称 LOS，按实际法线偏角额外叠加视线倍率（上限 3.8x 防奇异）
        double normDeg = spec.normalizationDeg() * (overmatch ? 1.8 : 1.0);
        double effAngleDeg = Math.max(0.0, Math.min(82.0, impactAngleDeg - normDeg));
        if (spec.shellType() == BallisticShellSpec.ShellType.HESH) {
            // HESH 贴合角 35°–68° 表现优异，不随倾角急剧增加厚度
            double cosHesh = Math.max(0.55, Math.cos(Math.toRadians(effAngleDeg * 0.45)));
            return (float) (baseRha / cosHesh);
        }
        // 对于建模中本身带大倾斜旋转的 UFP/LFP/CHEEK，主表 ke_rha_mm 已代表正前方基准等效，仅对超出标称角的额外大斜角放大
        double cos = Math.max(0.24, Math.cos(Math.toRadians(effAngleDeg)));
        double slopeFactor = 1.0 / cos;
        // 若该块是专门按复合正面 LOS 标定的首上/颊部且入射角 < 50°，避免把已经计入倾斜的复合等效重复除以 cos
        if (("HULL_UFP".equals(part.zone()) || "TURRET_CHEEK".equals(part.zone())) && effAngleDeg < 52.0) {
            slopeFactor = 1.0 + (slopeFactor - 1.0) * 0.35;
        }
        return (float) (baseRha * Math.min(3.8, slopeFactor));
    }

    /** 击穿装甲后沿主射线方向在车体内部发射 8 束 3D 锥形破片射线，精确累加命中部件的破片毁伤。 */
    private static void traceInternalSpallCone(
            List<WorldObb> worldObbs,
            Vec3d spallOrigin,
            Vec3d mainDir,
            BallisticShellSpec spec,
            float plateSpallMult,
            Map<String, ModuleHitDamage> outMap
    ) {
        // 构造正交基底 (u, v, mainDir)
        Vec3d refUp = Math.abs(mainDir.getY()) < 0.9 ? new Vec3d(0.0, 1.0, 0.0) : new Vec3d(1.0, 0.0, 0.0);
        Vec3d u = cross(mainDir, refUp).normalized();
        Vec3d v = cross(mainDir, u).normalized();

        double halfAngleRad = Math.toRadians(spec.spallHalfAngleDeg());
        double spallReachM = 3.2;
        float perFragmentDmg = (spec.baseDamage() * 0.24f * spec.spallPower() * plateSpallMult) / SPALL_CONICAL_RAYS * 2.4f;

        for (int i = 0; i < SPALL_CONICAL_RAYS; i++) {
            double phi = (2.0 * Math.PI * i) / SPALL_CONICAL_RAYS;
            double coneAngle = (i % 2 == 0) ? halfAngleRad : halfAngleRad * 0.55;
            double sinA = Math.sin(coneAngle);
            double cosA = Math.cos(coneAngle);
            Vec3d fragDir = mainDir.times(cosA)
                    .plus(u.times(Math.cos(phi) * sinA))
                    .plus(v.times(Math.sin(phi) * sinA))
                    .normalized();

            // 破片遇到内部厚引擎块会停止，命中弹药架/炮闩/乘员/炮塔环则施加精准破片伤害
            RayHit closestStopper = null;
            List<RayHit> fragModHits = new ArrayList<>();
            for (WorldObb obb : worldObbs) {
                PartRole r = obb.part().role();
                if (r != PartRole.MODULE && r != PartRole.TRACK) continue;
                RayHit fh = intersectRayObb(spallOrigin, fragDir, obb, spallReachM);
                if (fh != null) {
                    fragModHits.add(fh);
                    if ("ENGINE".equals(obb.part().moduleName())
                            && (closestStopper == null || fh.tEnter() < closestStopper.tEnter())) {
                        closestStopper = fh;
                    }
                }
            }
            double maxT = closestStopper != null ? closestStopper.tExit() : spallReachM;
            for (RayHit fh : fragModHits) {
                if (fh.tEnter() <= maxT + 1e-4) {
                    double distFalloff = Math.max(0.35, 1.0 - fh.tEnter() / spallReachM * 0.55);
                    float d = (float) (perFragmentDmg * fh.obb().part().damageMult() * distFalloff);
                    accumulateModule(outMap, fh.obb().part(), d, fh.entryWorld());
                }
            }
        }
    }

    private static void accumulateModule(Map<String, ModuleHitDamage> map, ArmorPartBox part, float addDmg, Vec3d hitPos) {
        if (part.moduleName() == null || addDmg <= 0.0f) return;
        ModuleHitDamage prev = map.get(part.name());
        if (prev == null) {
            map.put(part.name(), new ModuleHitDamage(part.name(), part.moduleName(), part.crewRole(), addDmg, hitPos, part.blowoutPanels()));
        } else {
            map.put(part.name(), new ModuleHitDamage(part.name(), part.moduleName(), part.crewRole(), prev.damage() + addDmg, prev.hitWorld(), part.blowoutPanels()));
        }
    }

    /** 精确 Ray - 旋转 OBB (Oriented Bounding Box) Slab 求交，返回入射/出射点与真实面法线。 */
    @Nullable
    public static RayHit intersectRayObb(Vec3d rayOrigin, Vec3d rayDirUnit, WorldObb obb, double maxDist) {
        Quatd invQ = obb.rotWorld().conjugate();
        Vec3d lo = invQ.rotate(rayOrigin.minus(obb.centerWorld()));
        Vec3d ld = invQ.rotate(rayDirUnit);
        Vec3d he = obb.part().halfExtentsMc();

        double[] o = { lo.getX(), lo.getY(), lo.getZ() };
        double[] d = { ld.getX(), ld.getY(), ld.getZ() };
        double[] h = { he.getX(), he.getY(), he.getZ() };

        double tMin = -1.0e9;
        double tMax = maxDist;
        int hitAxis = -1;
        double hitSign = 1.0;

        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(d[axis]) < 1.0e-8) {
                if (o[axis] < -h[axis] || o[axis] > h[axis]) return null;
            } else {
                double invD = 1.0 / d[axis];
                double t1 = (-h[axis] - o[axis]) * invD;
                double t2 = (h[axis] - o[axis]) * invD;
                double sign = -1.0;
                if (t1 > t2) {
                    double tmp = t1; t1 = t2; t2 = tmp;
                    sign = 1.0;
                }
                if (t1 > tMin) {
                    tMin = t1;
                    hitAxis = axis;
                    hitSign = sign;
                }
                if (t2 < tMax) tMax = t2;
                if (tMin > tMax) return null;
            }
        }
        if (tMax < 0.0 || tMin > maxDist) return null;
        double tEnter = Math.max(0.0, tMin);
        double tExit = Math.min(maxDist, tMax);

        // 若射线起点已在盒内，按距盒面最近轴取反方向作为法线
        Vec3d localNormal;
        if (hitAxis == 0) localNormal = new Vec3d(hitSign, 0.0, 0.0);
        else if (hitAxis == 1) localNormal = new Vec3d(0.0, hitSign, 0.0);
        else if (hitAxis == 2) localNormal = new Vec3d(0.0, 0.0, hitSign);
        else localNormal = ld.times(-1.0).normalized();

        Vec3d worldNormal = obb.rotWorld().rotate(localNormal).normalized();
        // 确保法线永远面向来袭射线一侧
        double dot = dot(rayDirUnit, worldNormal);
        if (dot > 0.0) {
            worldNormal = worldNormal.times(-1.0);
            dot = -dot;
        }
        double cosTheta = Math.max(0.0, Math.min(1.0, -dot));
        double impactAngleDeg = Math.toDegrees(Math.acos(cosTheta));

        Vec3d entry = rayOrigin.plus(rayDirUnit.times(tEnter));
        Vec3d exit = rayOrigin.plus(rayDirUnit.times(tExit));
        return new RayHit(obb, tEnter, tExit, entry, exit, worldNormal, impactAngleDeg);
    }

    public static Vec3d reflect(Vec3d dirUnit, Vec3d normalUnit) {
        double d = dot(dirUnit, normalUnit);
        return dirUnit.minus(normalUnit.times(2.0 * d)).normalized();
    }

    private static double dot(Vec3d a, Vec3d b) {
        return a.getX() * b.getX() + a.getY() * b.getY() + a.getZ() * b.getZ();
    }

    private static Vec3d cross(Vec3d a, Vec3d b) {
        return new Vec3d(
                a.getY() * b.getZ() - a.getZ() * b.getY(),
                a.getZ() * b.getX() - a.getX() * b.getZ(),
                a.getX() * b.getY() - a.getY() * b.getX()
        );
    }
}
