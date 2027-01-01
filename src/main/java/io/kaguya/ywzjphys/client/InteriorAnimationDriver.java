package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BoneState;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.LocalVehiclePlayer;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;
import org.ywzj.vehicle.vehicle.weapon.VehicleMultiWeapons;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用坦克完全体内构机械动画驱动器（借鉴 Roblox MTC4 & 现实 7 型主战坦克舱内联动，零车型硬编码）：
 *
 * 自动识别模型中存在的标准语义内构动画骨骼，支持车外中远距自动剔除以保障多车流畅，仅在乘员车内或近距观察时渲染与驱动：
 * 1. {@code int_gun_breech}（挂于 {@code barrel_action}）：自动同步 60 Hz 物理炮管驻退复进滑轨在舱内猛烈后坐 30–35 cm；
 * 2. {@code int_breech_block}（垂直楔式/螺式炮闩）：开炮复进末段自动下落开闩抛壳，装填完成瞬间咔嚓上移闭锁；
 * 3. {@code int_blast_door}（西系 M1A2 / 豹 2A6M 尾舱液压防爆隔离门）：装填中段横向滑开暴露尾舱待发弹，取弹后迅速自动回闭；
 * 4. {@code int_autoloader_carousel}（俄/乌/中系 AZ/MZ 转盘自动装弹机）：装填前段平滑绕 Y 轴步进旋转对准下一发弹盒；
 * 5. {@code int_autoloader_arm}（自动装弹机托弹举升臂）：对位后绕 X 轴向上抬起 58° 对齐炮尾推弹入膛，随后迅速落回盘底；
 * 6. {@code int_driver_controls}（西系/中系方向盘或 T-Bar）与 {@code int_driver_stick_L/R}（俄系双操纵杆）：
 *    按实测左右履带差速平滑偏转 ±38° / 前后拉杆；
 * 7. {@code int_gunner_handles}（炮手凯迪拉克/双联火控手柄）：随炮塔俯仰旋转角微倾联动。
 */
public final class InteriorAnimationDriver {
    public static final InteriorAnimationDriver INSTANCE = new InteriorAnimationDriver();

    /** 车外无乘员时内构可见的最大观察距离（m）；超出该距离自动 100% 剔除全部 int_* 骨骼渲染与动画以大幅提升多车帧率。 */
    public static final double EXTERIOR_INTERIOR_CULL_DIST_M = 8.5;
    public static final double EXTERIOR_INTERIOR_CULL_DIST_SQ = EXTERIOR_INTERIOR_CULL_DIST_M * EXTERIOR_INTERIOR_CULL_DIST_M;

    /** 全部标准语义内构骨骼名（涵盖机械动力先进火控风格 AZ/MZ 提弹架与链式推弹杆、静态合骨及兼容旧骨）。 */
    public static final List<String> INTERIOR_BONE_NAMES = List.of(
            "int_hull_static",
            "int_turret_static",
            "int_gun_cradle",
            "int_gun_cradle_guard",
            "int_gun_breech",
            "int_breech_block",
            "int_blast_door",
            "int_autoloader_carousel",
            "int_autoloader_arm",
            "int_az_lifter",
            "int_mz_lifter",
            "int_loader_rammer",
            "int_driver_controls",
            "int_driver_stick_L",
            "int_driver_stick_R",
            "int_gunner_handles",
            // 兼容旧版细拆骨骼名
            "int_hull_cabin",
            "int_driver_seat",
            "int_driver_dash",
            "int_hull_ammo_rack",
            "int_turret_basket",
            "int_gunner_seat",
            "int_gunner_console",
            "int_commander_seat",
            "int_commander_console",
            "int_loader_seat",
            "int_bustle_ammo_rack"
    );

    private static final class EntityInteriorAnimState {
        float smoothedSteer = 0.0f;
        float carouselAngleRad = 0.0f;
        boolean wasReloading = false;
        int reloadCycles = 0;
        long lastFrameNanos = 0L;
    }

