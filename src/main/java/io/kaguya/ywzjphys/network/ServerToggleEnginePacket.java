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
 * 客户端请求切换当前受管履带载具引擎启停状态（支持键盘与手柄 D-Pad ↓，走 Squad 状态机延迟点火/熄火）。
 */
public final class ServerToggleEnginePacket {
    public final int vehicleEntityId;

    public ServerToggleEnginePacket(int vehicleEntityId) {
        this.vehicleEntityId = vehicleEntityId;
    }

    public static void encode(ServerToggleEnginePacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.vehicleEntityId);
    }

    public static ServerToggleEnginePacket decode(FriendlyByteBuf buf) {
        return new ServerToggleEnginePacket(buf.readVarInt());
    }

    public static void handle(ServerToggleEnginePacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player == null) return;
            if (!(player.getVehicle() instanceof TrackedVehicle tracked)) return;
            if (tracked.getId() != msg.vehicleEntityId || !YwzjPhysicsRegistry.isManaged(tracked)) return;
            TrackedVehicleController ctrl = ServerPhysicsWorldManager.INSTANCE.getOrCreateController(tracked);
            if (ctrl != null) {
                ctrl.requestToggleEngine();
            }
        });
        ctx.setPacketHandled(true);
    }
}
