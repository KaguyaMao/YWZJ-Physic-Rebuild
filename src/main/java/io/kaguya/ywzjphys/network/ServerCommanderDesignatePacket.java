package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

import java.util.function.Supplier;

/**
 * Squad 车长电摇位（CITV）Hunter-Killer 猎歼目标指示包：
 * 车长按下 {@code Space}（或手柄 {@code A}）将主炮塔立即平滑转向车长当前电摇观瞄的目标方位与俯仰。
 */
public final class ServerCommanderDesignatePacket {
    public final int vehicleEntityId;
    public final double targetX;
    public final double targetY;
    public final double targetZ;

    public ServerCommanderDesignatePacket(int vehicleEntityId, double targetX, double targetY, double targetZ) {
        this.vehicleEntityId = vehicleEntityId;
        this.targetX = targetX;
        this.targetY = targetY;
        this.targetZ = targetZ;
    }

    public static void encode(ServerCommanderDesignatePacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.vehicleEntityId);
        buf.writeDouble(msg.targetX);
        buf.writeDouble(msg.targetY);
        buf.writeDouble(msg.targetZ);
    }

    public static ServerCommanderDesignatePacket decode(FriendlyByteBuf buf) {
        return new ServerCommanderDesignatePacket(
                buf.readVarInt(),
                buf.readDouble(),
                buf.readDouble(),
                buf.readDouble()
        );
    }

    public static void handle(ServerCommanderDesignatePacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player == null) return;
            if (!(player.getVehicle() instanceof TrackedVehicle tracked)) return;
            if (tracked.getId() != msg.vehicleEntityId || !YwzjPhysicsRegistry.isManaged(tracked)) return;
            if (!Double.isFinite(msg.targetX) || !Double.isFinite(msg.targetY) || !Double.isFinite(msg.targetZ)) return;

            // 仅车长位（commander）可执行猎歼目标指示
            PartUnit<?> seatPart = tracked.getOwnOperatorUnit(player);
            if (seatPart == null || !"commander".equals(seatPart.getId())) return;

            Vec3 targetWorld = new Vec3(msg.targetX, msg.targetY, msg.targetZ);
            if (!ClientCrewAmmoPacket.supports(tracked) || tracked.distanceToSqr(targetWorld) > 1056.0 * 1056.0) return;
            if (!(tracked.getPartUnit("turret").orElse(null) instanceof WeaponUnit turret)) return;
            turret.rotByAim = true;
            turret.aim(targetWorld);
            var marker = new ClientCrewTargetPacket(tracked.getId(), targetWorld);
            for (var rider : tracked.getPassengers()) {
                if (rider instanceof ServerPlayer crew) YwzjPhysNetwork.sendToPlayer(crew, marker);
            }
        });
        ctx.setPacketHandled(true);
    }
}
