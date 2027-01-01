package io.kaguya.ywzjphys.mixin;

import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

/**
 * 1:1 复刻 SBW ClientPacketListenerMixin：
 * 补齐 {@code PacketUtils.ensureRunningOnSameThread} 线程安全切回，拦截 MC 原版
 * {@code ClientboundTeleportEntityPacket} 对受管载具的强制 {@code absMoveTo} 拉回。
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Shadow private ClientLevel level;

    @Inject(method = "handleTeleportEntity", at = @At("HEAD"), cancellable = true)
    private void ywzjphys$suppressVanillaVehicleTeleport(ClientboundTeleportEntityPacket packet, CallbackInfo ci) {
        PacketUtils.ensureRunningOnSameThread(packet, (ClientPacketListener) (Object) this, Minecraft.getInstance());
        if (this.level == null) return;
        Entity entity = this.level.getEntity(packet.getId());
        if (!(entity instanceof AbstractVehicle vehicle) || !YwzjPhysicsRegistry.isManaged(vehicle)) {
            return;
        }
        VehicleRenderSnapshot snap = ClientTrackedStateStore.INSTANCE.sampleFrame(vehicle.getId());
        if (snap == null) {
            return;
        }
        double px = packet.getX();
        double py = packet.getY();
        double pz = packet.getZ();
        Vec3d cur = snap.getPosition();
        double dx = px - cur.getX();
        double dy = py - cur.getY();
        double dz = pz - cur.getZ();
        if (dx * dx + dy * dy + dz * dz < 256.0) {
            vehicle.syncPacketPositionCodec(px, py, pz);
            ci.cancel();
        }
    }
}
