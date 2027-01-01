package io.kaguya.ywzjphys.registry;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据包热重载监听器：扫描全命名空间 {@code data/<ns>/ywzj_physic_rebuild/vehicles/*.json}。
 */
public final class TrackedPhysicsDataManager extends SimpleJsonResourceReloadListener {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final TrackedPhysicsDataManager INSTANCE = new TrackedPhysicsDataManager();

    private TrackedPhysicsDataManager() {
        super(GSON, "ywzj_physic_rebuild/vehicles");
    }

    @Override
    protected void apply(Map<ResourceLocation, JsonElement> objects, ResourceManager resourceManager, ProfilerFiller profiler) {
        Map<ResourceLocation, TrackedPhysicsConfig> loaded = new LinkedHashMap<>();
        for (Map.Entry<ResourceLocation, JsonElement> entry : objects.entrySet()) {
            ResourceLocation fileId = entry.getKey();
            JsonElement element = entry.getValue();
            if (!element.isJsonObject()) continue;
            try {
                JsonObject obj = element.getAsJsonObject();
                TrackedPhysicsConfig cfg = TrackedPhysicsConfig.fromJson(fileId, obj);
                loaded.put(cfg.vehicleId(), cfg);
            } catch (Exception ex) {
                YwzjPhysicRebuildMod.LOGGER.error(
                        "[YWZJ-Physic-Rebuild] Failed to parse tracked physics config {}: {}", fileId, ex.getMessage(), ex);
            }
        }
        YwzjPhysicsRegistry.updateDatapackConfigs(loaded);
        YwzjPhysicRebuildMod.LOGGER.info("[YWZJ-Physic-Rebuild] Reloaded {} tracked vehicle physics configs.", loaded.size());
    }
}
