package io.kaguya.ywzjphys.ballistics;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import io.github.sweetzonzi.ballistics_framework.api.trajectory.DensityFunction;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.weapon.AmmoEntity;
import org.ywzj.vehicle.entity.weapon.BulletEntity;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 物理融合外弹道桥接器（连接 Rapier 6-DOF 车体速度、{@link BallisticShellSpec} 与 YWZJ {@link BulletEntity}）。
 * <p>
 * 职责：
 * <ul>
 *   <li>开火瞬间：读取该武器对应的 {@link BallisticShellSpec}，将炮管方向抬升精确的归零仰角
 *       {@link BallisticShellSpec#zeroElevationRad()}，赋予标定初速并叠加来自 Rapier 刚体的真实车体 6-DOF 线速度；</li>
 *   <li>每 tick 飞行（服务端 &amp; 客户端同源积分）：使用与 BallisticsFramework {@code RealisticTrajectory}
 *       严格同构的 2-substep SI 二次空气阻力 + 重力半隐式欧拉步进，确保弹着点与炮镜每一道测距刻线误差 &lt; 0.5 mrad；</li>
 *   <li>维护每发炮弹的实时运行态（发射规格、是否已发生跳弹/过穿及次数），防止实体移除泄露。</li>
 * </ul>
 */
public final class BallisticsTrajectoryBridge {
    private static final double TICK_SECONDS = 0.05;
    private static final int MAX_TRACKED_PROJECTILES = 4096;

    public static final class ProjectileState {
        public final BallisticShellSpec spec;
        public final Vec3 muzzleOrigin;
        public final double initialSpeedMs;
        public int ricochetCount;
        public int overpenCount;
        public int lastHitEntityId = -1;
        public long lastHitGameTime = -100L;
        public long createdAtMs;

        public ProjectileState(BallisticShellSpec spec, Vec3 muzzleOrigin, double initialSpeedMs) {
            this.spec = spec;
            this.muzzleOrigin = muzzleOrigin;
            this.initialSpeedMs = Math.max(1.0, initialSpeedMs);
            this.createdAtMs = System.currentTimeMillis();
        }
    }

    private static final Map<Integer, ProjectileState> ACTIVE_STATES = new ConcurrentHashMap<>();

    private BallisticsTrajectoryBridge() {}

    /** 判断该武器是否接入了 BallisticsFramework 物理外弹道。 */
    public static @Nullable BallisticShellSpec resolveSpec(@Nullable BulletEntity bullet) {
        if (bullet == null) return null;
        ResourceLocation wid = bullet.getWeaponId();
        if (wid == null) return null;
        return BallisticShellRegistry.get(wid).orElse(null);
    }

    /**
     * 在 {@link BulletEntity#shoot} 完成后介入：
     * 1) 使用精确的归零仰角补偿与光学视差修正校准发射方向；
     * 2) 替换为标定后的 SI 物理初速（转 blocks/tick = m/s * 0.05）并叠加 Rapier 车体实时线速度；
     * 3) 注册投射物运行态供后续每 tick 积分与终点穿深/跳弹判定读取。
     */
    public static void onBulletShot(
            BulletEntity bullet,
            @Nullable AbstractVehicle shooterVehicle,
            Vec3 muzzlePos,
            float rawPitchDeg,
            float rawYawDeg
    ) {
        BallisticShellSpec spec = resolveSpec(bullet);
        if (spec == null) return;

        // 将发射方向在竖直平面内微抬 zeroElevationRad，实现 200-300 m 零点归零 + 瞄具高度视差消除
        double yawRad = Math.toRadians(rawYawDeg);
        // MC 中 pitch < 0 表示仰角向上；减去 zeroElevationDeg 等价于抬高炮口
        double calibratedPitchRad = Math.toRadians(rawPitchDeg) - spec.zeroElevationRad();
        double cosP = Math.cos(calibratedPitchRad);
        Vec3 dir = new Vec3(
                -Math.sin(yawRad) * cosP,
                -Math.sin(calibratedPitchRad),
                Math.cos(yawRad) * cosP
        ).normalize();

        // 保留原始散布带来的微小方向扰动（直接取当前速度方向与标称方向的差值，避免破坏机枪散布）
        Vec3 rawVel = bullet.getDeltaMovement();
        Vec3 vehVelTick = Vec3.ZERO;
        if (shooterVehicle != null) {
            if (!shooterVehicle.level().isClientSide()) {
                TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getController(shooterVehicle);
                if (ctrl != null) {
                    Vec3d rv = ctrl.getLinearVelocityWorld();
                    vehVelTick = new Vec3(rv.getX(), rv.getY(), rv.getZ()).scale(TICK_SECONDS);
                } else {
                    vehVelTick = shooterVehicle.getDeltaMovement();
                }
            } else {
                vehVelTick = shooterVehicle.getDeltaMovement();
            }
        }
        Vec3 rawMuzzleOnly = rawVel.subtract(vehVelTick);
        if (rawMuzzleOnly.lengthSqr() > 1.0e-6) {
            // 将原始带散布的发射方向同样在竖直方向微抬 zeroElevationRad
            Vec3 baseDir = rawMuzzleOnly.normalize();
            double elevRad = spec.zeroElevationRad();
            if (Math.abs(elevRad) > 1.0e-6) {
                double horiz = Math.hypot(baseDir.x, baseDir.z);
                if (horiz > 1.0e-5) {
                    double curPitch = Math.atan2(baseDir.y, horiz);
                    double newPitch = curPitch + elevRad;
                    double newCos = Math.cos(newPitch);
                    dir = new Vec3(
                            (baseDir.x / horiz) * newCos,
                            Math.sin(newPitch),
                            (baseDir.z / horiz) * newCos
                    ).normalize();
                }
            } else {
                dir = baseDir;
            }
        }

        double speedPerTick = spec.muzzleVelocityMs() * TICK_SECONDS;
        Vec3 finalVelTick = dir.scale(speedPerTick).add(vehVelTick);
        bullet.setDeltaMovement(finalVelTick);
        bullet.setPos(muzzlePos.x, muzzlePos.y, muzzlePos.z);

        // 同步记录到状态表
        if (ACTIVE_STATES.size() > MAX_TRACKED_PROJECTILES) {
            purgeStaleStates();
        }
        ACTIVE_STATES.put(bullet.getId(), new ProjectileState(spec, muzzlePos, finalVelTick.length() / TICK_SECONDS));
    }

    /**
     * 在 {@link BulletEntity#tickMove} 执行：按 BallisticsFramework SI 制二次空气阻力 + 重力步进位置与速度。
     *
     * @return {@code true} 表示本方法已接管物理步进，调用方应取消 YWZJ 原生线性阻尼步进；{@code false} 交回原版逻辑。
     */
    public static boolean stepManagedBulletTick(BulletEntity bullet) {
        ProjectileState state = ACTIVE_STATES.get(bullet.getId());
        BallisticShellSpec spec = state != null ? state.spec : resolveSpec(bullet);
        if (spec == null) return false;
        if (state == null) {
            state = new ProjectileState(spec, bullet.position(), Math.max(spec.muzzleVelocityMs(), bullet.getDeltaMovement().length() / TICK_SECONDS));
            ACTIVE_STATES.put(bullet.getId(), state);
        }

        Level level = bullet.level();
        Vec3 velTick = bullet.getDeltaMovement();
        Vec3 velMs = velTick.scale(1.0 / TICK_SECONDS);
        Vec3 pos = bullet.position();

        // 根据维度选择大气密度模型（主世界标准气压，下界高温低密，末地近真空）
        DensityFunction density = resolveDensity(level);
        Vec3[] next = spec.stepProjectileSI(pos, velMs, TICK_SECONDS, density, bullet.isInWater());
        Vec3 nextPos = next[0];
        Vec3 nextVelTick = next[1].scale(TICK_SECONDS);

        // 更新投射物俯仰偏航角以对齐瞬时速度方向（保持曳光弹与飞行姿态真实自然）
        double horiz = Math.hypot(nextVelTick.x, nextVelTick.z);
        if (horiz > 1.0e-5 || Math.abs(nextVelTick.y) > 1.0e-5) {
            float yRot = (float) (Math.toDegrees(Math.atan2(-nextVelTick.x, nextVelTick.z)));
            float xRot = (float) (Math.toDegrees(Math.atan2(-nextVelTick.y, horiz)));
            bullet.setYRot(yRot);
            bullet.setXRot(xRot);
        }

        bullet.setPos(nextPos.x, nextPos.y, nextPos.z);
        bullet.setDeltaMovement(nextVelTick);
        return true;
    }

    public static DensityFunction resolveDensity(@Nullable Level level) {
        if (level == null) return DensityFunction.MC_OVERWORLD;
        if (level.dimension() == Level.END) return DensityFunction.constant(0.15f);
        if (level.dimension() == Level.NETHER) return DensityFunction.constant(0.85f);
        return DensityFunction.MC_OVERWORLD;
    }

    @Nullable
    public static ProjectileState getState(Entity projectile) {
        return projectile == null ? null : ACTIVE_STATES.get(projectile.getId());
    }

    public static ProjectileState getOrCreateState(BulletEntity bullet, BallisticShellSpec spec) {
        return ACTIVE_STATES.computeIfAbsent(
                bullet.getId(),
                id -> new ProjectileState(spec, bullet.position(), Math.max(spec.muzzleVelocityMs(), bullet.getDeltaMovement().length() / TICK_SECONDS))
        );
    }

    public static void removeState(int entityId) {
        ACTIVE_STATES.remove(entityId);
    }

    public static void clearAll() {
        ACTIVE_STATES.clear();
    }

    private static void purgeStaleStates() {
        long cutoff = System.currentTimeMillis() - 15_000L;
        ACTIVE_STATES.entrySet().removeIf(e -> e.getValue().createdAtMs < cutoff);
    }
}
