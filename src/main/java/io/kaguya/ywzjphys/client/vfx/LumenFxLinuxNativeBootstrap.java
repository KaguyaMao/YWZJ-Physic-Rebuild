package io.kaguya.ywzjphys.client.vfx;

import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import net.minecraftforge.fml.ModList;
import org.lwjgl.system.Configuration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * LumenFX Linux x64 原生库自动引导器：
 * <p>
 * 上游 {@code lumenfx-forge-1.20.1-0.4.7.jar} 仅内置了 Windows x64 DLL（{@code lumenfx_math.dll} /
 * {@code lumenfx_audio.dll}），在 Linux 客户端进入存档首帧预热 {@code NativeSceneMath -> NativeVectorMath} 时
 * 会因缺少 {@code liblumenfx_math.so} 触发 LWJGL 3.3.1 {@code StringIndexOutOfBoundsException} 崩溃。
 * <p>
 * 本引导器仅在 Linux x86_64/amd64 客户端且已加载 {@code lumenfx} 时自动将本模组随包内置的
 * {@code liblumenfx_math.so} 与 {@code liblumenfx_audio.so} 原子释放到本地缓存目录，并无损追加至
 * LWJGL {@link Configuration#LIBRARY_PATH}（保留既有 OpenGL/GLFW/OpenAL 路径不覆盖），
 * 使官方未改动的 LumenFX 在 Linux 与 Windows 双平台均能满血稳定运行。
 */
public final class LumenFxLinuxNativeBootstrap {
    private static final String[] NATIVE_FILES = {
            "liblumenfx_math.so",
            "liblumenfx_audio.so"
    };
    private static final String RESOURCE_PREFIX = "/linux/x64/lumenfx/";
    private static volatile boolean installed = false;

    private LumenFxLinuxNativeBootstrap() {}

    public static void installIfNeeded() {
        if (installed) return;
        if (!isLinuxX64()) return;
        try {
            if (!ModList.get().isLoaded("lumenfx")) return;
        } catch (Throwable ignored) {
            return;
        }
        synchronized (LumenFxLinuxNativeBootstrap.class) {
            if (installed) return;
            try {
                Path cacheDir = Path.of(System.getProperty("java.io.tmpdir"),
                        "ywzj_physic_rebuild", "lumenfx-linux-x64-0.4.7");
                extractBundledNatives(cacheDir);
                String dirStr = cacheDir.toAbsolutePath().toString();
                String merged = appendPathEntry(Configuration.LIBRARY_PATH.get(), dirStr);
                Configuration.LIBRARY_PATH.set(merged);
                String propMerged = appendPathEntry(System.getProperty("org.lwjgl.librarypath"), dirStr);
                System.setProperty("org.lwjgl.librarypath", propMerged);
                installed = true;
                YwzjPhysicRebuildMod.LOGGER.info(
                        "[YWZJ-Physic-Rebuild] Installed Linux x64 LumenFX native bridge at {} (LWJGL LIBRARY_PATH updated).",
                        dirStr
                );
            } catch (Throwable t) {
                YwzjPhysicRebuildMod.LOGGER.error(
                        "[YWZJ-Physic-Rebuild] Failed to bootstrap Linux x64 LumenFX natives; client may fail if LumenFX loads native math.",
                        t
                );
            }
        }
    }

    public static boolean isLinuxX64() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return os.contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"));
    }

    public static void extractBundledNatives(Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        for (String name : NATIVE_FILES) {
            String resPath = RESOURCE_PREFIX + name;
            try (InputStream in = LumenFxLinuxNativeBootstrap.class.getResourceAsStream(resPath)) {
                if (in == null) {
                    throw new IOException("Missing bundled LumenFX Linux native resource: " + resPath);
                }
                byte[] bytes = in.readAllBytes();
                Path dst = targetDir.resolve(name);
                if (Files.isRegularFile(dst) && Files.size(dst) == bytes.length) {
                    continue;
                }
                Path tmp = targetDir.resolve(name + ".tmp." + ProcessHandle.current().pid());
                Files.write(tmp, bytes);
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        }
    }

    public static String appendPathEntry(String existing, String dir) {
        if (dir == null || dir.isBlank()) return existing == null ? "" : existing;
        if (existing == null || existing.isBlank()) return dir;
        String sep = File.pathSeparator;
        for (String part : existing.split(java.util.regex.Pattern.quote(sep))) {
            if (part.trim().equals(dir)) {
                return existing;
            }
        }
        return existing + sep + dir;
    }
}