    private final Map<Integer, EntityInteriorAnimState> states = new ConcurrentHashMap<>();

    private InteriorAnimationDriver() {}

    /** 纯数学可见性判据（已按性能优先策略停用内构渲染，恒返回 false，实现零内构开销）。 */
    public static boolean shouldRenderInteriorForDistance(boolean localPlayerRiding, double cameraDistSq) {
        return false;
    }

    /** 内构已移除，本方法恒返回 false，避免每帧对 100+ 载具执行多余的骨骼查找与动画计算。 */
    public static boolean shouldRenderInterior(@Nullable AbstractVehicle vehicle) {
        return false;
    }

    /** 批量切换模型上全部内构骨骼的可见性，中远距无人车辆零 GPU 内构面片提交。 */
    public static void setInteriorVisible(@Nullable BakedModelInstance modelInstance, boolean visible) {
        if (modelInstance == null) return;
        for (int i = 0, n = INTERIOR_BONE_NAMES.size(); i < n; i++) {
            BoneState bs = modelInstance.getBone(INTERIOR_BONE_NAMES.get(i));
            if (bs != null) {
                bs.visible = visible;
            }
        }
    }

    public void apply(
            AbstractVehicle vehicle,
            BakedModelInstance modelInstance,
            TrackedPhysicsConfig config,
            @Nullable VehicleRenderSnapshot snap,
            float partialTick
    ) {
        if (vehicle == null || modelInstance == null) return;
        EntityInteriorAnimState st = states.computeIfAbsent(vehicle.getId(), id -> new EntityInteriorAnimState());
        long now = System.nanoTime();
        float dt = st.lastFrameNanos == 0L ? (1f / 60f)
                : Math.max(1f / 240f, Math.min(1f / 20f, (now - st.lastFrameNanos) * 1.0e-9f));
        st.lastFrameNanos = now;

        // 1. 读取主炮装填归一化进度 p ∈ [0, 1]（0=刚开炮开始装填，1=装填完成待发）
        float reloadProgress = -1.0f;
        boolean reloading = false;
        WeaponUnit gun = vehicle.getPartUnit(config.hud().gunnerPartId()).orElse(null) instanceof WeaponUnit w ? w : null;
        if (gun != null) {
            AbstractVehicleWeapon<?> main = gun.getCurrentWeapon().orElse(null);
            if (main instanceof VehicleMultiWeapons multi) main = multi.getSelectedWeapon();
            if (main != null && main.isReloading() && main.getData() != null && main.getData().getReload() != null) {
                int totalTicks = Math.max(1, main.getData().getReload().getTime());
                float remain = Math.max(0.0f, main.getReloadTime() - partialTick);
                reloadProgress = Math.max(0.0f, Math.min(1.0f, 1.0f - remain / totalTicks));
                reloading = true;
            }
        }
        if (reloading && !st.wasReloading) {
            st.reloadCycles++;
        }
        st.wasReloading = reloading;

        float recoilM = snap != null ? snap.getBarrelRecoilM() : 0.0f;

        // 2. 垂直楔式/螺式炮闩 int_breech_block：复进末段打开，装填全程保持开闩，最后 12% 迅速闭锁
        BoneState breechBlock = modelInstance.getBone("int_breech_block");
        if (breechBlock != null) {
            breechBlock.y -= computeBreechBlockDropPx(reloading, reloadProgress, recoilM);
        }

        // 3. 西系尾舱液压防爆隔离门 int_blast_door：装填 0.14..0.78 横向滑开 8.5 px（53 cm）再迅速回闭隔离
        BoneState blastDoor = modelInstance.getBone("int_blast_door");
        if (blastDoor != null) {
            blastDoor.x += computeBlastDoorSlidePx(reloading, reloadProgress);
        }

        // 4. 俄/乌/中系转盘自动装弹机 int_autoloader_carousel（借鉴 Create-Fire-Control az_loader / mz_loader_new）：
        //    装填前段 0.00..0.20 平滑绕 Y 轴步进旋转 1 格弹盒对准后置提弹滑架
        BoneState carousel = modelInstance.getBone("int_autoloader_carousel");
        if (carousel != null) {
            st.carouselAngleRad = computeAutoloaderCarouselRad(st.reloadCycles, reloading, reloadProgress);
            carousel.rotation.rotationY(st.carouselAngleRad);
        }

        // 5. 自动装弹机提弹与链式推弹入膛（零车型硬编码，按模型语义骨骼自动路由 Create-Fire-Control 三大装弹机构！）
        BoneState azLifter = modelInstance.getBone("int_az_lifter");
        if (azLifter != null) {
            // AZ 盘式双停步垂直升降卡板（1:1 对标 az_loader.animation.json splint：升至高位推弹丸 -> 降半格推药筒 -> 回位）
            azLifter.y += computeAzLifterRisePx(reloading, reloadProgress);
        }
        BoneState mzLifter = modelInstance.getBone("int_mz_lifter");
        if (mzLifter != null) {
            // MZ 环形立式药筒一步 72.5° 翻转臂（1:1 对标 mz_loader_new.animation.json Ammunition rack）
            mzLifter.rotation.rotationX(computeMzLifterFlipRad(reloading, reloadProgress));
        }
        BoneState legacyArm = modelInstance.getBone("int_autoloader_arm");
        if (legacyArm != null) {
            legacyArm.rotation.rotationX(computeAutoloaderArmPitchRad(reloading, reloadProgress));
        }
        BoneState rammer = modelInstance.getBone("int_loader_rammer");
        if (rammer != null) {
            // 链式推弹杆（1:1 对标 az_loader 双脉冲 Chain1 / mz_loader_new 单步长行程 Chain1 / 西系尾舱装填轨）
            if (azLifter != null) {
                rammer.z += computeAzRammerStrokePx(reloading, reloadProgress);
            } else if (mzLifter != null) {
                rammer.z += computeMzRammerStrokePx(reloading, reloadProgress);
            } else {
                rammer.z += computeBustleRammerStrokePx(reloading, reloadProgress);
            }
        }

        // 6. 驾驶舱方向盘 / T-Bar / 俄系双操纵杆：按左右履带实测差速平滑联动
        float targetSteer = 0.0f;
        if (snap != null) {
            double diff = snap.getLeftTrackSpeedMps() - snap.getRightTrackSpeedMps();
            targetSteer = (float) Math.max(-1.0, Math.min(1.0, diff / 4.5));
        }
        float alpha = 1.0f - (float) Math.exp(-dt * 12.0);
        st.smoothedSteer += (targetSteer - st.smoothedSteer) * alpha;

        BoneState wheelCtrl = modelInstance.getBone("int_driver_controls");
        if (wheelCtrl != null) {
            wheelCtrl.rotation.rotationZ(-st.smoothedSteer * (float) Math.toRadians(36.0));
        }
        BoneState stickL = modelInstance.getBone("int_driver_stick_L");
        if (stickL != null) {
            float pullL = Math.max(0.0f, -st.smoothedSteer); // 左转拉左杆
            stickL.rotation.rotationX(-pullL * (float) Math.toRadians(22.0));
        }
        BoneState stickR = modelInstance.getBone("int_driver_stick_R");
        if (stickR != null) {
            float pullR = Math.max(0.0f, st.smoothedSteer); // 右转拉右杆
            stickR.rotation.rotationX(-pullR * (float) Math.toRadians(22.0));
        }

        // 7. 炮手火控手柄 int_gunner_handles：随主炮俯仰角同步微倾
        BoneState gunnerHandles = modelInstance.getBone("int_gunner_handles");
        if (gunnerHandles != null && snap != null) {
            float pitchTilt = Math.max(-0.35f, Math.min(0.35f, snap.getBarrelPitchRad() * 0.65f));
            gunnerHandles.rotation.rotationX(pitchTilt);
        }
    }

