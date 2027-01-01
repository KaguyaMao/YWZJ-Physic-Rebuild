package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 通用载具毁伤、精准断点断履、殉爆飞塔、非殉爆阵亡、引擎受损与开炮扬尘的紧凑 S2C 事件通道。
 * 完全数据驱动且零车型硬编码，客户端统一路由至 LumenFX（优先）或原版粒子降级后端，
 * 并同步触发物理断履链条（BrokenTrackChainSimulator）与殉爆飞塔动力学（FlyingTurretSimulator）。
 */
public final class ClientVehicleVfxEventPacket {
    public enum EventType {
        PENETRATION_SPARKS(0),
        RICOCHET_SPARKS(1),
        TRACK_BREAK(2),
        TRACK_REPAIR(3),
        AMMO_COOK_OFF_START(4),
        AMMO_DETONATION_TOSS(5),
        HULL_KILL_NON_COOKOFF(6),
        ENGINE_DAMAGE_BURST(7),
        MUZZLE_BLAST_DUST(8),
        MG_MUZZLE_FLASH(9),
        SMOKE_LAUNCHER_POP(10),
        NON_PENETRATION_SPARKS(11),
        ERA_DETONATION_BLAST(12),
        EXIT_SPALL_BURST(13);

        public final byte id;

        EventType(int id) {
            this.id = (byte) id;
        }

        public static EventType byId(byte id) {
            for (EventType t : values()) {
                if (t.id == id) return t;
            }
            return PENETRATION_SPARKS;
        }
    }

    public final int entityId;
    public final EventType eventType;
    public final double posX, posY, posZ;
    public final float dirX, dirY, dirZ;
    public final float intensity;
    /** 附加浮点参数：TRACK_BREAK 时表示准确断点弧长 breakArcS(m)；MUZZLE_BLAST_DUST 时表示炮口口径 mm。 */
    public final float extraFloat;
    /** 附加整型参数：TRACK_BREAK/REPAIR 时 0=左履带/1=右履带；MUZZLE_BLAST_DUST 时低 2 位为弹种码(0=APFSDS,1=HE/HEAT/HESH)；AMMO_DETONATION 时为随机种子。 */
    public final int extraInt;

    public ClientVehicleVfxEventPacket(
            int entityId,
            EventType eventType,
            double posX, double posY, double posZ,
            float dirX, float dirY, float dirZ,
            float intensity,
            float extraFloat,
            int extraInt
    ) {
        this.entityId = entityId;
        this.eventType = eventType != null ? eventType : EventType.PENETRATION_SPARKS;
        this.posX = posX;
        this.posY = posY;
        this.posZ = posZ;
        this.dirX = Float.isFinite(dirX) ? dirX : 0f;
        this.dirY = Float.isFinite(dirY) ? dirY : 1f;
        this.dirZ = Float.isFinite(dirZ) ? dirZ : 0f;
        this.intensity = Float.isFinite(intensity) ? Math.max(0.05f, Math.min(10f, intensity)) : 1.0f;
        this.extraFloat = Float.isFinite(extraFloat) ? extraFloat : 0f;
        this.extraInt = extraInt;
    }

    public static void encode(ClientVehicleVfxEventPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeByte(msg.eventType.id);
        buf.writeDouble(msg.posX);
        buf.writeDouble(msg.posY);
        buf.writeDouble(msg.posZ);
        buf.writeFloat(msg.dirX);
        buf.writeFloat(msg.dirY);
        buf.writeFloat(msg.dirZ);
        buf.writeFloat(msg.intensity);
        buf.writeFloat(msg.extraFloat);
        buf.writeInt(msg.extraInt);
    }

    public static ClientVehicleVfxEventPacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readVarInt();
        EventType type = EventType.byId(buf.readByte());
        double px = buf.readDouble();
        double py = buf.readDouble();
        double pz = buf.readDouble();
        float dx = buf.readFloat();
        float dy = buf.readFloat();
        float dz = buf.readFloat();
        float intensity = buf.readFloat();
        float extraFloat = buf.readFloat();
        int extraInt = buf.readInt();
        return new ClientVehicleVfxEventPacket(entityId, type, px, py, pz, dx, dy, dz, intensity, extraFloat, extraInt);
    }

    public static void handle(ClientVehicleVfxEventPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                VehicleVfxClientDispatcher.handlePacket(msg)
        ));
        ctx.setPacketHandled(true);
    }
}
