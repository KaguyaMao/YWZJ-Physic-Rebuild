package org.ywzj.vehicle.vehicle.part;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public class PartUnit<T> {
    protected AbstractVehicle vehicle;
    protected String id;
    protected String renderBoneName;
    public String getId() { return id; }
    public net.minecraft.network.chat.Component getName() { return net.minecraft.network.chat.Component.empty(); }
    public String getRenderBoneName() { return renderBoneName; }
    public AbstractVehicle getVehicle() { return vehicle; }
    public boolean isDetached() { return false; }
    public boolean isDestroyed() { return false; }
    public net.minecraft.world.entity.LivingEntity getOwner() { return null; }
    public Vec3 getSeatOffset() { return Vec3.ZERO; }
    public Vec3 getOwnerViewOffset() { return null; }
    public void render(PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, float partialTick) {}
}
