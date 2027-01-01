package io.kaguya.ywzjphys.registry;

import io.kaguya.ywzjphys.api.RegisterYwzjPhysicsEvent;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.api.VehiclePhysicsModel;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * 通用、可扩展且严格隔离的载具物理注册与模型解析中心（参考 SuperbWarfare {@code VehiclePhysicsRegistry} 设计）。
 *
 * 解析优先级：
 * <ol>
 *   <li>通过 {@link RegisterYwzjPhysicsEvent#disableVehicle} 显式禁用（{@link VehiclePhysicsModel#NONE}）的载具直接拦截；</li>
 *   <li>数据包 {@code data/<ns>/ywzj_physic_rebuild/vehicles/*.json} 中的 {@code enabled} 与 {@code physics_model}（最高热重载优先级）；</li>
 *   <li>附属模组注册的自定义 {@code ModelResolver}；</li>
 *   <li>编程式单车注册（{@code optInVehicle}/{@code registerVehicle}）或命名空间数据驱动接管（{@code optInNamespace}）；</li>
 *   <li>自定义实体准入谓词（{@code AdmissionPredicate}）及对应物理模型对实体类型的支持度校验。</li>
 * </ol>
 * 严格隔离底线：任何未显式接入的 {@code ywzj_vehicle:*} 原版载具默认 100% 保持原版行为。
 */
public final class YwzjPhysicsRegistry {
    private static final Set<ResourceLocation> PROGRAMMATIC_OPT_IN = ConcurrentHashMap.newKeySet();
    private static final Map<ResourceLocation, VehiclePhysicsModel> PROGRAMMATIC_MODELS = new ConcurrentHashMap<>();
    private static final Map<String, VehiclePhysicsModel> OPT_IN_NAMESPACES = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, TrackedPhysicsConfig> FALLBACK_CONFIGS = new ConcurrentHashMap<>();
    private static final List<BiFunction<ResourceLocation, @Nullable TrackedPhysicsConfig, @Nullable VehiclePhysicsModel>> MODEL_RESOLVERS =
            new CopyOnWriteArrayList<>();
    private static final List<BiPredicate<AbstractVehicle, TrackedPhysicsConfig>> ADMISSION_PREDICATES =
            new CopyOnWriteArrayList<>();
    private static volatile Map<ResourceLocation, TrackedPhysicsConfig> DATAPACK_CONFIGS = Map.of();

    private YwzjPhysicsRegistry() {}

    public static void applyProgrammaticRegistrations(RegisterYwzjPhysicsEvent event) {
        PROGRAMMATIC_OPT_IN.clear();
        PROGRAMMATIC_OPT_IN.addAll(event.getOptInVehicles());
        PROGRAMMATIC_MODELS.clear();
        PROGRAMMATIC_MODELS.putAll(event.getVehicleModels());
        OPT_IN_NAMESPACES.clear();
        OPT_IN_NAMESPACES.putAll(event.getOptInNamespaces());
        FALLBACK_CONFIGS.clear();
        FALLBACK_CONFIGS.putAll(event.getFallbackConfigs());
        MODEL_RESOLVERS.clear();
        MODEL_RESOLVERS.addAll(event.getModelResolvers());
        ADMISSION_PREDICATES.clear();
        ADMISSION_PREDICATES.addAll(event.getAdmissionPredicates());
    }

    public static void updateDatapackConfigs(Map<ResourceLocation, TrackedPhysicsConfig> configs) {
        DATAPACK_CONFIGS = Map.copyOf(configs);
    }

    public static int programmaticOptInCount() {
        return PROGRAMMATIC_OPT_IN.size();
    }

    public static int optInNamespaceCount() {
        return OPT_IN_NAMESPACES.size();
    }

    public static boolean isNamespaceOptedIn(@Nullable String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return false;
        }
        VehiclePhysicsModel model = OPT_IN_NAMESPACES.get(namespace.toLowerCase(Locale.ROOT));
        return model != null && model.isEnabled();
    }

    /** 查询指定载具 ID 当前生效的物理配置（数据包优先于代码兜底配置；被禁用时返回 empty）。 */
    public static Optional<TrackedPhysicsConfig> getConfig(@Nullable ResourceLocation vehicleId) {
        if (vehicleId == null) {
            return Optional.empty();
        }
        if (PROGRAMMATIC_MODELS.get(vehicleId) == VehiclePhysicsModel.NONE) {
            return Optional.empty();
        }
        TrackedPhysicsConfig dp = DATAPACK_CONFIGS.get(vehicleId);
        if (dp != null) {
            return dp.isEnabled() ? Optional.of(dp) : Optional.empty();
        }
        TrackedPhysicsConfig fb = FALLBACK_CONFIGS.get(vehicleId);
        if (fb != null && fb.isEnabled()) {
            return Optional.of(fb);
        }
        return Optional.empty();
    }

    /** 解析指定载具 ID 最终生效的物理动力学模型（不存在有效物理配置或被禁用时返回 {@link VehiclePhysicsModel#NONE}）。 */
    public static VehiclePhysicsModel resolveModel(@Nullable ResourceLocation id) {
        if (id == null) {
            return VehiclePhysicsModel.NONE;
        }
        VehiclePhysicsModel explicitModel = PROGRAMMATIC_MODELS.get(id);
        if (explicitModel == VehiclePhysicsModel.NONE) {
            return VehiclePhysicsModel.NONE;
        }

        TrackedPhysicsConfig cfg = DATAPACK_CONFIGS.get(id);
        if (cfg != null) {
            if (!cfg.isEnabled()) {
                return VehiclePhysicsModel.NONE;
            }
            for (var resolver : MODEL_RESOLVERS) {
                VehiclePhysicsModel resolved = resolver.apply(id, cfg);
                if (resolved != null) {
                    return resolved;
                }
            }
            if (cfg.physicsModel().isEnabled()) {
                return cfg.physicsModel();
            }
            if (explicitModel != null) {
                return explicitModel;
            }
            VehiclePhysicsModel nsModel = OPT_IN_NAMESPACES.get(id.getNamespace());
            return nsModel != null ? nsModel : VehiclePhysicsModel.NONE;
        }

        TrackedPhysicsConfig fallback = FALLBACK_CONFIGS.get(id);
        if (fallback != null && fallback.isEnabled()) {
            boolean opted = PROGRAMMATIC_OPT_IN.contains(id) || isNamespaceOptedIn(id.getNamespace());
            if (!opted) {
                return VehiclePhysicsModel.NONE;
            }
            for (var resolver : MODEL_RESOLVERS) {
                VehiclePhysicsModel resolved = resolver.apply(id, fallback);
                if (resolved != null) {
                    return resolved;
                }
            }
            return fallback.physicsModel().isEnabled()
                    ? fallback.physicsModel()
                    : (explicitModel != null ? explicitModel : VehiclePhysicsModel.TRACKED);
        }
        return VehiclePhysicsModel.NONE;
    }

    /** 按载具 ID 判断是否启用多体物理接管（纯无状态门禁，便于服务端/客户端与单元测试调用）。 */
    public static boolean isManagedId(@Nullable ResourceLocation id) {
        return resolveModel(id).isEnabled();
    }

    /** 返回当前所有已启用物理接管的载具 ID 快照。 */
    public static Set<ResourceLocation> getManagedIds() {
        Set<ResourceLocation> out = new LinkedHashSet<>();
        for (ResourceLocation id : DATAPACK_CONFIGS.keySet()) {
            if (isManagedId(id)) {
                out.add(id);
            }
        }
        for (ResourceLocation id : FALLBACK_CONFIGS.keySet()) {
            if (isManagedId(id)) {
                out.add(id);
            }
        }
        return Collections.unmodifiableSet(out);
    }

    /** 按命名空间筛选所有已启用物理接管的载具 ID。 */
    public static Set<ResourceLocation> getManagedIds(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return Set.of();
        }
        Set<ResourceLocation> out = new LinkedHashSet<>();
        for (ResourceLocation id : getManagedIds()) {
            if (namespace.equals(id.getNamespace())) {
                out.add(id);
            }
        }
        return Collections.unmodifiableSet(out);
    }

    /** 解析指定载具实体最终应采用的物理动力学模型（含实体兼容性与准入谓词校验）。 */
    public static VehiclePhysicsModel resolveModel(@Nullable AbstractVehicle vehicle) {
        if (vehicle == null) {
            return VehiclePhysicsModel.NONE;
        }
        ResourceLocation id = vehicle.getVehicleId();
        VehiclePhysicsModel model = resolveModel(id);
        if (!model.supportsEntity(vehicle)) {
            return VehiclePhysicsModel.NONE;
        }
        if (!ADMISSION_PREDICATES.isEmpty()) {
            TrackedPhysicsConfig cfg = getConfig(id).orElse(null);
            if (cfg == null) {
                return VehiclePhysicsModel.NONE;
            }
            for (var predicate : ADMISSION_PREDICATES) {
                if (!predicate.test(vehicle, cfg)) {
                    return VehiclePhysicsModel.NONE;
                }
            }
        }
        return model;
    }

    /** 核心隔离门禁：所有 Mixin 与运行期事件的首行守卫。 */
    public static boolean isManaged(@Nullable AbstractVehicle vehicle) {
        return resolveModel(vehicle).isEnabled();
    }
}
