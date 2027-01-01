package io.kaguya.ywzjphys.client.vfx;

import com.kltyton.lumenfx.api.client.EffectHandle;
import com.kltyton.lumenfx.api.client.VfxEffects;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;

import java.util.concurrent.atomic.AtomicLong;

/**
 * LumenFX 0.4.7 原生 GPU 粒子桥接实现（隔离加载，仅在 ModList 检测到 lumenfx 时实例化）。
 * 严格仅触发跨平台原生 JSON v1 特效（不含任何 Windows 专属 niagara 段），Linux/Windows 100% 稳定运行。
 */
public final class LumenVfxBackend implements VehicleVfxBackend {
    private static final AtomicLong SEED_GEN = new AtomicLong(0x5A3C91E7L);
    private final VehicleVfxBackend fallback;

    public LumenVfxBackend(VehicleVfxBackend fallback) {
        this.fallback = fallback;
    }

    @Override
    public boolean isLumenFxActive() {
        return true;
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
        if (level == null || effectId == null || pos == null) return null;
        try {
            if (!VfxEffects.hasEffect(effectId)) {
                return fallback.spawn(level, effectId, pos, rotation, scale, r, g, b, a, looping);
            }
            long seed = SEED_GEN.incrementAndGet() * 6364136223846793005L + level.getGameTime();
            EffectHandle raw = VfxEffects.spawn(level, effectId, pos, seed);
            if (raw == null) {
                return fallback.spawn(level, effectId, pos, rotation, scale, r, g, b, a, looping);
            }
            LumenHandle wrapped = new LumenHandle(raw);
            wrapped.setPose(pos, rotation, scale);
            if (r != 1.0f || g != 1.0f || b != 1.0f || a != 1.0f) {
                wrapped.setColor(r, g, b, a);
            }
            return wrapped;
        } catch (Throwable ignored) {
            return fallback.spawn(level, effectId, pos, rotation, scale, r, g, b, a, looping);
        }
    }

    private static final class LumenHandle implements Handle {
        private final EffectHandle raw;

        private LumenHandle(EffectHandle raw) {
            this.raw = raw;
        }

        @Override
        public boolean isAlive() {
            try {
                return raw.isAlive();
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public void setPose(Vec3 pos, @Nullable Quaternionf rotation, float scale) {
            if (pos == null) return;
            try {
                float s = Float.isFinite(scale) && scale > 0.01f ? scale : 1.0f;
                if (rotation == null) {
                    raw.setPose(new EffectHandle.Pose(pos, 0f, 0f, 0f, 1f, s));
                } else {
                    raw.setPose(new EffectHandle.Pose(pos, rotation.x, rotation.y, rotation.z, rotation.w, s));
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void setColor(float r, float g, float b, float a) {
            try {
                raw.setColor(r, g, b, a);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void close() {
            try {
                raw.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
