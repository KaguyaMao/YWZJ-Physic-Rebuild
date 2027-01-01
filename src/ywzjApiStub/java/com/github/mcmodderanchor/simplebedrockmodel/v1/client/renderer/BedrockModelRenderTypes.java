package com.github.mcmodderanchor.simplebedrockmodel.v1.client.renderer;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;

public abstract class BedrockModelRenderTypes {
    public static RenderType polyMeshCutout(ResourceLocation location) {
        return RenderType.entityCutoutNoCull(location);
    }
}
