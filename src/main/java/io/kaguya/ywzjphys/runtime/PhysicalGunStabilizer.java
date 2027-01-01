package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.turret.TurretServoConfig;

/**
 * 基于真实刚体动力学与 2 轴陀螺角速度前馈的物理火炮稳定器（100% 通用底层，零车型硬编码）。
 *
 * <h3>严格 MC / Rapier 右手坐标系约定（+Z 朝前，+Y 朝上，+X 朝乘员左）</h3>
 * <ul>
 *   <li>方向机关节（{@code turretLink}，轴 = {@code +Y}）：{@code +qYaw} 向乘员左侧旋转，即 {@code qYaw = -rad(ywzjYRot)}；</li>
 *   <li>高低机关节（{@code cradleLink}，轴 = {@code +X}）：{@code +qPitch} 向下压低炮管（下俯），{@code -qPitch} 抬高炮管（上仰），
 *       与 YWZJ {@code xRot} 符号完全一致：{@code qPitch = +rad(ywzjXRot)}；</li>
 *   <li>正运动学：{@code localDir(qYaw, qPitch) = (sin(qYaw)*cos(qPitch), -sin(qPitch), cos(qYaw)*cos(qPitch))}；</li>
 *   <li>逆运动学：{@code qYaw = atan2(localDir.x, localDir.z)}，{@code qPitch = atan2(-localDir.y, hypot(localDir.x, localDir.z))}；</li>
 *   <li>双轴陀螺前馈：车体局部角速度 {@code ω_b = Q_hull⁻¹ · ω_world} 在耳轴局部 X 轴和方向机局部 Y 轴的精确反向抵消分量：
 *       {@code qDotPitch_ff = -(ω_bx * cos(qYaw) - ω_bz * sin(qYaw))}，
 *       {@code qDotYaw_ff = -ω_by - tan(clamp(qPitch, -0.7, 0.7)) * (ω_bx * sin(qYaw) + ω_bz * cos(qYaw))}。</li>
 * </ul>
 *
 * <p>核心行为：
 * <ol>
 *   <li>稳定器开启（且引擎通电、炮塔环未瘫痪）：将炮管锁定在世界空间惯性目标向量 {@code desiredWorldAimDir}，
 *       60 Hz 物理子步连续结合车体实时四元数与角速度前馈驱动 Rapier 多体伺服关节，产生真实反作用力矩与机械俯仰硬限位；</li>
 *   <li>稳定器关闭（或炮塔瘫痪 / 无电）：解除世界惯性锁定与陀螺前馈，转为车体局部角伺服，炮管随车体俯仰/横滚/颠簸真实摇晃；</li>
 *   <li>玩家主动拉枪速率严格受炮塔物理最大角速度与战损倍率限制，绝不瞬移，也无超调回弹。</li>
 * </ol>
 */
public final class PhysicalGunStabilizer {

    public record ServoCommand(
            double continuousYawTargetRad,
            double yawTargetVelRadPerSec,
            double pitchTargetRad,
            double pitchTargetVelRadPerSec,
            boolean pitchLimitClamped,
            double worldAimErrorRad
    ) {}

    private final double yawMaxSpeedRadPerSec;
    private final double pitchMaxSpeedRadPerSec;
    /** 陀螺稳像补偿最大角速度（现代主战坦克双轴稳定器补偿峰值可达 45°–65°/s，高于慢速手摇速率）。 */
    private final double stabYawMaxSpeedRadPerSec;
    private final double stabPitchMaxSpeedRadPerSec;
    /** MC/YWZJ 符号的俯仰机械限位：pitchMinRad < 0（最大仰角，如 -20°），pitchMaxRad > 0（最大俯角，如 +10°）。 */
    private final double pitchMinRad;
    private final double pitchMaxRad;
    private final double stallErrorThresholdRad;

    private boolean initialized = false;
    private Vec3d lockedWorldAimDir = Vec3d.Companion.getUNIT_Z();
    private double commandedYawRad = 0.0;
    private double commandedPitchRad = 0.0;
    private double manualLocalYawRad = 0.0;
    private double manualLocalPitchRad = 0.0;

