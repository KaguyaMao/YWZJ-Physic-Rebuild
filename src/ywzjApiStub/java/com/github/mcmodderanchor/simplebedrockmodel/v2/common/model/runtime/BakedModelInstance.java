package com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime;

import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.baked.BakedBedrockModel;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

public class BakedModelInstance extends BoneTreeInstance {
    public BakedBedrockModel baseModel() {
        return null;
    }

    public int getIndex(String name) {
        return -1;
    }

    public void renderToBuffer(
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            RenderType cubeRenderType,
            RenderType polyMeshRenderType,
            int packedLight,
            int packedOverlay
    ) {}

    public void renderSingleBone(
            PoseStack poseStack,
            int boneIndex,
            MultiBufferSource bufferSource,
            RenderType cubeRenderType,
            RenderType polyMeshRenderType,
            int packedLight,
            int packedOverlay,
            float r, float g, float b, float a,
            boolean skipInvisible
    ) {}
}
