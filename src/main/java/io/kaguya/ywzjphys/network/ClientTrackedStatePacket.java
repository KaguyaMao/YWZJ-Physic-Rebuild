package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.runtime.VehicleEngineState;
import io.kaguya.ywzjphys.runtime.VehicleModuleHealth;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 20 Hz 紧凑履带车多体状态 + Squad 引擎/模块化血量/观瞄遥测快照包（1:1 对齐 SBW Netty 即时打标无锁入队）：
 * 传递底盘位姿（f64 坐标 + 单位四元数）、速度、炮塔方向/高低角、车长电摇方位/俯仰角、
 * 左右履带线速度/累积位移、各负重轮实时垂向位移、轮地触地位掩码、真实地形凸棱世界坐标、
 * 真物理多体炮管后缩行程以及 Squad 引擎状态机与 5 模块血量状态。
 */
public final class ClientTrackedStatePacket {
    public static final int MAX_CREST_FLOATS = 24; // 最多 8 个 3D 凸棱点（x, y, z）

    public final int entityId;
    public final long serverTick;
    public final double posX, posY, posZ;
    public final float qx, qy, qz, qw;
    public final float velX, velY, velZ;
    public final float turretYawRad;
    public final float barrelPitchRad;
    public final float leftTrackTravelM;
    public final float rightTrackTravelM;
    public final float leftTrackSpeedMps;
    public final float rightTrackSpeedMps;
    public final int wheelGroundedMask;
    public final float[] wheelOffsetsM;
    public final float[] leftWorldCrests;
    public final float[] rightWorldCrests;
    public final float barrelRecoilM;

    // Squad 引擎状态机 + 挡位 + 模块化血量 + 车长电摇角遥测
    public final byte engineState;
    public final float engineStartProgress;
    public final float rpmNormalized;
    public final byte currentGear;
    public final float hullHp;
    public final float hullMaxHp;
    public final byte enginePct;
    public final byte leftTrackPct;
    public final byte rightTrackPct;
    public final byte turretPct;
    public final byte ammoRackPct;
    public final byte statusFlags;
    public final float commanderYawRad;
    public final float commanderPitchRad;

    public ClientTrackedStatePacket(
            int entityId, long serverTick,
            double posX, double posY, double posZ,
            float qx, float qy, float qz, float qw,
            float velX, float velY, float velZ,
            float turretYawRad, float barrelPitchRad,
            float leftTrackTravelM, float rightTrackTravelM,
            float leftTrackSpeedMps, float rightTrackSpeedMps,
            int wheelGroundedMask,
            float[] wheelOffsetsM,
            float[] leftWorldCrests,
            float[] rightWorldCrests
    ) {
        this(entityId, serverTick, posX, posY, posZ, qx, qy, qz, qw,
                velX, velY, velZ, turretYawRad, barrelPitchRad,
                leftTrackTravelM, rightTrackTravelM, leftTrackSpeedMps, rightTrackSpeedMps,
                wheelGroundedMask, wheelOffsetsM, leftWorldCrests, rightWorldCrests, 0f);
    }

    public ClientTrackedStatePacket(
            int entityId, long serverTick,
            double posX, double posY, double posZ,
            float qx, float qy, float qz, float qw,
            float velX, float velY, float velZ,
            float turretYawRad, float barrelPitchRad,
            float leftTrackTravelM, float rightTrackTravelM,
            float leftTrackSpeedMps, float rightTrackSpeedMps,
            int wheelGroundedMask,
            float[] wheelOffsetsM,
            float[] leftWorldCrests,
            float[] rightWorldCrests,
            float barrelRecoilM
    ) {
        this(entityId, serverTick, posX, posY, posZ, qx, qy, qz, qw,
                velX, velY, velZ, turretYawRad, barrelPitchRad,
                leftTrackTravelM, rightTrackTravelM, leftTrackSpeedMps, rightTrackSpeedMps,
                wheelGroundedMask, wheelOffsetsM, leftWorldCrests, rightWorldCrests, barrelRecoilM,
                VehicleEngineState.STATE_RUNNING, 1.0f, 0.25f, (byte) 0,
                VehicleModuleHealth.DEFAULT_HULL_MAX_HP, VehicleModuleHealth.DEFAULT_HULL_MAX_HP,
                (byte) 100, (byte) 100, (byte) 100, (byte) 100, (byte) 100,
                (byte) 32, 0f, 0f);
    }

