package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.runtime.PhysicsDebugService;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 客户端按下 F6 或手柄物理调试映射键时发往服务端的切换请求。
 */
public final class TogglePhysicsDebugPacket {
    public static final TogglePhysicsDebugPacket INSTANCE = new TogglePhysicsDebugPacket();

    public TogglePhysicsDebugPacket() {}

    public static void encode(TogglePhysicsDebugPacket msg, FriendlyByteBuf buf) {
        // 无载荷
    }

    public static TogglePhysicsDebugPacket decode(FriendlyByteBuf buf) {
        return INSTANCE;
    }

    public static void handle(TogglePhysicsDebugPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> {
            ServerPlayer sender = ctx.getSender();
            if (sender != null) {
                PhysicsDebugService.INSTANCE.toggle(sender);
            }
        });
        ctx.setPacketHandled(true);
    }
}