    public void removeEntity(int entityId) {
        states.remove(entityId);
    }

    public void clearAll() {
        states.clear();
    }

    public static float computeBreechBlockDropPx(boolean reloading, float reloadProgress, float recoilM) {
        float openFrac = 0.0f;
        if (reloading) {
            if (reloadProgress < 0.12f) {
                openFrac = smoothstep(0.02f, 0.12f, reloadProgress);
            } else if (reloadProgress < 0.86f) {
                openFrac = 1.0f;
            } else {
                openFrac = 1.0f - smoothstep(0.86f, 0.96f, reloadProgress);
            }
        } else if (recoilM > 0.05f) {
            openFrac = Math.min(0.6f, recoilM * 1.5f);
        }
        return openFrac * 2.8f;
    }

    public static float computeBlastDoorSlidePx(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float slideFrac = 0.0f;
        if (reloadProgress >= 0.14f && reloadProgress < 0.28f) {
            slideFrac = smoothstep(0.14f, 0.28f, reloadProgress);
        } else if (reloadProgress >= 0.28f && reloadProgress < 0.64f) {
            slideFrac = 1.0f;
        } else if (reloadProgress >= 0.64f && reloadProgress < 0.78f) {
            slideFrac = 1.0f - smoothstep(0.64f, 0.78f, reloadProgress);
        }
        return slideFrac * 8.5f;
    }

