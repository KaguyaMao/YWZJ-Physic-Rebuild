package io.kaguya.ywzjphys.api;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.forgespi.language.IModFileInfo;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 面向所有基于 YWZJ Vehicle + YWZJ-Physic-Rebuild 附属模组的通用零硬编码载具注册与创造栏助手。
 *
 * 附属模组只需将载具 JSON 放入 {@code data/<modid>/vehicles/*.json} 与
 * {@code data/<modid>/ywzj_physic_rebuild/vehicles/*.json}，并通过本工具：
 * <ul>
 *   <li>在 {@link RegisterYwzjPhysicsEvent} 中调用 {@link #registerNamespacePhysics} 接入整包物理；</li>
 *   <li>使用 {@link #createCreativeTab} 自动扫描并展示该命名空间下的全部载具召唤物品。</li>
 * </ul>
 * 后续新增任意载具均无需修改 Java 注册代码。
 */
public final class YwzjAddonVehicleRegistry {
    public static final ResourceLocation YWZJ_VEHICLE_SPAWN_ITEM_ID =
            new ResourceLocation("ywzj_vehicle", "vehicle_spawn_item");
    public static final String TAG_VEHICLE_ID = "YwzjVehicleId";

    private YwzjAddonVehicleRegistry() {}

    /** 一行代码将整个附属模组命名空间接入数据驱动物理管线（默认按数据包 {@code physics_model} 自动路由）。 */
    public static void registerNamespacePhysics(RegisterYwzjPhysicsEvent event, String namespace) {
        Objects.requireNonNull(event, "event");
        event.optInNamespace(namespace);
    }

    /** 将整个附属模组命名空间接入物理管线，并指定未显式声明 {@code physics_model} 时的默认模型。 */
    public static void registerNamespacePhysics(
            RegisterYwzjPhysicsEvent event,
            String namespace,
            VehiclePhysicsModel defaultModel
    ) {
        Objects.requireNonNull(event, "event");
        event.optInNamespace(namespace, defaultModel);
    }

    /** 通用创建指定载具 ID 对应的 YWZJ 召唤物品栈（附标准 NBT 与本地化名称）。 */
    public static ItemStack createSpawnStack(@Nullable ResourceLocation vehicleId) {
        if (vehicleId == null) {
            return new ItemStack(Items.MINECART);
        }
        Item spawnItem = ForgeRegistries.ITEMS.getValue(YWZJ_VEHICLE_SPAWN_ITEM_ID);
        if (spawnItem == null || spawnItem == Items.AIR) {
            return new ItemStack(Items.MINECART);
        }
        ItemStack stack = new ItemStack(spawnItem);
        CompoundTag tag = stack.getOrCreateTag();
        tag.putString(TAG_VEHICLE_ID, vehicleId.toString());
        stack.setHoverName(Component.translatable(vehicleId.getNamespace() + "." + vehicleId.getPath()));
        stack.setTag(tag);
        return stack;
    }

    /**
     * 通用构建附属模组载具创造栏标签页：
     * 自动动态发现命名空间下的全部载具（支持数据包热新增），无需在 Java 中枚举具体载具常量。
     *
     * @param namespace            附属模组命名空间（如 {@code "es_vehicle"}）
     * @param title                创造栏标题组件
     * @param preferredIconVehicle 可选首选图标载具 ID；为空时自动选取按字母排序发现到的首辆载具
     */
    public static CreativeModeTab createCreativeTab(
            String namespace,
            Component title,
            @Nullable ResourceLocation preferredIconVehicle
    ) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(title, "title");
        return CreativeModeTab.builder()
                .title(title)
                .icon(() -> {
                    if (preferredIconVehicle != null) {
                        return createSpawnStack(preferredIconVehicle);
                    }
                    Set<ResourceLocation> discovered = discoverNamespaceVehicles(namespace);
                    ResourceLocation first = discovered.isEmpty() ? null : discovered.iterator().next();
                    return createSpawnStack(first);
                })
                .displayItems((params, output) -> {
                    for (ResourceLocation vehicleId : discoverNamespaceVehicles(namespace)) {
                        ItemStack stack = createSpawnStack(vehicleId);
                        if (!stack.isEmpty()) {
                            output.accept(stack);
                        }
                    }
                })
                .build();
    }

    /**
     * 自动发现指定命名空间下的全部载具 ID（按字典序稳定去重）：
     * 1) YWZJ {@code CommonAssetsManager.vehicleDataManager()} 已加载的运行期数据；
     * 2) {@link YwzjPhysicsRegistry} 已加载的物理配置；
     * 3) Forge {@link ModList} 中该模组 JAR 内置的 {@code data/<namespace>/vehicles/*.json} 清单。
     */
    public static Set<ResourceLocation> discoverNamespaceVehicles(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return Set.of();
        }
        Set<ResourceLocation> found = new LinkedHashSet<>();

        // 1. 优先读取 YWZJ 权威载具数据管理器（包含全部用户外挂数据包载具）
        try {
            Class<?> assetsClass = Class.forName("org.ywzj.vehicle.custom.CommonAssetsManager");
            Method managerMethod = assetsClass.getMethod("vehicleDataManager");
            Object manager = managerMethod.invoke(null);
            if (manager != null) {
                Method dataMethod = manager.getClass().getMethod("getVehicleData");
                Object mapObj = dataMethod.invoke(manager);
                if (mapObj instanceof Map<?, ?> map) {
                    map.keySet().stream()
                            .filter(ResourceLocation.class::isInstance)
                            .map(ResourceLocation.class::cast)
                            .filter(id -> namespace.equals(id.getNamespace()))
                            .sorted(Comparator.comparing(ResourceLocation::toString))
                            .forEach(found::add);
                }
            }
        } catch (Throwable ignored) {
            // 运行于脱离 YWZJ 的单元测试或早期初始化阶段时自动走下方回退扫描
        }

        // 2. 补充物理注册中心已接管的同命名空间载具
        YwzjPhysicsRegistry.getManagedIds(namespace).stream()
                .sorted(Comparator.comparing(ResourceLocation::toString))
                .forEach(found::add);

        // 3. 若上述运行期管理器尚未就绪（如客户端创造栏图标初始化阶段），直接扫描模组内置数据包目录
        if (found.isEmpty()) {
            discoverBundledVehicleIds(namespace).stream()
                    .sorted(Comparator.comparing(ResourceLocation::toString))
                    .forEach(found::add);
        }

        return found;
    }

    /** 扫描指定模组 JAR 内 {@code data/<namespace>/vehicles/*.json} 文件清单（纯数据发现，零硬编码）。 */
    public static Set<ResourceLocation> discoverBundledVehicleIds(String namespace) {
        Set<ResourceLocation> out = new LinkedHashSet<>();
        try {
            ModList modList = ModList.get();
            if (modList == null) {
                return out;
            }
            IModFileInfo fileInfo = modList.getModFileById(namespace);
            if (fileInfo == null || fileInfo.getFile() == null) {
                return out;
            }
            Path vehiclesRoot = fileInfo.getFile().findResource("data", namespace, "vehicles");
            if (vehiclesRoot == null || !Files.isDirectory(vehiclesRoot)) {
                return out;
            }
            try (Stream<Path> stream = Files.walk(vehiclesRoot)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .forEach(file -> {
                            String rel = vehiclesRoot.relativize(file).toString().replace('\\', '/');
                            if (rel.endsWith(".json")) {
                                String path = rel.substring(0, rel.length() - ".json".length());
                                ResourceLocation rl = ResourceLocation.tryBuild(namespace, path);
                                if (rl != null) {
                                    out.add(rl);
                                }
                            }
                        });
            }
        } catch (Throwable ignored) {
            // 扫描失败时返回空集，由调用方安全处理
        }
        return out;
    }
}