    public PhysicalGunStabilizer(TurretServoConfig cfg, double ywzjPitchMinDeg, double ywzjPitchMaxDeg) {
        this.yawMaxSpeedRadPerSec = Math.max(Math.toRadians(12.0), cfg.getYawMaxSpeedRadPerSec());
        this.pitchMaxSpeedRadPerSec = Math.max(Math.toRadians(8.0), cfg.getPitchMaxSpeedRadPerSec());
        this.stabYawMaxSpeedRadPerSec = Math.max(Math.toRadians(55.0), this.yawMaxSpeedRadPerSec * 1.85);
        this.stabPitchMaxSpeedRadPerSec = Math.max(Math.toRadians(45.0), this.pitchMaxSpeedRadPerSec * 2.10);
        // 统一转为 MC/YWZJ 俯仰符号：负为上仰，正为下俯
        double minR = Math.toRadians(Math.min(ywzjPitchMinDeg, ywzjPitchMaxDeg));
        double maxR = Math.toRadians(Math.max(ywzjPitchMinDeg, ywzjPitchMaxDeg));
        // 防呆：若传入配置是反号或全零则回退安全区间
        if (Math.abs(maxR - minR) < Math.toRadians(4.0)) {
            minR = -Math.abs(cfg.getPitchMaxRad());
            maxR = Math.abs(cfg.getPitchMinRad());
            if (Math.abs(maxR - minR) < Math.toRadians(4.0)) {
                minR = Math.toRadians(-18.0);
                maxR = Math.toRadians(8.0);
            }
        }
        this.pitchMinRad = minR;
        this.pitchMaxRad = maxR;
        this.stallErrorThresholdRad = Math.max(Math.toRadians(3.0), cfg.getStallErrorThresholdRad());
    }

    /** 右手系正运动学：车体局部关节角 (qYaw, qPitch) -> 车体局部炮管单位指向。 */
    public static Vec3d localDirFromAngles(double qYawRad, double qPitchRad) {
        double cosP = Math.cos(qPitchRad);
        return new Vec3d(
                Math.sin(qYawRad) * cosP,
                -Math.sin(qPitchRad),
                Math.cos(qYawRad) * cosP
        );
    }

    /** 右手系逆运动学：车体局部指向 -> [qYawRad, unclampedQPitchRad]。 */
    public static double[] anglesFromLocalDir(Vec3d localDir) {
        double len = localDir.length();
        if (!Double.isFinite(len) || len < 1.0e-8) {
            return new double[]{0.0, 0.0};
        }
        double x = localDir.getX() / len;
        double y = localDir.getY() / len;
        double z = localDir.getZ() / len;
        double horiz = Math.hypot(x, z);
        double qYaw = horiz > 1.0e-7 ? Math.atan2(x, z) : 0.0;
        double qPitch = Math.atan2(-y, Math.max(1.0e-7, horiz));
        return new double[]{qYaw, qPitch};
    }

    /**
     * 计算双轴陀螺仪角速度前馈补偿 [ffYawVelRadPerSec, ffPitchVelRadPerSec]。
     * 将车体世界角速度变换到车体局部系，求取反向抵消炮管空间漂移的精确关节角速度。
     */
    public static double[] computeGyroFeedforward(
            Quatd hullRot,
            Vec3d hullAngVelWorld,
            double qYawRad,
            double qPitchRad
    ) {
        Vec3d omegaLocal = hullRot.conjugate().rotate(hullAngVelWorld);
        double wx = omegaLocal.getX();
        double wy = omegaLocal.getY();
        double wz = omegaLocal.getZ();
        double cosY = Math.cos(qYawRad);
        double sinY = Math.sin(qYawRad);

        // 耳轴局部 X 轴在车体局部系中为 (cosY, 0, -sinY)
        double omegaPitchAxis = wx * cosY - wz * sinY;
        double ffPitchVel = -omegaPitchAxis;

        // 方向机绕车体局部 Y 轴的反向补偿，附带俯仰角下的车体横滚耦合修正
        double clampedPitch = clamp(qPitchRad, -0.70, 0.70);
        double ffYawVel = -wy - Math.tan(clampedPitch) * (wx * sinY + wz * cosY);
        return new double[]{ffYawVel, ffPitchVel};
    }

    /** 用当前物理位姿无缝初始化，避免首次启用或切换开关时炮管跳变。 */
    public void anchorToCurrentPose(Quatd hullRot, double actualYawRad, double actualPitchRad) {
        double clampedPitch = clamp(actualPitchRad, pitchMinRad, pitchMaxRad);
        double wrappedYaw = wrapRadSigned(actualYawRad);
        this.commandedYawRad = wrappedYaw;
        this.commandedPitchRad = clampedPitch;
        this.manualLocalYawRad = wrappedYaw;
        this.manualLocalPitchRad = clampedPitch;
        this.lockedWorldAimDir = hullRot.rotate(localDirFromAngles(wrappedYaw, clampedPitch)).normalized();
        this.initialized = true;
    }

