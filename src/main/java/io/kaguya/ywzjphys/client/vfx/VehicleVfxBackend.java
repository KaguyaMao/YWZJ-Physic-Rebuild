package io.kaguya.ywzjphys.client.vfx;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;

/**
 * 通用载具毁伤与战场特效渲染后端抽象（零车型硬编码、软依赖 LumenFX）。
 * 当客户端安装了 LumenFX (0.4.7+) 时优先走 {@link LumenVfxBackend} 渲染原生 GPU 像素风 VFX；
 * 未安装或资源缺失时自动无感降级到 {@link VanillaFallbackVfxBackend}。
 */
public interface VehicleVfxBackend {
    interface Handle extends AutoCloseable {
        boolean isAlive();
        void setPose(Vec3 pos, @Nullable Quaternionf rotation, float scale);
        void setColor(float r, float g, float b, float a);
        @Override
        void close();
    }

    boolean isLumenFxActive();

    @Nullable
    Handle spawn(
            ClientLevel level,
            ResourceLocation effectId,
            Vec3 pos,
            @Nullable Quaternionf rotation,
            float scale,
            float r, float g, float b, float a,
            boolean looping
    );

    final class Holder {
        private static volatile VehicleVfxBackend instance;

        public static VehicleVfxBackend get() {
            VehicleVfxBackend cur = instance;
            if (cur != null) return cur;
            synchronized (Holder.class) {
                if (instance == null) {
                    VanillaFallbackVfxBackend fallback = new VanillaFallbackVfxBackend();
                    if (isLumenFxLoadedSafe()) {
                        try {
                            instance = new LumenVfxBackend(fallback);
                        } catch (Throwable t) {
                            instance = fallback;
                        }
                    } else {
                        instance = fallback;
                    }
                }
                return instance;
            }
        }

        private static boolean isLumenFxLoadedSafe() {
            try {
                return ModList.get() != null && ModList.get().isLoaded("lumenfx");
            } catch (Throwable ignored) {
                return false;
            }
        }
    }
}
