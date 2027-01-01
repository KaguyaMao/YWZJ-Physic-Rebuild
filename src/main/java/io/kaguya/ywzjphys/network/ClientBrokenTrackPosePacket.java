package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 服务端真实 Rapier 物理体断履链位姿同步包（20 Hz，仅在断履且刚体运动时发送，静止休眠 0 带宽）。
 * 携带全部物理履带段的世界坐标与局部外法向，直接驱动客户端 3D 履带蒙皮与 F6 真实碰撞盒绘制。
 */
public final class ClientBrokenTrackPosePacket {
    public static final int MAX_SEGMENTS = 32;

    public final int entityId;
    public final boolean leftSide;
    public final boolean active;
    public final float breakArcS;
    public final float freezeTravelM;
    public final float segHalfWidthM;
    public final float segHalfThickM;
    public final float segHalfLenM;
    public final float[] posX;
    public final float[] posY;
    public final float[] posZ;
    public final float[] normX;
    public final float[] normY;
    public final float[] normZ;

    public ClientBrokenTrackPosePacket(
            int entityId,
            boolean leftSide,
            boolean active,
            float breakArcS,
            float freezeTravelM,
            float segHalfWidthM,
            float segHalfThickM,
            float segHalfLenM,
            float[] posX,
            float[] posY,
            float[] posZ,
            float[] normX,
            float[] normY,
            float[] normZ
    ) {
        this.entityId = entityId;
        this.leftSide = leftSide;
        this.active = active;
        this.breakArcS = breakArcS;
        this.freezeTravelM = freezeTravelM;
        this.segHalfWidthM = segHalfWidthM;
        this.segHalfThickM = segHalfThickM;
        this.segHalfLenM = segHalfLenM;
        this.posX = posX != null ? posX : new float[0];
        this.posY = posY != null ? posY : new float[0];
        this.posZ = posZ != null ? posZ : new float[0];
        this.normX = normX != null ? normX : new float[0];
        this.normY = normY != null ? normY : new float[0];
        this.normZ = normZ != null ? normZ : new float[0];
    }

    public static ClientBrokenTrackPosePacket cleared(int entityId, boolean leftSide) {
        return new ClientBrokenTrackPosePacket(
                entityId, leftSide, false, 0f, 0f, 0f, 0f, 0f,
                new float[0], new float[0], new float[0],
                new float[0], new float[0], new float[0]
        );
    }

    public static void encode(ClientBrokenTrackPosePacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.leftSide);
        buf.writeBoolean(msg.active);
        if (!msg.active) return;
        buf.writeFloat(msg.breakArcS);
        buf.writeFloat(msg.freezeTravelM);
        buf.writeFloat(msg.segHalfWidthM);
        buf.writeFloat(msg.segHalfThickM);
        buf.writeFloat(msg.segHalfLenM);
        int n = Math.min(msg.posX.length, MAX_SEGMENTS);
        buf.writeVarInt(n);
        for (int i = 0; i < n; i++) {
            buf.writeFloat(msg.posX[i]);
            buf.writeFloat(msg.posY[i]);
            buf.writeFloat(msg.posZ[i]);
            buf.writeFloat(msg.normX[i]);
            buf.writeFloat(msg.normY[i]);
            buf.writeFloat(msg.normZ[i]);
        }
    }

    public static ClientBrokenTrackPosePacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readVarInt();
        boolean leftSide = buf.readBoolean();
        boolean active = buf.readBoolean();
        if (!active) {
            return cleared(entityId, leftSide);
        }
        float breakArcS = buf.readFloat();
        float freezeTravelM = buf.readFloat();
        float hw = buf.readFloat();
        float ht = buf.readFloat();
        float hl = buf.readFloat();
        int n = Math.max(0, Math.min(buf.readVarInt(), MAX_SEGMENTS));
        float[] px = new float[n];
        float[] py = new float[n];
        float[] pz = new float[n];
        float[] nx = new float[n];
        float[] ny = new float[n];
        float[] nz = new float[n];
        for (int i = 0; i < n; i++) {
            px[i] = buf.readFloat();
            py[i] = buf.readFloat();
            pz[i] = buf.readFloat();
            nx[i] = buf.readFloat();
            ny[i] = buf.readFloat();
            nz[i] = buf.readFloat();
        }
        return new ClientBrokenTrackPosePacket(entityId, leftSide, true, breakArcS, freezeTravelM, hw, ht, hl, px, py, pz, nx, ny, nz);
    }

    public static void handle(ClientBrokenTrackPosePacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                ctx.enqueueWork(() -> VehicleVfxClientDispatcher.handleBrokenTrackPose(msg))
        );
        ctx.setPacketHandled(true);
    }
}
