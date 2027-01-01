package io.kaguya.ywzjphys.armor;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 通用数据驱动 3D 装甲与内部部件模型注册表（零车型硬编码）。
 * <p>
 * 扫描全部数据包目录 {@code data/<namespace>/ywzj_physic_rebuild/armor_models/}：
 * <ul>
 *   <li>{@code armor_index.json}：可选的载具 ID → 模型键名映射表（供同构迷彩变体共享同一份精确几何）；</li>
 *   <li>{@code <key>.armor.json} + {@code <key>.armor_meta.json}：Blockbench MCP 导出的 3D 装甲几何与语义材质表。</li>
 * </ul>
 */
public final class VehicleArmorRegistry {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final String DATA_FOLDER = "ywzj_physic_rebuild/armor_models";

    private static final Map<String, VehicleArmorModel> MODELS_BY_KEY = new ConcurrentHashMap<>();
    private static final Map<String, String> VEHICLE_TO_KEY = new ConcurrentHashMap<>();
    private static final Set<String> CLIENT_FALLBACK_NAMESPACES = ConcurrentHashMap.newKeySet();

    private VehicleArmorRegistry() {}

    public static void clear() {
        MODELS_BY_KEY.clear();
        VEHICLE_TO_KEY.clear();
        CLIENT_FALLBACK_NAMESPACES.clear();
    }

    public static Optional<VehicleArmorModel> getForVehicle(@Nullable ResourceLocation vehicleId) {
        if (vehicleId == null) return Optional.empty();
        return getForVehicle(vehicleId.toString());
    }

    /**
     * 客户端调试视图专用查询：优先读取服务端/数据包热重载缓存；若在联机独立客户端尚未触发服务端数据包加载，
     * 则自动按通用命名空间路径 {@code data/<ns>/ywzj_physic_rebuild/armor_models/} 从 Mod ClassLoader 惰性加载并缓存（零车型硬编码）。
     */
    public static Optional<VehicleArmorModel> getOrLoadForVehicleClient(@Nullable ResourceLocation vehicleId) {
        if (vehicleId == null) return Optional.empty();
        Optional<VehicleArmorModel> existing = getForVehicle(vehicleId);
        if (existing.isPresent()) return existing;
        String ns = vehicleId.getNamespace();
        if (ns != null && !ns.isBlank() && CLIENT_FALLBACK_NAMESPACES.add(ns)) {
            loadNamespaceFromClasspath(ns, vehicleId.getPath());
        } else if (vehicleId.getPath() != null && !vehicleId.getPath().isBlank()) {
            // 同一命名空间下若有未列于 armor_index.json 的新载具，也支持直接按 key 尝试补载一次
            tryLoadSingleKeyFromClasspath(ns, vehicleId.getPath());
        }
        return getForVehicle(vehicleId);
    }

    private static void loadNamespaceFromClasspath(String namespace, @Nullable String hintPath) {
        String base = "data/" + namespace + "/" + DATA_FOLDER + "/";
        Set<String> keysToLoad = new HashSet<>();
        if (hintPath != null && !hintPath.isBlank()) {
            keysToLoad.add(hintPath);
        }
        JsonObject indexObj = readJsonFromClasspath(base + "armor_index.json");
        if (indexObj != null) {
            for (Map.Entry<String, JsonElement> kv : indexObj.entrySet()) {
                if (kv.getValue().isJsonPrimitive()) {
                    String k = kv.getValue().getAsString();
                    VEHICLE_TO_KEY.putIfAbsent(kv.getKey(), k);
                    keysToLoad.add(k);
                }
            }
        }
        int loaded = 0;
        for (String key : keysToLoad) {
            if (tryLoadSingleKeyFromClasspath(namespace, key)) {
                loaded++;
            }
        }
        if (loaded > 0) {
            LOGGER.info("[ArmorModel] Client fallback loaded {} 3D armor models for namespace '{}'.", loaded, namespace);
        }
    }

    private static boolean tryLoadSingleKeyFromClasspath(String namespace, String key) {
        if (key == null || key.isBlank() || MODELS_BY_KEY.containsKey(key)) return false;
        String base = "data/" + namespace + "/" + DATA_FOLDER + "/";
        JsonObject geo = readJsonFromClasspath(base + key + ".armor.json");
        if (geo == null) return false;
        JsonObject meta = readJsonFromClasspath(base + key + ".armor_meta.json");
        if (meta == null) meta = new JsonObject();
        try {
            VehicleArmorModel model = VehicleArmorModel.parse(key, geo, meta);
            MODELS_BY_KEY.put(key, model);
            if (meta.has("vehicle_id") && meta.get("vehicle_id").isJsonPrimitive()) {
                VEHICLE_TO_KEY.putIfAbsent(meta.get("vehicle_id").getAsString(), key);
            }
            return true;
        } catch (Exception ex) {
            LOGGER.error("[ArmorModel] Client fallback failed to parse '{}': {}", key, ex.getMessage());
            return false;
        }
    }

