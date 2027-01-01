package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh;

import com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh.capture.MeshGeometryProvider;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.resources.ResourceLocation;

import java.time.Duration;
import java.util.function.BooleanSupplier;

public class StaticMeshRenderer {
    public enum BatchOrder {
        SUBMISSION,
        MATERIAL
    }

    public static StaticMeshBufferSource openBatch(ResourceLocation owner, BatchOrder order, BooleanSupplier active) {
        return new StaticMeshBufferSource(owner, order, active);
    }

    public static StaticMeshBufferSource openBatch(ResourceLocation owner, BatchOrder order) {
        return new StaticMeshBufferSource(owner, order, () -> true);
    }

    public static boolean supportsInstanceAttributes(int packedLight, int packedOverlay) {
        return false;
    }

    public static void invalidateOwner(ResourceLocation owner) {}

    public static boolean isOwnerEnabled(ResourceLocation owner) {
        return false;
    }

    public static MeshDrawResult tryDraw(ResourceLocation owner, Object key, MeshGeometryProvider provider, PoseStack poseStack, int packedLight, int packedOverlay) {
        return MeshDrawResult.UNSUPPORTED;
    }

    public static MeshDrawResult tryDraw(ResourceLocation owner, Object key, Object previousKey, MeshGeometryProvider provider, PoseStack poseStack, int packedLight, int packedOverlay, Duration retention) {
        return MeshDrawResult.UNSUPPORTED;
    }
}