    public static float computeAutoloaderCarouselRad(int reloadCycles, boolean reloading, float reloadProgress) {
        float stepRad = (float) (Math.PI * 2.0 / 22.0);
        float baseAngle = Math.max(0, reloadCycles - (reloading ? 1 : 0)) * stepRad;
        float frac = reloading ? smoothstep(0.08f, 0.36f, reloadProgress) : 0.0f;
        return baseAngle + frac * stepRad;
    }

    /**
     * 1:1 复刻《机械动力：先进火控》az_loader.animation.json splint 双停步垂直升降曲线：
     * 0.20..0.46 垂直上升至 +13.5 px 对齐下层 APFSDS 弹丸 -> 0.64..0.69 精准下降一格至 +10.5 px 对齐上层发射药筒 -> 0.81..0.95 落回底盘归位。
     */
    public static float computeAzLifterRisePx(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        if (reloadProgress < 0.20f) return 0.0f;
        if (reloadProgress < 0.46f) return smoothstep(0.20f, 0.46f, reloadProgress) * 13.5f;
        if (reloadProgress < 0.64f) return 13.5f;
        if (reloadProgress < 0.69f) return 13.5f - smoothstep(0.64f, 0.69f, reloadProgress) * 3.0f;
        if (reloadProgress < 0.81f) return 10.5f;
        if (reloadProgress < 0.95f) return (1.0f - smoothstep(0.81f, 0.95f, reloadProgress)) * 10.5f;
        return 0.0f;
    }

    /**
     * 1:1 复刻《机械动力：先进火控》az_loader.animation.json Chain1 双脉冲链式推弹曲线：
     * 脉冲 1 (0.51..0.63) 推下层弹丸 +12.0 px 入膛并退回；脉冲 2 (0.69..0.81) 推上层发射药筒 +12.0 px 入膛并退回。
     */
    public static float computeAzRammerStrokePx(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float pulse1 = 0.0f;
        if (reloadProgress >= 0.51f && reloadProgress < 0.58f) {
            pulse1 = smoothstep(0.51f, 0.58f, reloadProgress);
        } else if (reloadProgress >= 0.58f && reloadProgress < 0.60f) {
            pulse1 = 1.0f;
        } else if (reloadProgress >= 0.60f && reloadProgress < 0.63f) {
            pulse1 = 1.0f - smoothstep(0.60f, 0.63f, reloadProgress);
        }
        float pulse2 = 0.0f;
        if (reloadProgress >= 0.69f && reloadProgress < 0.76f) {
            pulse2 = smoothstep(0.69f, 0.76f, reloadProgress);
        } else if (reloadProgress >= 0.76f && reloadProgress < 0.78f) {
            pulse2 = 1.0f;
        } else if (reloadProgress >= 0.78f && reloadProgress < 0.81f) {
            pulse2 = 1.0f - smoothstep(0.78f, 0.81f, reloadProgress);
        }
        return Math.max(pulse1, pulse2) * 12.0f;
    }