    public ClientTrackedStatePacket(
            int entityId, long serverTick,
            double posX, double posY, double posZ,
            float qx, float qy, float qz, float qw,
            float velX, float velY, float velZ,
            float turretYawRad, float barrelPitchRad,
            float leftTrackTravelM, float rightTrackTravelM,
            float leftTrackSpeedMps, float rightTrackSpeedMps,
            int wheelGroundedMask,
            float[] wheelOffsetsM,
            float[] leftWorldCrests,
            float[] rightWorldCrests,
            float barrelRecoilM,
            byte engineState,
            float engineStartProgress,
            float rpmNormalized,
            byte currentGear,
            float hullHp,
            float hullMaxHp,
            byte enginePct,
            byte leftTrackPct,
            byte rightTrackPct,
            byte turretPct,
            byte ammoRackPct,
            byte statusFlags,
            float commanderYawRad,
            float commanderPitchRad
    ) {
        this.entityId = entityId;
        this.serverTick = serverTick;
        this.posX = posX; this.posY = posY; this.posZ = posZ;
        this.qx = qx; this.qy = qy; this.qz = qz; this.qw = qw;
        this.velX = velX; this.velY = velY; this.velZ = velZ;
        this.turretYawRad = turretYawRad;
        this.barrelPitchRad = barrelPitchRad;
        this.leftTrackTravelM = leftTrackTravelM;
        this.rightTrackTravelM = rightTrackTravelM;
        this.leftTrackSpeedMps = leftTrackSpeedMps;
        this.rightTrackSpeedMps = rightTrackSpeedMps;
        this.wheelGroundedMask = wheelGroundedMask;
        this.wheelOffsetsM = wheelOffsetsM != null ? wheelOffsetsM : new float[0];
        this.leftWorldCrests = leftWorldCrests != null ? leftWorldCrests : new float[0];
        this.rightWorldCrests = rightWorldCrests != null ? rightWorldCrests : new float[0];
        this.barrelRecoilM = Float.isFinite(barrelRecoilM) ? Math.max(0f, barrelRecoilM) : 0f;
        this.engineState = engineState;
        this.engineStartProgress = Float.isFinite(engineStartProgress) ? Math.max(0f, Math.min(1f, engineStartProgress)) : 0f;
        this.rpmNormalized = Float.isFinite(rpmNormalized) ? Math.max(0f, Math.min(1f, rpmNormalized)) : 0f;
        this.currentGear = currentGear;
        this.hullHp = Float.isFinite(hullHp) ? Math.max(0f, hullHp) : 0f;
        this.hullMaxHp = Float.isFinite(hullMaxHp) && hullMaxHp > 1f ? hullMaxHp : VehicleModuleHealth.DEFAULT_HULL_MAX_HP;
        this.enginePct = enginePct;
        this.leftTrackPct = leftTrackPct;
        this.rightTrackPct = rightTrackPct;
        this.turretPct = turretPct;
        this.ammoRackPct = ammoRackPct;
        this.statusFlags = statusFlags;
        this.commanderYawRad = Float.isFinite(commanderYawRad) ? commanderYawRad : 0f;
        this.commanderPitchRad = Float.isFinite(commanderPitchRad) ? commanderPitchRad : 0f;
    }

    public static void encode(ClientTrackedStatePacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeVarLong(msg.serverTick);
        buf.writeDouble(msg.posX);
        buf.writeDouble(msg.posY);
        buf.writeDouble(msg.posZ);
        buf.writeFloat(msg.qx);
        buf.writeFloat(msg.qy);
        buf.writeFloat(msg.qz);
        buf.writeFloat(msg.qw);
        buf.writeFloat(msg.velX);
        buf.writeFloat(msg.velY);
        buf.writeFloat(msg.velZ);
        buf.writeFloat(msg.turretYawRad);
        buf.writeFloat(msg.barrelPitchRad);
        buf.writeFloat(msg.leftTrackTravelM);
        buf.writeFloat(msg.rightTrackTravelM);
        buf.writeFloat(msg.leftTrackSpeedMps);
        buf.writeFloat(msg.rightTrackSpeedMps);
        buf.writeInt(msg.wheelGroundedMask);
        buf.writeVarInt(msg.wheelOffsetsM.length);
        for (float v : msg.wheelOffsetsM) {
            buf.writeFloat(v);
        }
        writeFloatArrayBounded(buf, msg.leftWorldCrests, MAX_CREST_FLOATS);
        writeFloatArrayBounded(buf, msg.rightWorldCrests, MAX_CREST_FLOATS);
        buf.writeFloat(msg.barrelRecoilM);
        buf.writeByte(msg.engineState);
        buf.writeFloat(msg.engineStartProgress);
        buf.writeFloat(msg.rpmNormalized);
        buf.writeByte(msg.currentGear);
        buf.writeFloat(msg.hullHp);
        buf.writeFloat(msg.hullMaxHp);
        buf.writeByte(msg.enginePct);
        buf.writeByte(msg.leftTrackPct);
        buf.writeByte(msg.rightTrackPct);
        buf.writeByte(msg.turretPct);
        buf.writeByte(msg.ammoRackPct);
        buf.writeByte(msg.statusFlags);
        buf.writeFloat(msg.commanderYawRad);
        buf.writeFloat(msg.commanderPitchRad);
    }

