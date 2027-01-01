package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.client.TankHud;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

public record ClientCrewTargetPacket(int id, Vec3 target) {
    public static void encode(ClientCrewTargetPacket packet, FriendlyByteBuf buf) {
        buf.writeVarInt(packet.id);
        buf.writeDouble(packet.target.x);
        buf.writeDouble(packet.target.y);
        buf.writeDouble(packet.target.z);
    }

    public static ClientCrewTargetPacket decode(FriendlyByteBuf buf) {
        return new ClientCrewTargetPacket(buf.readVarInt(), new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble()));
    }

    public static void handle(ClientCrewTargetPacket packet, Supplier<NetworkEvent.Context> ctx) {
        var context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> TankHud.acceptTarget(packet.id, packet.target)));
        context.setPacketHandled(true);
    }
}
