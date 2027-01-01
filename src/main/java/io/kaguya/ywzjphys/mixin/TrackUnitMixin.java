package io.kaguya.ywzjphys.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import io.kaguya.ywzjphys.client.ContinuousTrackMeshRenderer;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.TrackUnit;

@Mixin(value = TrackUnit.class, remap = false)
public abstract class TrackUnitMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$renderContinuousEnvelopeTrack(
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            int packedLight,
            float partialTick,
            CallbackInfo ci
    ) {
        AbstractVehicle vehicle = ((PartUnit<?>) (Object) this).getVehicle();
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        ContinuousTrackMeshRenderer.INSTANCE.renderTracks(vehicle, poseStack, bufferSource, packedLight, partialTick);
        ci.cancel();
    }
}