    @Nullable
    private static JsonObject readJsonFromClasspath(String resourcePath) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        InputStream in = cl != null ? cl.getResourceAsStream(resourcePath) : null;
        if (in == null) {
            in = VehicleArmorRegistry.class.getClassLoader().getResourceAsStream(resourcePath);
        }
        if (in == null) return null;
        try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            JsonElement el = JsonParser.parseReader(r);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception ex) {
            LOGGER.debug("[ArmorModel] Failed reading classpath {}: {}", resourcePath, ex.getMessage());
            return null;
        }
    }

    public static Optional<VehicleArmorModel> getForVehicle(@Nullable String vehicleId) {
        if (vehicleId == null || vehicleId.isBlank()) return Optional.empty();
        String mappedKey = VEHICLE_TO_KEY.get(vehicleId);
        if (mappedKey != null) {
            VehicleArmorModel m = MODELS_BY_KEY.get(mappedKey);
            if (m != null) return Optional.of(m);
        }
        // 自动退回按路径末段名查找（例如 es_vehicle:m1a2 -> m1a2）
        int colon = vehicleId.indexOf(':');
        String shortName = colon >= 0 ? vehicleId.substring(colon + 1) : vehicleId;
        VehicleArmorModel direct = MODELS_BY_KEY.get(shortName);
        return Optional.ofNullable(direct);
    }

    public static Map<String, VehicleArmorModel> allModels() {
        return Collections.unmodifiableMap(MODELS_BY_KEY);
    }

    public static Map<String, String> allVariantMappings() {
        return Collections.unmodifiableMap(VEHICLE_TO_KEY);
    }

    /** 运行期从 Minecraft {@link ResourceManager} 热重载全部 3D 装甲与部件模型。 */
    public static int reload(ResourceManager rm) {
        clear();
        if (rm == null) return 0;
        Map<ResourceLocation, Resource> files = rm.listResources(DATA_FOLDER, rl -> rl.getPath().endsWith(".json"));
        Map<String, JsonObject> geos = new HashMap<>();
        Map<String, JsonObject> metas = new HashMap<>();

        for (Map.Entry<ResourceLocation, Resource> e : files.entrySet()) {
            String path = e.getKey().getPath();
            String fileName = path.substring(path.lastIndexOf('/') + 1);
            try (Reader r = new InputStreamReader(e.getValue().open(), StandardCharsets.UTF_8)) {
                JsonObject obj = JsonParser.parseReader(r).getAsJsonObject();
                if ("armor_index.json".equals(fileName)) {
                    for (Map.Entry<String, JsonElement> kv : obj.entrySet()) {
                        if (kv.getValue().isJsonPrimitive()) {
                            VEHICLE_TO_KEY.put(kv.getKey(), kv.getValue().getAsString());
                        }
                    }
                } else if (fileName.endsWith(".armor.json")) {
                    String key = fileName.substring(0, fileName.length() - ".armor.json".length());
                    geos.put(key, obj);
                } else if (fileName.endsWith(".armor_meta.json")) {
                    String key = fileName.substring(0, fileName.length() - ".armor_meta.json".length());
                    metas.put(key, obj);
                }
            } catch (Exception ex) {
                LOGGER.error("[ArmorModel] Failed to parse {}: {}", e.getKey(), ex.getMessage());
            }
        }
        return assembleModels(geos, metas);
    }

    /** 离线目录加载器（供 JUnit 单元测试直接验证数据包全部 Blockbench 装甲模型）。 */
    public static int loadFromDirectory(Path dir) {
        clear();
        if (dir == null || !Files.isDirectory(dir)) return 0;
        Map<String, JsonObject> geos = new HashMap<>();
        Map<String, JsonObject> metas = new HashMap<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p)) continue;
                String fileName = p.getFileName().toString();
                if (!fileName.endsWith(".json")) continue;
                try (Reader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                    JsonObject obj = JsonParser.parseReader(r).getAsJsonObject();
                    if ("armor_index.json".equals(fileName)) {
                        for (Map.Entry<String, JsonElement> kv : obj.entrySet()) {
                            if (kv.getValue().isJsonPrimitive()) {
                                VEHICLE_TO_KEY.put(kv.getKey(), kv.getValue().getAsString());
                            }
                        }
                    } else if (fileName.endsWith(".armor.json")) {
                        geos.put(fileName.substring(0, fileName.length() - ".armor.json".length()), obj);
                    } else if (fileName.endsWith(".armor_meta.json")) {
                        metas.put(fileName.substring(0, fileName.length() - ".armor_meta.json".length()), obj);
                    }
                } catch (Exception ex) {
                    LOGGER.error("[ArmorModel] Failed to read {}: {}", p, ex.getMessage());
                }
            }
        } catch (Exception ex) {
            LOGGER.error("[ArmorModel] Failed to scan {}: {}", dir, ex.getMessage());
        }
        return assembleModels(geos, metas);
    }

    private static int assembleModels(Map<String, JsonObject> geos, Map<String, JsonObject> metas) {
        int count = 0;
        for (Map.Entry<String, JsonObject> e : geos.entrySet()) {
            String key = e.getKey();
            JsonObject meta = metas.getOrDefault(key, new JsonObject());
            try {
                VehicleArmorModel model = VehicleArmorModel.parse(key, e.getValue(), meta);
                MODELS_BY_KEY.put(key, model);
                if (meta.has("vehicle_id") && meta.get("vehicle_id").isJsonPrimitive()) {
                    VEHICLE_TO_KEY.putIfAbsent(meta.get("vehicle_id").getAsString(), key);
                }
                count++;
            } catch (Exception ex) {
                LOGGER.error("[ArmorModel] Failed to build 3D armor model '{}': {}", key, ex.getMessage());
            }
        }
        LOGGER.info("[ArmorModel] Loaded {} Blockbench 3D armor/module models ({} vehicle variant mappings).",
                count, VEHICLE_TO_KEY.size());
        return count;
    }
}