    /**
     * 1:1 复刻《机械动力：先进火控》mz_loader_new.animation.json Ammunition rack 一步 72.5° 翻转举升曲线（T-64BM2）。
     */
    public static float computeMzLifterFlipRad(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float frac = 0.0f;
        if (reloadProgress >= 0.21f && reloadProgress < 0.48f) {
            frac = smoothstep(0.21f, 0.48f, reloadProgress);
        } else if (reloadProgress >= 0.48f && reloadProgress < 0.72f) {
            frac = 1.0f;
        } else if (reloadProgress >= 0.72f && reloadProgress < 0.94f) {
            frac = 1.0f - smoothstep(0.72f, 0.94f, reloadProgress);
        }
        return -frac * (float) Math.toRadians(72.5);
    }

    /**
     * 1:1 复刻《机械动力：先进火控》mz_loader_new.animation.json Chain1 单步长行程链式推弹曲线（0.49..0.68）。
     */
    public static float computeMzRammerStrokePx(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float frac = 0.0f;
        if (reloadProgress >= 0.49f && reloadProgress < 0.59f) {
            frac = smoothstep(0.49f, 0.59f, reloadProgress);
        } else if (reloadProgress >= 0.59f && reloadProgress < 0.61f) {
            frac = 1.0f;
        } else if (reloadProgress >= 0.61f && reloadProgress < 0.68f) {
            frac = 1.0f - smoothstep(0.61f, 0.68f, reloadProgress);
        }
        return frac * 13.0f;
    }

    /**
     * 西系尾舱装填推弹轨曲线（参考 type_10_loader.animation.json：防爆门打开后 0.34..0.64 整装弹前送入膛并退回）。
     */
    public static float computeBustleRammerStrokePx(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float frac = 0.0f;
        if (reloadProgress >= 0.34f && reloadProgress < 0.52f) {
            frac = smoothstep(0.34f, 0.52f, reloadProgress);
        } else if (reloadProgress >= 0.52f && reloadProgress < 0.56f) {
            frac = 1.0f;
        } else if (reloadProgress >= 0.56f && reloadProgress < 0.66f) {
            frac = 1.0f - smoothstep(0.56f, 0.66f, reloadProgress);
        }
        return frac * 12.5f;
    }

    public static float computeAutoloaderArmPitchRad(boolean reloading, float reloadProgress) {
        if (!reloading) return 0.0f;
        float liftFrac = 0.0f;
        if (reloadProgress >= 0.36f && reloadProgress < 0.54f) {
            liftFrac = smoothstep(0.36f, 0.54f, reloadProgress);
        } else if (reloadProgress >= 0.54f && reloadProgress < 0.72f) {
            liftFrac = 1.0f;
        } else if (reloadProgress >= 0.72f && reloadProgress < 0.88f) {
            liftFrac = 1.0f - smoothstep(0.72f, 0.88f, reloadProgress);
        }
        return -liftFrac * (float) Math.toRadians(56.0);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        if (edge1 <= edge0) return x >= edge1 ? 1.0f : 0.0f;
        float t = Math.max(0.0f, Math.min(1.0f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3.0f - 2.0f * t);
    }
}
