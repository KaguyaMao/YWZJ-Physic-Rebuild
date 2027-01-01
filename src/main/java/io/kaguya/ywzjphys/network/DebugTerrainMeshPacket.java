package io.kaguya.ywzjphys.network;

import cn.solarmoon.spark_core.physics.vehicle.ramp.TerrainMeshPlan;
import io.kaguya.ywzjphys.client.F6PhysicsDebugRenderer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * 服务端实际装入 Rapier 物理世界的局部地形三角网分片（S2C，仅用于 F6 调试渲染）。
 * 每三角形打包 10 个 float：ax, ay, az, bx, by, bz, cx, cy, cz, isRamp（1.0=自动建坡斜坡，0.0=常规方块面）。
 */
public final class DebugTerrainMeshPacket {
    public static final int FLOATS_PER_TRIANGLE = 10;
    public static final int CHUNK_TRIANGLES = 1200;
    public static final int MAX_TRIANGLES = 24000;

    public final int entityId;
    public final boolean clear;
    public final long epoch;
    public final long contentHash;
    public final int chunkIndex;
    public final int chunkCount;
    public final boolean truncated;
    public final int totalTriangles;
    public final float[] triangles;

    public DebugTerrainMeshPacket(
            int entityId,
            boolean clear,
            long epoch,
            long contentHash,
            int chunkIndex,
            int chunkCount,
            boolean truncated,
            int totalTriangles,
            float[] triangles
    ) {
        this.entityId = entityId;
        this.clear = clear;
        this.epoch = epoch;
        this.contentHash = contentHash;
        this.chunkIndex = chunkIndex;
        this.chunkCount = chunkCount;
        this.truncated = truncated;
        this.totalTriangles = totalTriangles;
        this.triangles = triangles;
    }

    public static DebugTerrainMeshPacket clear(int entityId) {
        return new DebugTerrainMeshPacket(entityId, true, 0L, 0L, 0, 1, false, 0, new float[0]);
    }

    public static List<DebugTerrainMeshPacket> chunks(int entityId, long epoch, TerrainMeshPlan plan) {
        if (plan == null || plan.getTriangleCount() <= 0) {
            return List.of(clear(entityId));
        }
        float[] verts = plan.getVertices();
        int[] indices = plan.getIndices();
        boolean[] rampFlags = plan.getRampTriangles();
        double ox = plan.getOriginX();
        double oy = plan.getOriginY();
        double oz = plan.getOriginZ();

        int rawTriCount = Math.min(plan.getTriangleCount(), indices.length / 3);
        int sendTriCount = Math.min(rawTriCount, MAX_TRIANGLES);
        boolean truncated = rawTriCount > sendTriCount;
        float[] packed = new float[sendTriCount * FLOATS_PER_TRIANGLE];
        int cursor = 0;
        for (int t = 0; t < sendTriCount; t++) {
            int i0 = indices[t * 3] * 3;
            int i1 = indices[t * 3 + 1] * 3;
            int i2 = indices[t * 3 + 2] * 3;
            if (i0 < 0 || i1 < 0 || i2 < 0 || i0 + 2 >= verts.length || i1 + 2 >= verts.length || i2 + 2 >= verts.length) {
                continue;
            }
            packed[cursor++] = (float) (ox + verts[i0]);
            packed[cursor++] = (float) (oy + verts[i0 + 1]);
            packed[cursor++] = (float) (oz + verts[i0 + 2]);
            packed[cursor++] = (float) (ox + verts[i1]);
            packed[cursor++] = (float) (oy + verts[i1 + 1]);
            packed[cursor++] = (float) (oz + verts[i1 + 2]);
            packed[cursor++] = (float) (ox + verts[i2]);
            packed[cursor++] = (float) (oy + verts[i2 + 1]);
            packed[cursor++] = (float) (oz + verts[i2 + 2]);
            packed[cursor++] = (t < rampFlags.length && rampFlags[t]) ? 1.0f : 0.0f;
        }
        int validTris = cursor / FLOATS_PER_TRIANGLE;
        if (validTris == 0) {
            return List.of(clear(entityId));
        }
        int totalChunks = (validTris + CHUNK_TRIANGLES - 1) / CHUNK_TRIANGLES;
        List<DebugTerrainMeshPacket> out = new ArrayList<>(totalChunks);
        for (int c = 0; c < totalChunks; c++) {
            int startTri = c * CHUNK_TRIANGLES;
            int endTri = Math.min(validTris, startTri + CHUNK_TRIANGLES);
            float[] slice = Arrays.copyOfRange(packed, startTri * FLOATS_PER_TRIANGLE, endTri * FLOATS_PER_TRIANGLE);
            out.add(new DebugTerrainMeshPacket(
                    entityId,
                    false,
                    epoch,
                    plan.getContentHash(),
                    c,
                    totalChunks,
                    truncated,
                    rawTriCount,
                    slice
            ));
        }
        return out;
    }

    public static void encode(DebugTerrainMeshPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.clear);
        if (msg.clear) return;
        buf.writeLong(msg.epoch);
        buf.writeLong(msg.contentHash);
        buf.writeVarInt(msg.chunkIndex);
        buf.writeVarInt(msg.chunkCount);
        buf.writeBoolean(msg.truncated);
        buf.writeVarInt(msg.totalTriangles);
        int triCount = msg.triangles.length / FLOATS_PER_TRIANGLE;
        buf.writeVarInt(triCount);
        for (int i = 0; i < triCount * FLOATS_PER_TRIANGLE; i++) {
            buf.writeFloat(msg.triangles[i]);
        }
    }

    public static DebugTerrainMeshPacket decode(FriendlyByteBuf buf) {
        int entityId = buf.readVarInt();
        boolean clear = buf.readBoolean();
        if (clear) {
            return clear(entityId);
        }
        long epoch = buf.readLong();
        long contentHash = buf.readLong();
        int chunkIndex = buf.readVarInt();
        int chunkCount = Math.max(1, buf.readVarInt());
        boolean truncated = buf.readBoolean();
        int totalTriangles = buf.readVarInt();
        int triCount = Math.max(0, Math.min(buf.readVarInt(), CHUNK_TRIANGLES));
        float[] triangles = new float[triCount * FLOATS_PER_TRIANGLE];
        for (int i = 0; i < triangles.length; i++) {
            triangles[i] = buf.readFloat();
        }
        return new DebugTerrainMeshPacket(
                entityId, false, epoch, contentHash, chunkIndex, chunkCount, truncated, totalTriangles, triangles
        );
    }

    public static void handle(DebugTerrainMeshPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
        NetworkEvent.Context ctx = ctxSupplier.get();
        ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(
                Dist.CLIENT,
                () -> () -> F6PhysicsDebugRenderer.acceptTerrainMesh(msg)
        ));
        ctx.setPacketHandled(true);
    }
}
