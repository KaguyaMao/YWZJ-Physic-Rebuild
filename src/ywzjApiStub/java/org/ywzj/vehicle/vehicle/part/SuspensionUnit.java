package org.ywzj.vehicle.vehicle.part;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;

public class SuspensionUnit<T> extends PartUnit<T> {
    public void simulate() {}
    public void tick() {}
    public float getCompression() { return 0f; }
    public boolean isGrounded() { return false; }
    public boolean rendersBone() { return true; }
    public void render(PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, float partialTick) {}
}