    public static ClientTrackedStatePacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readVarInt();
        long tick = buf.readVarLong();
        double px = buf.readDouble(), py = buf.readDouble(), pz = buf.readDouble();
        float qx = buf.readFloat(), qy = buf.readFloat(), qz = buf.readFloat(), qw = buf.readFloat();
        float vx = buf.readFloat(), vy = buf.readFloat(), vz = buf.readFloat();
        float ty = buf.readFloat(), bp = buf.readFloat();
        float lt = buf.readFloat(), rt = buf.readFloat();
        float ls = buf.readFloat(), rs = buf.readFloat();
        int groundedMask = buf.readInt();
        int n = Math.min(buf.readVarInt(), 64);
        float[] wheels = new float[n];
        for (int i = 0; i < n; i++) {
            wheels[i] = buf.readFloat();
        }
        float[] leftCrests = readFloatArrayBounded(buf, MAX_CREST_FLOATS);
        float[] rightCrests = readFloatArrayBounded(buf, MAX_CREST_FLOATS);
        float barrelRecoilM = buf.isReadable(4) ? buf.readFloat() : 0f;
        byte engineState = buf.isReadable(1) ? buf.readByte() : VehicleEngineState.STATE_RUNNING;
        float engineStartProgress = buf.isReadable(4) ? buf.readFloat() : 1.0f;
        float rpmNormalized = buf.isReadable(4) ? buf.readFloat() : 0.25f;
        byte currentGear = buf.isReadable(1) ? buf.readByte() : 0;
        float hullHp = buf.isReadable(4) ? buf.readFloat() : VehicleModuleHealth.DEFAULT_HULL_MAX_HP;
        float hullMaxHp = buf.isReadable(4) ? buf.readFloat() : VehicleModuleHealth.DEFAULT_HULL_MAX_HP;
        byte enginePct = buf.isReadable(1) ? buf.readByte() : 100;
        byte leftTrackPct = buf.isReadable(1) ? buf.readByte() : 100;
        byte rightTrackPct = buf.isReadable(1) ? buf.readByte() : 100;
        byte turretPct = buf.isReadable(1) ? buf.readByte() : 100;
        byte ammoRackPct = buf.isReadable(1) ? buf.readByte() : 100;
        byte statusFlags = buf.isReadable(1) ? buf.readByte() : 32;
        float commanderYawRad = buf.isReadable(4) ? buf.readFloat() : 0f;
        float commanderPitchRad = buf.isReadable(4) ? buf.readFloat() : 0f;
        return new ClientTrackedStatePacket(entityId, tick, px, py, pz, qx, qy, qz, qw,
                vx, vy, vz, ty, bp, lt, rt, ls, rs, groundedMask, wheels, leftCrests, rightCrests, barrelRecoilM,
                engineState, engineStartProgress, rpmNormalized, currentGear,
                hullHp, hullMaxHp, enginePct, leftTrackPct, rightTrackPct, turretPct, ammoRackPct,
                statusFlags, commanderYawRad, commanderPitchRad);
    }

    private static void writeFloatArrayBounded(FriendlyByteBuf buf, float[] arr, int maxLen) {
        int len = arr == null ? 0 : Math.min(arr.length, maxLen);
        buf.writeVarInt(len);
        for (int i = 0; i < len; i++) {
            buf.writeFloat(arr[i]);
        }
    }

    private static float[] readFloatArrayBounded(FriendlyByteBuf buf, int maxLen) {
        int len = Math.max(0, Math.min(buf.readVarInt(), maxLen));
        float[] out = new float[len];
        for (int i = 0; i < len; i++) {
            out[i] = buf.readFloat();
        }
        return out;
    }

    public static void handle(ClientTrackedStatePacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        final long arrivalNanos = System.nanoTime();
        NetworkEvent.Context ctx = ctxSupplier.get();
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () ->
                ClientTrackedStateStore.INSTANCE.enqueueFromNetwork(msg, arrivalNanos)
        );
        ctx.setPacketHandled(true);
    }
}
