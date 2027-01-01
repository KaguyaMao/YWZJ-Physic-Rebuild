package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;

/**
 * 20 Hz 紧凑状态同步 + F6 物理与地形调试通道。
 */
public final class YwzjPhysNetwork {
    private static final String PROTOCOL = "4";
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(YwzjPhysicRebuildMod.MOD_ID, "main"),
            () -> PROTOCOL,
            PROTOCOL::equals,
            PROTOCOL::equals
    );

    private static boolean registered = false;

    private YwzjPhysNetwork() {}

    public static void register() {
        if (registered) return;
        registered = true;
        CHANNEL.registerMessage(
                0,
                ClientTrackedStatePacket.class,
                ClientTrackedStatePacket::encode,
                ClientTrackedStatePacket::decode,
                ClientTrackedStatePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                1,
                TogglePhysicsDebugPacket.class,
                TogglePhysicsDebugPacket::encode,
                TogglePhysicsDebugPacket::decode,
                TogglePhysicsDebugPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                2,
                DebugTerrainMeshPacket.class,
                DebugTerrainMeshPacket::encode,
                DebugTerrainMeshPacket::decode,
                DebugTerrainMeshPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                3,
                DebugVehicleBodiesPacket.class,
                DebugVehicleBodiesPacket::encode,
                DebugVehicleBodiesPacket::decode,
                DebugVehicleBodiesPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                4,
                ServerToggleEnginePacket.class,
                ServerToggleEnginePacket::encode,
                ServerToggleEnginePacket::decode,
                ServerToggleEnginePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                5,
                ServerCommanderDesignatePacket.class,
                ServerCommanderDesignatePacket::encode,
                ServerCommanderDesignatePacket::decode,
                ServerCommanderDesignatePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(6, ClientCrewAmmoPacket.class, ClientCrewAmmoPacket::encode,
                ClientCrewAmmoPacket::decode, ClientCrewAmmoPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(7, ClientCrewTargetPacket.class, ClientCrewTargetPacket::encode,
                ClientCrewTargetPacket::decode, ClientCrewTargetPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(8, ClientVehicleVfxEventPacket.class, ClientVehicleVfxEventPacket::encode,
                ClientVehicleVfxEventPacket::decode, ClientVehicleVfxEventPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(9, ServerToggleStabilizerPacket.class, ServerToggleStabilizerPacket::encode,
                ServerToggleStabilizerPacket::decode, ServerToggleStabilizerPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(10, ClientBrokenTrackPosePacket.class, ClientBrokenTrackPosePacket::encode,
                ClientBrokenTrackPosePacket::decode, ClientBrokenTrackPosePacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    public static void sendToTracking(Entity entity, Object packet) {
        if (!registered) return;
        CHANNEL.send(PacketDistributor.TRACKING_ENTITY.with(() -> entity), packet);
    }

    public static void sendToPlayer(ServerPlayer player, Object packet) {
        if (!registered) return;
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
    }

    public static void sendToServer(Object packet) {
        if (!registered) return;
        CHANNEL.sendToServer(packet);
    }
}
