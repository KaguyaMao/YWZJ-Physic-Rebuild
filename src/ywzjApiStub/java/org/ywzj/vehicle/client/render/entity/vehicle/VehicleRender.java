package org.ywzj.vehicle.client.render.entity.vehicle;

import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.resources.ResourceLocation;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public class VehicleRender<T extends AbstractVehicle> extends EntityRenderer<T> {
    public VehicleRender(EntityRendererProvider.Context ctx) { super(ctx); }
    @Override
    public void render(T vehicle, float entityYaw, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight) {}
    public static void renderHitbox(AbstractVehicle vehicle, PoseStack poseStack, MultiBufferSource bufferSource) {}
    public static void applyVehicleRotation(AbstractVehicle vehicle, float partialTick, PoseStack poseStack) {}
    public static void applyAnimationPose(AbstractVehicle vehicle, float partialTick, BakedModelInstance modelInstance, boolean isCabinView) {}
    @Override
    public ResourceLocation getTextureLocation(T entity) { return null; }
}
