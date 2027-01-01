package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh;

import com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh.capture.MeshGeometryProvider;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.resources.ResourceLocation;

import java.time.Duration;
import java.util.function.BooleanSupplier;

public class StaticMeshBufferSource implements AutoCloseable {
    public StaticMeshBufferSource(ResourceLocation owner, StaticMeshRenderer.BatchOrder order, BooleanSupplier active) {}

    public MeshSubmitResult submit(Object key, MeshGeometryProvider provider, PoseStack poseStack, int packedLight, int packedOverlay) {
        return MeshSubmitResult.UNSUPPORTED;
    }

    public MeshSubmitResult submit(Object key, Object previousKey, MeshGeometryProvider provider, PoseStack poseStack, int packedLight, int packedOverlay, Duration retention) {
        return MeshSubmitResult.UNSUPPORTED;
    }

    public MeshFlushStats flush() {
        return new MeshFlushStats(0, 0, 0, 0, 0);
    }

    public MeshFlushStats endBatch() {
        return new MeshFlushStats(0, 0, 0, 0, 0);
    }

    public void discard() {}

    @Override
    public void close() {}
}
