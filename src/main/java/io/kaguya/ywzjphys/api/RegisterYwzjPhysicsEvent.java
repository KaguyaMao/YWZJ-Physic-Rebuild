package io.kaguya.ywzjphys.api;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.eventbus.api.Event;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * 面向所有载具附属模组的通用物理注册事件（参考 SuperbWarfare {@code RegisterVehiclePhysicsEvent} 设计）。
 *
 * 支持 4 种非硬编码接入方式，可自由组合：
 * <ol>
 *   <li><b>命名空间整包数据驱动接入</b>：{@link #optInNamespace(String)} —— 自动接入本模组命名空间下全部启用的物理数据包载具，新增载具零 Java 代码修改；</li>
 *   <li><b>单车按模型接入</b>：{@link #optInVehicle(ResourceLocation, VehiclePhysicsModel)} / {@link #registerVehicle(ResourceLocation, TrackedPhysicsConfig)}；</li>
 *   <li><b>自定义模型解析器</b>：{@link #registerModelResolver(BiFunction)} —— 按载具 ID 与配置动态决定动力学模型；</li>
 *   <li><b>自定义实体准入谓词</b>：{@link #registerAdmissionPredicate(BiPredicate)} —— 按实体状态/配置精细控制接管准入。</li>
 * </ol>
 */
public final class RegisterYwzjPhysicsEvent extends Event {
    private final Set<ResourceLocation> optInVehicles = new LinkedHashSet<>();
    private final Map<ResourceLocation, VehiclePhysicsModel> vehicleModels = new LinkedHashMap<>();
    private final Map<String, VehiclePhysicsModel> optInNamespaces = new LinkedHashMap<>();
    private final Map<ResourceLocation, TrackedPhysicsConfig> fallbackConfigs = new LinkedHashMap<>();
    private final List<BiFunction<ResourceLocation, @Nullable TrackedPhysicsConfig, @Nullable VehiclePhysicsModel>> modelResolvers = new ArrayList<>();
    private final List<BiPredicate<AbstractVehicle, TrackedPhysicsConfig>> admissionPredicates = new ArrayList<>();

    /** 声明整个附属模组命名空间接入数据驱动物理管线（默认按数据包 {@code physics_model} 自动推导，绝不触碰 {@code ywzj_vehicle}）。 */
    public void optInNamespace(String namespace) {
        optInNamespace(namespace, VehiclePhysicsModel.TRACKED);
    }

    /** 声明整个附属模组命名空间接入物理管线，并指定未写明 {@code physics_model} 时的默认模型。 */
    public void optInNamespace(String namespace, VehiclePhysicsModel defaultModel) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(defaultModel, "defaultModel");
        String normalized = namespace.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("namespace must not be blank");
        }
        if ("ywzj_vehicle".equals(normalized)) {
            throw new IllegalArgumentException("Bulk opt-in of base ywzj_vehicle namespace is forbidden to preserve isolation.");
        }
        optInNamespaces.put(normalized, defaultModel);
    }

    /** 显式声明某载具 ID 接入指定物理模型（参数由数据包 JSON 驱动）。 */
    public void optInVehicle(ResourceLocation vehicleId, VehiclePhysicsModel model) {
        Objects.requireNonNull(vehicleId, "vehicleId");
        Objects.requireNonNull(model, "model");
        if (model.isEnabled()) {
            optInVehicles.add(vehicleId);
        } else {
            optInVehicles.remove(vehicleId);
        }
        vehicleModels.put(vehicleId, model);
    }

    /** 显式声明某载具 ID 接入物理（模型由数据包自动推导，默认履带模型）。 */
    public void optInVehicle(ResourceLocation vehicleId) {
        optInVehicle(vehicleId, VehiclePhysicsModel.TRACKED);
    }

    /** 显式声明某载具并提供代码侧兜底默认配置（数据包 JSON 仍拥有最高热重载覆写优先级）。 */
    public void registerVehicle(ResourceLocation vehicleId, TrackedPhysicsConfig fallbackConfig) {
        Objects.requireNonNull(vehicleId, "vehicleId");
        Objects.requireNonNull(fallbackConfig, "fallbackConfig");
        optInVehicle(vehicleId, fallbackConfig.physicsModel());
        fallbackConfigs.put(vehicleId, fallbackConfig);
    }

    /** 显式禁用某载具 ID 的多体物理接管，强制回退至 YWZJ 原版物理。 */
    public void disableVehicle(ResourceLocation vehicleId) {
        optInVehicle(vehicleId, VehiclePhysicsModel.NONE);
    }

    /** 注册自定义物理模型解析器（返回非 null 时生效，按注册顺序优先匹配）。 */
    public void registerModelResolver(
            BiFunction<ResourceLocation, @Nullable TrackedPhysicsConfig, @Nullable VehiclePhysicsModel> resolver
    ) {
        modelResolvers.add(Objects.requireNonNull(resolver, "resolver"));
    }

    /** 注册自定义实体准入谓词（任一谓词返回 false 时跳过物理接管）。 */
    public void registerAdmissionPredicate(BiPredicate<AbstractVehicle, TrackedPhysicsConfig> predicate) {
        admissionPredicates.add(Objects.requireNonNull(predicate, "predicate"));
    }

    /** 兼容旧版 API：显式声明某履带载具 ID 接入 YWZJ-Physic-Rebuild。 */
    public void optInTrackedVehicle(ResourceLocation vehicleId) {
        optInVehicle(vehicleId, VehiclePhysicsModel.TRACKED);
    }

    /** 兼容旧版 API：显式声明履带载具并提供代码侧兜底默认配置。 */
    public void registerTrackedVehicle(ResourceLocation vehicleId, TrackedPhysicsConfig fallbackConfig) {
        registerVehicle(vehicleId, fallbackConfig);
    }

    public Set<ResourceLocation> getOptInVehicles() {
        return Collections.unmodifiableSet(optInVehicles);
    }

    public Map<ResourceLocation, VehiclePhysicsModel> getVehicleModels() {
        return Collections.unmodifiableMap(vehicleModels);
    }

    public Map<String, VehiclePhysicsModel> getOptInNamespaces() {
        return Collections.unmodifiableMap(optInNamespaces);
    }

    public Map<ResourceLocation, TrackedPhysicsConfig> getFallbackConfigs() {
        return Collections.unmodifiableMap(fallbackConfigs);
    }

    public List<BiFunction<ResourceLocation, @Nullable TrackedPhysicsConfig, @Nullable VehiclePhysicsModel>> getModelResolvers() {
        return Collections.unmodifiableList(modelResolvers);
    }

    public List<BiPredicate<AbstractVehicle, TrackedPhysicsConfig>> getAdmissionPredicates() {
        return Collections.unmodifiableList(admissionPredicates);
    }
}