    /** 更新玩家期望瞄准的世界空间目标向量（炮手转动鼠标/摇杆时调用）。 */
    public void setDesiredWorldAimDir(Vec3d worldDir) {
        double len = worldDir.length();
        if (Double.isFinite(len) && len > 1.0e-6) {
            this.lockedWorldAimDir = worldDir.times(1.0 / len);
        }
    }

    /** 更新玩家手动（无稳定器）瞄准的车体局部目标角。 */
    public void setManualLocalTarget(double localYawRad, double localPitchRad) {
        this.manualLocalYawRad = wrapRadSigned(localYawRad);
        this.manualLocalPitchRad = clamp(localPitchRad, pitchMinRad, pitchMaxRad);
    }

    public Vec3d getLockedWorldAimDir() {
        return lockedWorldAimDir;
    }

    public double getPitchMinRad() {
        return pitchMinRad;
    }

    public double getPitchMaxRad() {
        return pitchMaxRad;
    }

    /**
     * 执行单个物理子步（60 Hz）的真实双轴火炮稳定器动力学解算。
     *
     * @param stabilizerActive 是否启用双轴稳定（需同时满足玩家开关开启、引擎通电、炮塔环未瘫痪）
     * @param hasPower         炮塔是否具备电力/液压驱动（无电时仅保持当前关节角阻尼制动）
     * @param damageSpeedScale Squad 炮塔环模块血量对应的速率倍率（0.15 ~ 1.0）
     * @param hullRot          车体当前物理四元数
     * @param hullAngVelWorld  车体当前世界角速度（rad/s）
     * @param actualYawQ       Rapier 方向机关节连续实测角（rad，可能超出 ±π）
     * @param actualPitchQ     Rapier 高低机关节实测角（rad）
     * @param dt               物理子步时间步长（s，通常 1/60）
     */
    public ServoCommand step(
            boolean stabilizerActive,
            boolean hasPower,
            double damageSpeedScale,
            Quatd hullRot,
            Vec3d hullAngVelWorld,
            double actualYawQ,
            double actualPitchQ,
            double dt
    ) {
        double safeDt = Math.max(1.0e-4, Math.min(0.1, dt));
        double actualYawWrapped = wrapRadSigned(actualYawQ);
        double actualPitchClamped = clamp(actualPitchQ, pitchMinRad, pitchMaxRad);

        if (!initialized) {
            anchorToCurrentPose(hullRot, actualYawWrapped, actualPitchClamped);
        }

        if (!hasPower) {
            // 无电/熄火：炮塔与高低机保持制动，锁死在当前车体局部机械角，随车体起伏
            commandedYawRad = actualYawWrapped;
            commandedPitchRad = actualPitchClamped;
            manualLocalYawRad = actualYawWrapped;
            manualLocalPitchRad = actualPitchClamped;
            lockedWorldAimDir = hullRot.rotate(localDirFromAngles(actualYawWrapped, actualPitchClamped)).normalized();
            return new ServoCommand(actualYawQ, 0.0, actualPitchClamped, 0.0, false, 0.0);
        }

        double speedScale = clamp(damageSpeedScale, 0.15, 1.0);
        double targetLocalYaw;
        double targetLocalPitch;
        boolean pitchClamped = false;

        if (stabilizerActive) {
            // 1. 将世界空间锁定的目标向量逆变换至实时颠簸中的车体局部坐标系
            Vec3d localTarget = hullRot.conjugate().rotate(lockedWorldAimDir);
            double[] ang = anglesFromLocalDir(localTarget);
            targetLocalYaw = wrapRadSigned(ang[0]);
            double unclampedPitch = ang[1];
            targetLocalPitch = clamp(unclampedPitch, pitchMinRad, pitchMaxRad);
            pitchClamped = Math.abs(targetLocalPitch - unclampedPitch) > 1.0e-4;
            // 同步更新手动局部角基准，防止关闭稳定器瞬间炮管突然跳回旧角度
            manualLocalYawRad = targetLocalYaw;
            manualLocalPitchRad = targetLocalPitch;
        } else {
            // 稳定器关闭：严格锁定在车体局部参考角（车身颠簸/爬坡时炮管随车身刚性摇晃）
            targetLocalYaw = wrapRadSigned(manualLocalYawRad);
            targetLocalPitch = clamp(manualLocalPitchRad, pitchMinRad, pitchMaxRad);
            lockedWorldAimDir = hullRot.rotate(localDirFromAngles(actualYawWrapped, actualPitchClamped)).normalized();
        }

        // 2. 物理受阻防死锁检测：关节因撞障滞后于指令角时，玩家反向旋转瞬间解锁
        double yawTrackErr = wrapRadSigned(commandedYawRad - actualYawWrapped);
        double yawDesiredFromActual = wrapRadSigned(targetLocalYaw - actualYawWrapped);
        if (Math.abs(yawTrackErr) > stallErrorThresholdRad) {
            double blockedSign = Math.signum(yawTrackErr);
            if (Math.signum(yawDesiredFromActual) == -blockedSign) {
                commandedYawRad = actualYawWrapped;
            } else {
                commandedYawRad = wrapRadSigned(actualYawWrapped + blockedSign * stallErrorThresholdRad);
            }
        }

        double pitchTrackErr = commandedPitchRad - actualPitchClamped;
        double pitchDesiredFromActual = targetLocalPitch - actualPitchClamped;
        if (Math.abs(pitchTrackErr) > stallErrorThresholdRad) {
            double blockedSign = Math.signum(pitchTrackErr);
            if (Math.signum(pitchDesiredFromActual) == -blockedSign) {
                commandedPitchRad = actualPitchClamped;
            } else {
                commandedPitchRad = clamp(actualPitchClamped + blockedSign * stallErrorThresholdRad, pitchMinRad, pitchMaxRad);
            }
        }

        // 3. 物理速率限幅推进（开启稳定器时允许陀螺高速稳像补偿，关闭时按常规驱动速度）
        double effYawRate = (stabilizerActive ? stabYawMaxSpeedRadPerSec : yawMaxSpeedRadPerSec) * speedScale;
        double effPitchRate = (stabilizerActive ? stabPitchMaxSpeedRadPerSec : pitchMaxSpeedRadPerSec) * speedScale;

        double yawDelta = wrapRadSigned(targetLocalYaw - commandedYawRad);
        double yawStep = clamp(yawDelta, -effYawRate * safeDt, effYawRate * safeDt);
        commandedYawRad = wrapRadSigned(commandedYawRad + yawStep);

        double pitchDelta = targetLocalPitch - commandedPitchRad;
        double pitchStep = clamp(pitchDelta, -effPitchRate * safeDt, effPitchRate * safeDt);
        commandedPitchRad = clamp(commandedPitchRad + pitchStep, pitchMinRad, pitchMaxRad);

        // 4. 计算目标伺服速度：跟踪速度 + 2 轴陀螺仪反向角速度前馈（稳定器关闭时零前馈！）
        double yawVelCmd = yawStep / safeDt;
        double pitchVelCmd = pitchStep / safeDt;

        if (stabilizerActive) {
            double[] ff = computeGyroFeedforward(hullRot, hullAngVelWorld, actualYawWrapped, actualPitchClamped);
            yawVelCmd = clamp(yawVelCmd + ff[0], -effYawRate * 1.45, effYawRate * 1.45);
            // 若已顶死俯仰机械限位且前馈继续把炮管往限位外推，截断该方向前馈防止无谓打齿力矩
            double ffP = ff[1];
            if ((commandedPitchRad <= pitchMinRad + 1e-4 && ffP < 0.0)
                    || (commandedPitchRad >= pitchMaxRad - 1e-4 && ffP > 0.0)) {
                ffP = 0.0;
            }
            pitchVelCmd = clamp(pitchVelCmd + ffP, -effPitchRate * 1.45, effPitchRate * 1.45);
        }

        // 展开连续方向机关节目标角（防止穿过 ±π 车尾时 Rapier 无界旋转关节倒甩 360°）
        double continuousYawTarget = actualYawQ + wrapRadSigned(commandedYawRad - actualYawQ);

        // 估算当前实际炮管与世界锁定方向的稳像残差（供单元测试与遥测校验）
        Vec3d actualWorldDir = hullRot.rotate(localDirFromAngles(actualYawWrapped, actualPitchClamped)).normalized();
        double dot = clamp(actualWorldDir.dot(lockedWorldAimDir), -1.0, 1.0);
        double errRad = Math.acos(dot);

        return new ServoCommand(
                continuousYawTarget,
                yawVelCmd,
                commandedPitchRad,
                pitchVelCmd,
                pitchClamped,
                errRad
        );
    }

    public static double wrapRadSigned(double rad) {
        if (!Double.isFinite(rad)) return 0.0;
        double wrapped = (rad + Math.PI) % (2.0 * Math.PI);
        if (wrapped < 0.0) wrapped += 2.0 * Math.PI;
        return wrapped - Math.PI;
    }

    private static double clamp(double v, double lo, double hi) {
        if (!Double.isFinite(v)) return lo;
        return Math.max(lo, Math.min(hi, v));
    }
}
