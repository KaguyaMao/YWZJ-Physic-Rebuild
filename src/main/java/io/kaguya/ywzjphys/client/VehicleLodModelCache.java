package io.kaguya.ywzjphys.client;

import com.github.mcmodderanchor.simplebedrockmodel.v1.common.resource.pojo.BedrockModelPOJO;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.baked.BakedBedrockModel;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BoneState;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.ywzj.vehicle.client.resource.ClientAssetsManager;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用多级 LOD 模型烘焙缓存与刚体分区索引器（对标 SBW {@code VehicleLODModelReloadListener}，零车型硬编码）。
 *
 * 自动将任意基岩模型路径 {@code <ns>:entity/<name>} 映射到：
 * <ul>
 *   <li>LOD1：{@code <ns>:entity_lod/<name>.lod1}（36–80 m，3 动骨：base / turret / cannon，面数 -75%）</li>
 *   <li>LOD2：{@code <ns>:entity_lod/<name>.lod2}（&gt; 80 m，2 动骨：base / turret，面数 -88%）</li>
 * </ul>
 * 同时对任意 {@link BakedBedrockModel}（含 LOD0 / LOD1 / LOD2）一次性预解析出车体、炮塔、主炮 3 个刚体分区的
 * 根骨索引与逆绑定矩阵，使 100+ 辆同型载具可 100% 共享同 2–3 份常驻显存 GPU VBO！
 */
public final class VehicleLodModelCache {
    public static final VehicleLodModelCache INSTANCE = new VehicleLodModelCache();

    public static final class PartitionedModel {
        public final BakedBedrockModel bakedModel;
        /** 专用于离线 VBO 捕获与每帧 2–3 根骨快速求全局矩阵的轻量共享实例（仅在渲染主线程使用）。 */
        public final BakedModelInstance scratchInstance;
        public final int turretBoneIndex;
        public final int cannonBoneIndex;
        public final @Nullable Matrix4f invTurretBind;
        public final @Nullable Matrix4f invCannonBind;
        public final boolean hasTurretPartition;
        public final boolean hasCannonPartition;

        PartitionedModel(BakedBedrockModel bakedModel, @Nullable String preferredTurretBone, @Nullable String preferredCannonBone) {
            this.bakedModel = bakedModel;
            this.scratchInstance = bakedModel.createInstance();
            this.scratchInstance.resetPose();

            int tIdx = resolveBoneIndex(scratchInstance, preferredTurretBone, "turret", "turretRot");
            int cIdx = resolveBoneIndex(scratchInstance, preferredCannonBone, "cannon", "barrel");
            // 防止炮管骨未挂在炮塔骨下方或与炮塔同骨
            if (cIdx == tIdx) {
                cIdx = -1;
            }
            this.turretBoneIndex = tIdx;
            this.cannonBoneIndex = cIdx;
            this.hasTurretPartition = tIdx >= 0;
            this.hasCannonPartition = cIdx >= 0;

            if (tIdx >= 0) {
                Matrix4f g = new Matrix4f(scratchInstance.getGlobalTransform(tIdx));
                this.invTurretBind = g.invert();
            } else {
                this.invTurretBind = null;
            }
            if (cIdx >= 0) {
                Matrix4f g = new Matrix4f(scratchInstance.getGlobalTransform(cIdx));
                this.invCannonBind = g.invert();
            } else {
                this.invCannonBind = null;
            }
        }

        private static int resolveBoneIndex(BakedModelInstance inst, @Nullable String preferred, String... fallbacks) {
            if (preferred != null && !preferred.isEmpty()) {
                int idx = inst.getIndex(preferred);
                if (idx >= 0) return idx;
            }
            for (String name : fallbacks) {
                int idx = inst.getIndex(name);
                if (idx >= 0) return idx;
            }
            return -1;
        }

        /** 将共享实例恢复到全部可见的干净绑定姿态。 */
        public void resetAllVisible() {
            scratchInstance.resetPose();
            BoneState[] bones = scratchInstance.getBoneIndexes();
            if (bones != null) {
                for (BoneState b : bones) {
                    if (b != null) b.visible = true;
                }
            }
        }
    }

    private final Map<ResourceLocation, Optional<PartitionedModel>> lodCache = new ConcurrentHashMap<>();
    private final Map<BakedBedrockModel, PartitionedModel> lod0PartitionCache = new ConcurrentHashMap<>();

    private VehicleLodModelCache() {}

    /**
     * 规范化推导多级 LOD 资源路径（纯函数，可直接单测验证）：
     * {@code es_vehicle:entity/ztz99a} + level 1 -> {@code es_vehicle:entity_lod/ztz99a.lod1}
     */
    public static ResourceLocation deriveLodModelId(ResourceLocation baseModelPath, int lodLevel) {
        String path = baseModelPath.getPath();
        String fileName = path;
        int slash = path.lastIndexOf('/');
        if (slash >= 0) {
            fileName = path.substring(slash + 1);
        }
        if (fileName.endsWith(".json")) {
            fileName = fileName.substring(0, fileName.length() - 5);
        }
        return new ResourceLocation(baseModelPath.getNamespace(), "entity_lod/" + fileName + ".lod" + lodLevel);
    }

    /** 获取 LOD1 或 LOD2 烘焙分区模型（懒烘焙并缓存；不存在则返回 null）。 */
    @Nullable
    public PartitionedModel getLodModel(ResourceLocation baseModelPath, int lodLevel) {
        if (baseModelPath == null || (lodLevel != 1 && lodLevel != 2)) {
            return null;
        }
        ResourceLocation lodId = deriveLodModelId(baseModelPath, lodLevel);
        Optional<PartitionedModel> cached = lodCache.get(lodId);
        if (cached != null) {
            return cached.orElse(null);
        }
        try {
            Optional<BedrockModelPOJO> pojoOpt = ClientAssetsManager.INSTANCE.getModel(lodId);
            if (pojoOpt.isEmpty()) {
                lodCache.put(lodId, Optional.empty());
                return null;
            }
            BakedBedrockModel baked = BakedBedrockModel.bake(pojoOpt.get());
            if (baked == null) {
                lodCache.put(lodId, Optional.empty());
                return null;
            }
            PartitionedModel pm = new PartitionedModel(baked, "turret", lodLevel == 1 ? "cannon" : null);
            lodCache.put(lodId, Optional.of(pm));
            return pm;
        } catch (Throwable ex) {
            YwzjPhysicRebuildMod.LOGGER.warn("[YWZJ-Physic-Rebuild] Failed to bake LOD{} model {}: {}",
                    lodLevel, lodId, ex.getMessage());
            lodCache.put(lodId, Optional.empty());
            return null;
        }
    }

    /** 为原生 LOD0 烘焙模型构建刚体分区索引（车体 / 炮塔 / 主炮）。 */
    @Nullable
    public PartitionedModel getOrWrapLod0(
            BakedBedrockModel bakedLod0,
            @Nullable String preferredTurretBone,
            @Nullable String preferredCannonBone
    ) {
        if (bakedLod0 == null) return null;
        return lod0PartitionCache.computeIfAbsent(
                bakedLod0,
                m -> new PartitionedModel(m, preferredTurretBone, preferredCannonBone)
        );
    }

    public void clearAll() {
        lodCache.clear();
        lod0PartitionCache.clear();
    }
}
