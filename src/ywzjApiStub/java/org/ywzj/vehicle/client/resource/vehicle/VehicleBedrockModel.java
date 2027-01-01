package org.ywzj.vehicle.client.resource.vehicle;

import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.baked.BakedBedrockModel;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.resources.ResourceLocation;

public class VehicleBedrockModel {
    public boolean hasBakedModel() { return false; }
    public BakedBedrockModel getBakedModel() { return null; }
    public BakedModelInstance createBakedInstance() { return null; }
    public BakedModelInstance getDefaultModelInstance() { return null; }
    public void renderToBuffer(BakedModelInstance instance, PoseStack poseStack, MultiBufferSource bufferSource, ResourceLocation texture, int packedLight) {}
}
