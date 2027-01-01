package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.client.F6PhysicsDebugRenderer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 服务端 Rapier 物理世界实时刚体位姿快照（S2C，仅用于 F6 调试线框渲染）。
 * OBB 打包格式（10 floats）：px, py, pz, qx, qy, qz, qw, hx, hy, hz；
 * 负重轮/诱导轮/主动轮圆柱打包格式（每轮 10 floats）：px, py, pz, qx, qy, qz, qw, radius, halfWidth, groundedFlag。
 */
public final class DebugVehicleBodiesPacket {
    public static final int FLOATS_PER_WHEEL_CYLINDER = 10;
    private static final int MAX_WHEEL_FLOATS = 64 * FLOATS_PER_WHEEL_CYLINDER;

    public final int entityId;
    public final boolean clear;
    public final float[] hullObb;
    public final float[] turretObb;
    public final float[] barrelObb;
    public final float[] wheelCylinders;

    public DebugVehicleBodiesPacket(
            int entityId,
            boolean clear,
            float[] hullObb,
            float[] turretObb,
            float[] barrelObb,
            float[] wheelCylinders
    ) {
        this.entityId = entityId;
        this.clear = clear;
        this.hullObb = hullObb != null ? hullObb : new float[0];
        this.turretObb = turretObb != null ? turretObb : new float[0];
        this.barrelObb = barrelObb != null ? barrelObb : new float[0];
        this.wheelCylinders = wheelCylinders != null ? wheelCylinders : new float[0];
    }

    public static DebugVehicleBodiesPacket clear(int entityId) {
        return new DebugVehicleBodiesPacket(entityId, true, new float[0], new float[0], new float[0], new float[0]);
    }

    public static void encode(DebugVehicleBodiesPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.clear);
        if (msg.clear) return;
        writeFloatArray(buf, msg.hullObb);
        writeFloatArray(buf, msg.turretObb);
        writeFloatArray(buf, msg.barrelObb);
        writeFloatArray(buf, msg.wheelCylinders);
    }

    public static DebugVehicleBodiesPacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readVarInt();
        boolean clear = buf.readBoolean();
        if (clear) {
            return clear(entityId);
        }
        float[] hull = readFloatArray(buf, 10);
        float[] turret = readFloatArray(buf, 10);
        float[] barrel = readFloatArray(buf, 10);
        float[] wheels = readFloatArray(buf, MAX_WHEEL_FLOATS);
        return new DebugVehicleBodiesPacket(entityId, false, hull, turret, barrel, wheels);
    }

    private static void writeFloatArray(FriendlyByteBuf buf, float[] arr) {
        buf.writeVarInt(arr.length);
        for (float v : arr) {
            buf.writeFloat(v);
        }
    }

    private static float[] readFloatArray(FriendlyByteBuf buf, int maxLen) {
        int len = Math.max(0, Math.min(buf.readVarInt(), maxLen));
        float[] out = new float[len];
        for (int i = 0; i < len; i++) {
            out[i] = buf.readFloat();
        }
        return out;
    }

    public static void handle(DebugVehicleBodiesPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(
                Dist.CLIENT,
                () -> () -> F6PhysicsDebugRenderer.acceptVehicleBodies(msg)
        ));
        ctx.setPacketHandled(true);
    }
}
