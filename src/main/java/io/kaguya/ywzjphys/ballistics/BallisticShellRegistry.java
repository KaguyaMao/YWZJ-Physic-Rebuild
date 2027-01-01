package io.kaguya.ywzjphys.ballistics;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 通用数据驱动弹药外弹道与穿深配置注册表（零车型/武器硬编码）。
 * <p>
 * 扫描全部数据包目录 {@code data/<namespace>/ywzj_physic_rebuild/ballistics/*.json}，
 * 支持单文件声明多弹种对象（{@code { "shells": { "es_vehicle:m256_120mm_apfsds": { ... } } }}）
 * 或单弹种文件（{@code { "weapon_id": "...", ... }}）。
 */
public final class BallisticShellRegistry {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final String DATA_FOLDER = "ywzj_physic_rebuild/ballistics";

    private static final Map<String, BallisticShellSpec> SPECS = new ConcurrentHashMap<>();

    private BallisticShellRegistry() {}

    public static void clear() {
        SPECS.clear();
    }

    public static void register(BallisticShellSpec spec) {
        if (spec != null && spec.weaponId() != null && !spec.weaponId().isBlank()) {
            SPECS.put(spec.weaponId(), spec);
        }
    }

    public static Optional<BallisticShellSpec> get(@Nullable ResourceLocation weaponId) {
        return weaponId == null ? Optional.empty() : Optional.ofNullable(SPECS.get(weaponId.toString()));
    }

    public static Optional<BallisticShellSpec> get(@Nullable String weaponId) {
        return weaponId == null ? Optional.empty() : Optional.ofNullable(SPECS.get(weaponId));
    }

    public static Map<String, BallisticShellSpec> all() {
        return Collections.unmodifiableMap(SPECS);
    }

    /** 从运行期 Minecraft {@link ResourceManager} 热重载所有数据包的弹药外弹道与穿深配置。 */
    public static int reload(ResourceManager resourceManager) {
        SPECS.clear();
        if (resourceManager == null) return 0;
        Map<ResourceLocation, Resource> found = resourceManager.listResources(
                DATA_FOLDER, rl -> rl.getPath().endsWith(".json")
        );
        int loaded = 0;
        for (Map.Entry<ResourceLocation, Resource> entry : found.entrySet()) {
            try (Reader reader = new InputStreamReader(entry.getValue().open(), StandardCharsets.UTF_8)) {
                loaded += parseIntoRegistry(entry.getKey().toString(), reader);
            } catch (Exception e) {
                LOGGER.error("[Ballistics] Failed to load ballistic shell spec {}: {}", entry.getKey(), e.getMessage());
            }
        }
        LOGGER.info("[Ballistics] Loaded {} realistic BallisticsFramework shell specs from datapacks.", loaded);
        return loaded;
    }

    /** 离线目录加载器（供 JUnit 单元测试与标定工具直接验证数据包弹药配置）。 */
    public static int loadFromDirectory(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return 0;
        int loaded = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".json")) continue;
                try (Reader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                    loaded += parseIntoRegistry(p.toString(), r);
                } catch (Exception e) {
                    LOGGER.error("[Ballistics] Failed to parse {}: {}", p, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.error("[Ballistics] Failed to scan {}: {}", dir, e.getMessage());
        }
        return loaded;
    }

    private static int parseIntoRegistry(String sourceName, Reader reader) {
        JsonElement rootEl = JsonParser.parseReader(reader);
        if (!rootEl.isJsonObject()) return 0;
        JsonObject root = rootEl.getAsJsonObject();
        int count = 0;
        if (root.has("shells") && root.get("shells").isJsonObject()) {
            JsonObject shells = root.getAsJsonObject("shells");
            for (Map.Entry<String, JsonElement> kv : shells.entrySet()) {
                if (kv.getValue().isJsonObject()) {
                    register(BallisticShellSpec.fromJson(kv.getKey(), kv.getValue().getAsJsonObject()));
                    count++;
                }
            }
        } else if (root.has("weapon_id") && root.get("weapon_id").isJsonPrimitive()) {
            String wid = root.get("weapon_id").getAsString();
            register(BallisticShellSpec.fromJson(wid, root));
            count++;
        } else {
            LOGGER.warn("[Ballistics] Ignoring unrecognized shell JSON layout in {}", sourceName);
        }
        return count;
    }
}
