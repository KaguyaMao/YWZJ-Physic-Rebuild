package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.ServerPhysicsWorldManager;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.util.function.Supplier;

/**
 * 客户端请求切换当前受管履带载具的物理双轴火炮稳定器开关状态（默认快捷键 G）。
 */
public final class ServerToggleStabilizerPacket {
    public final int vehicleEntityId;

    public ServerToggleStabilizerPacket(int vehicleEntityId) {
        this.vehicleEntityId = vehicleEntityId;
    }

    public static void encode(ServerToggleStabilizerPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.vehicleEntityId);
    }

    public static ServerToggleStabilizerPacket decode(FriendlyByteBuf buf) {
        return new ServerToggleStabilizerPacket(buf.readVarInt());
    }

    public static void handle(ServerToggleStabilizerPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player == null) return;
            if (!(player.getVehicle() instanceof TrackedVehicle tracked)) return;
            if (tracked.getId() != msg.vehicleEntityId || !YwzjPhysicsRegistry.isManaged(tracked)) return;
            TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getOrCreateController(tracked);
            if (ctrl != null) {
                ctrl.requestToggleStabilizer();
            }
        });
        ctx.setPacketHandled(true);
    }
}
