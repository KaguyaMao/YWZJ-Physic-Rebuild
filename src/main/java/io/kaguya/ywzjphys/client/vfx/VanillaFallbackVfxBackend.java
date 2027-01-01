package io.kaguya.ywzjphys.client.vfx;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * 未安装 LumenFX 或特效资产缺席时的轻量原版粒子降级后端，确保客户端在任何环境下稳定且具备清晰战场视觉反馈。
 */
public final class VanillaFallbackVfxBackend implements VehicleVfxBackend {
    @Override
    public boolean isLumenFxActive() {
        return false;
    }

    @Override
    @Nullable
    public Handle spawn(
            ClientLevel level,
            ResourceLocation effectId,
            Vec3 pos,
            @Nullable Quaternionf rotation,
            float scale,
            float r, float g, float b, float a,
            boolean looping
    ) {
        if (level == null || pos == null || effectId == null) return null;
        String path = effectId.getPath();
        RandomSource rng = level.random;
        float s = Math.max(0.3f, scale);

        if (path.contains("penetration") || path.contains("ricochet") || path.contains("track_break")) {
            int count = path.contains("ricochet") ? 14 : 22;
            Vector3f dir = new Vector3f(0f, 1f, 0f);
            if (rotation != null) rotation.transform(dir);
            for (int i = 0; i < count; i++) {
                double vx = dir.x * (0.28 + rng.nextDouble() * 0.45) + (rng.nextDouble() - 0.5) * 0.35;
                double vy = dir.y * (0.28 + rng.nextDouble() * 0.45) + (rng.nextDouble() - 0.3) * 0.35;
                double vz = dir.z * (0.28 + rng.nextDouble() * 0.45) + (rng.nextDouble() - 0.5) * 0.35;
                level.addParticle(ParticleTypes.LAVA, pos.x, pos.y, pos.z, vx * s, vy * s, vz * s);
            }
            level.addParticle(ParticleTypes.FLASH, pos.x, pos.y, pos.z, 0, 0, 0);
        } else if (path.contains("detonation")) {
            level.addParticle(ParticleTypes.EXPLOSION_EMITTER, pos.x, pos.y, pos.z, 0, 0, 0);
            for (int i = 0; i < 36; i++) {
                level.addParticle(ParticleTypes.FLAME, pos.x, pos.y + 0.4, pos.z,
                        (rng.nextDouble() - 0.5) * 0.85 * s, 0.25 + rng.nextDouble() * 0.9 * s, (rng.nextDouble() - 0.5) * 0.85 * s);
                level.addParticle(ParticleTypes.CAMPFIRE_COSY_SMOKE, pos.x, pos.y + 0.6, pos.z,
                        (rng.nextDouble() - 0.5) * 0.35, 0.18 + rng.nextDouble() * 0.35, (rng.nextDouble() - 0.5) * 0.35);
            }
        } else if (path.contains("muzzle_dust") || path.contains("muzzle_ground_dust") || path.contains("muzzle_downrange_wake")) {
            boolean isWake = path.contains("downrange_wake");
            DustParticleOptions dust = new DustParticleOptions(new Vector3f(r, g, b), Math.min(4.0f, (isWake ? 2.2f : 1.8f) * s));
            int count = isWake ? 10 : 28;
            Vector3f dir = new Vector3f(0f, 1f, 0f);
            if (rotation != null) rotation.transform(dir);
            for (int i = 0; i < count; i++) {
                double ang = (Math.PI * 2.0 * i) / count + rng.nextDouble() * 0.2;
                double spd = (0.22 + rng.nextDouble() * 0.42) * s;
                double vx = isWake ? (dir.x * 0.35 * s + (rng.nextDouble() - 0.5) * 0.25) : Math.cos(ang) * spd;
                double vy = isWake ? (0.14 + rng.nextDouble() * 0.22) : (0.08 + rng.nextDouble() * 0.14);
                double vz = isWake ? (dir.z * 0.35 * s + (rng.nextDouble() - 0.5) * 0.25) : Math.sin(ang) * spd;
                level.addParticle(dust, pos.x + Math.cos(ang) * 0.7, pos.y + 0.15, pos.z + Math.sin(ang) * 0.7, vx, vy, vz);
            }
        } else if (path.contains("muzzle_bore_smoke")) {
            level.addParticle(ParticleTypes.SMOKE, pos.x, pos.y, pos.z, 0.02, 0.04 * s, 0.01);
        } else if (path.contains("muzzle_flash") || path.contains("mg_muzzle")) {
            boolean isMg = path.contains("mg_muzzle");
            level.addParticle(isMg ? ParticleTypes.FLAME : ParticleTypes.FLASH, pos.x, pos.y, pos.z, 0, 0, 0);
            int smokeCnt = isMg ? 2 : 10;
            for (int i = 0; i < smokeCnt; i++) {
                level.addParticle(ParticleTypes.SMOKE, pos.x, pos.y, pos.z,
                        (rng.nextDouble() - 0.5) * 0.18 * s, 0.04 + rng.nextDouble() * 0.08, (rng.nextDouble() - 0.5) * 0.18 * s);
            }
        } else if (path.contains("smoke_launcher")) {
            level.addParticle(ParticleTypes.FLAME, pos.x, pos.y, pos.z, 0, 0.06, 0);
            for (int i = 0; i < 10; i++) {
                level.addParticle(ParticleTypes.CAMPFIRE_COSY_SMOKE, pos.x, pos.y, pos.z,
                        (rng.nextDouble() - 0.5) * 0.22 * s, 0.12 + rng.nextDouble() * 0.18 * s, (rng.nextDouble() - 0.5) * 0.22 * s);
            }
        } else if (path.contains("water_splash")) {
            for (int i = 0; i < 8; i++) {
                level.addParticle(ParticleTypes.SPLASH, pos.x, pos.y, pos.z,
                        (rng.nextDouble() - 0.5) * 0.35 * s, 0.18 + rng.nextDouble() * 0.25 * s, (rng.nextDouble() - 0.5) * 0.35 * s);
            }
        } else if (path.contains("drive_track") || path.contains("drive_pivot")) {
            DustParticleOptions dust = new DustParticleOptions(new Vector3f(r, g, b), Math.min(3.0f, 1.25f * s));
            int cnt = path.contains("pivot") ? 5 : 3;
            for (int i = 0; i < cnt; i++) {
                level.addParticle(dust, pos.x + (rng.nextDouble() - 0.5) * 0.4, pos.y, pos.z + (rng.nextDouble() - 0.5) * 0.4,
                        (rng.nextDouble() - 0.5) * 0.12, 0.06 + rng.nextDouble() * 0.08, (rng.nextDouble() - 0.5) * 0.12);
            }
        } else if (path.contains("exhaust_")) {
            level.addParticle(path.contains("turbine") ? ParticleTypes.CLOUD : ParticleTypes.SMOKE,
                    pos.x, pos.y, pos.z, 0, 0.05 * s, 0);
        } else if (path.contains("cookoff") || path.contains("engine") || path.contains("wreck")) {
            level.addParticle(ParticleTypes.LARGE_SMOKE, pos.x, pos.y, pos.z, 0, 0.12 * s, 0);
            if (path.contains("cookoff")) {
                level.addParticle(ParticleTypes.FLAME, pos.x, pos.y, pos.z, 0, 0.32 * s, 0);
            }
        }
        return looping ? new DummyHandle() : null;
    }

    private static final class DummyHandle implements Handle {
        private boolean alive = true;
        @Override public boolean isAlive() { return alive; }
        @Override public void setPose(Vec3 pos, @Nullable Quaternionf rotation, float scale) {}
        @Override public void setColor(float r, float g, float b, float a) {}
        @Override public void close() { alive = false; }
    }
}
