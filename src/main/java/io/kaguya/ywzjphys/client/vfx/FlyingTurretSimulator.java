package io.kaguya.ywzjphys.client.vfx;

import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.Random;

/**
 * Squad 经典弹药架殉爆飞塔（Turret Toss）6-DOF 刚体抛射与落地碰撞弹跳仿真器：
 *
 * - 当坦克因弹药架起火殉爆阵亡时创建，接管炮塔在世界坐标系中的真实抛射轨迹；
 * - 车体残骸渲染时隐藏原 {@code turret} 子树，并由本仿真器将原炮塔以真实抛物线、高速三维翻滚、
 *   真实 MC 地形多点碰撞弹跳、空气阻力与滚动摩擦抛出并最终砸落/倒扣/插地静止；
 * - 飞行与翻滚期间持续向 LumenFX 汇报实时位置供拖尾火烟追踪，完全零车型硬编码。
 */
public final class FlyingTurretSimulator {
    private static final double GRAVITY = 9.81;
    private static final double MAX_LIFETIME_SEC = 45.0;

    public double x, y, z;
    public double vx, vy, vz;
    public final Quaternionf orientation = new Quaternionf();
    public float wx, wy, wz; // 世界系角速度 rad/s
    public final float turretPivotLocalY;
    public final float turretRadiusM;
    public boolean grounded = false;
    public int bounceCount = 0;
    public double ageSeconds = 0.0;

    public FlyingTurretSimulator(
            Vec3 worldTurretPivot,
            Quaternionf initialOrientation,
            Vec3 inheritedVel,
            float turretPivotLocalY,
            float turretRadiusM,
            int seed
    ) {
        this.x = worldTurretPivot.x;
        this.y = worldTurretPivot.y;
        this.z = worldTurretPivot.z;
        this.orientation.set(initialOrientation != null ? initialOrientation : new Quaternionf());
        this.turretPivotLocalY = turretPivotLocalY;
        this.turretRadiusM = Math.max(0.65f, turretRadiusM);

        Random rng = new Random(seed ^ 0x9E3779B9L);
        double angle = rng.nextDouble() * Math.PI * 2.0;
        double horiz = 1.8 + rng.nextDouble() * 3.4;
        // 真实 Squad 弹药架殉爆炮塔垂直抛射初速度 11.5 ~ 16.5 m/s（高度约 7 ~ 14 格）
        double upVel = 11.5 + rng.nextDouble() * 5.0;
        this.vx = (inheritedVel != null ? inheritedVel.x : 0.0) + Math.cos(angle) * horiz;
        this.vy = (inheritedVel != null ? Math.max(0.0, inheritedVel.y) : 0.0) + upVel;
        this.vz = (inheritedVel != null ? inheritedVel.z : 0.0) + Math.sin(angle) * horiz;

        // 偏心爆压诱发的三维剧烈翻滚角速度（1.8 ~ 4.8 rad/s）
        this.wx = (float) ((rng.nextBoolean() ? 1.0 : -1.0) * (1.8 + rng.nextDouble() * 3.0));
        this.wy = (float) ((rng.nextDouble() - 0.5) * 4.2);
        this.wz = (float) ((rng.nextBoolean() ? 1.0 : -1.0) * (1.5 + rng.nextDouble() * 2.8));
    }

    /**
     * 推进一帧飞塔 6-DOF 运动学与真实地形碰撞弹跳；若本帧发生剧烈砸地冲击则返回 true（触发落地二次尘烟与火花）。
     */
    public boolean step(double dtSeconds, @Nullable Level level) {
        double dt = Math.max(1.0 / 240.0, Math.min(1.0 / 30.0, dtSeconds));
        ageSeconds += dt;
        if (grounded && Math.abs(vx) + Math.abs(vy) + Math.abs(vz) < 0.03
                && Math.abs(wx) + Math.abs(wy) + Math.abs(wz) < 0.04) {
            vx = vy = vz = 0.0;
            wx = wy = wz = 0f;
            return false;
        }

        // 重力 + 轻微空气阻力
        double airDrag = Math.pow(0.992, dt * 60.0);
        vx *= airDrag;
        vz *= airDrag;
        vy = (vy - GRAVITY * dt) * airDrag;

        double nextX = x + vx * dt;
        double nextY = y + vy * dt;
        double nextZ = z + vz * dt;

        // 积分四元数角速度
        float wMag = (float) Math.sqrt(wx * wx + wy * wy + wz * wz);
        if (wMag > 1e-5f) {
            Quaternionf dq = new Quaternionf().fromAxisAngleRad(wx / wMag, wy / wMag, wz / wMag, wMag * (float) dt);
            orientation.premul(dq).normalize();
        }

        // 查询真实 MC 方块碰撞箱底面高度
        double floorY = findGroundY(nextX, nextY, nextZ, level);
        double minCenterY = floorY + turretRadiusM * 0.52;
        boolean hardImpact = false;

        if (nextY <= minCenterY) {
            nextY = minCenterY;
            if (vy < -3.8) {
                hardImpact = true;
            }
            if (Math.abs(vy) > 1.2 && bounceCount < 4) {
                vy = -vy * 0.34;
                vx *= 0.62;
                vz *= 0.62;
                wx *= 0.58f;
                wy *= 0.58f;
                wz *= 0.58f;
                bounceCount++;
                grounded = false;
            } else {
                vy = 0.0;
                double groundFric = Math.pow(0.68, dt * 60.0);
                vx *= groundFric;
                vz *= groundFric;
                wx *= (float) groundFric;
                wy *= (float) groundFric;
                wz *= (float) groundFric;
                grounded = true;
            }
        } else {
            grounded = false;
        }

        x = nextX;
        y = nextY;
        z = nextZ;
        return hardImpact;
    }

    private double findGroundY(double wxPos, double wyPos, double wzPos, @Nullable Level level) {
        if (level == null) return 0.0;
        AABB query = new AABB(wxPos - turretRadiusM, wyPos - 2.5, wzPos - turretRadiusM,
                wxPos + turretRadiusM, wyPos + 0.5, wzPos + turretRadiusM);
        double best = Double.NEGATIVE_INFINITY;
        for (var shape : level.getBlockCollisions(null, query)) {
            for (AABB b : shape.toAabbs()) {
                if (wxPos >= b.minX - 0.35 && wxPos <= b.maxX + 0.35 && wzPos >= b.minZ - 0.35 && wzPos <= b.maxZ + 0.35) {
                    if (b.maxY <= wyPos + 0.45 && b.maxY > best) {
                        best = b.maxY;
                    }
                }
            }
        }
        return best > Double.NEGATIVE_INFINITY ? best : level.getMinBuildHeight();
    }

    public boolean isExpired() {
        return ageSeconds > MAX_LIFETIME_SEC;
    }

    public Vec3 position() {
        return new Vec3(x, y, z);
    }

    public Vector3f velocityVector() {
        return new Vector3f((float) vx, (float) vy, (float) vz);
    }
}
