package io.kaguya.ywzjphys.client;

import cn.solarmoon.spark_core.physics.api.Quatd;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.vehicle.client.VehicleRenderSnapshot;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.armor.VehicleArmorModel;
import io.kaguya.ywzjphys.armor.VehicleArmorRegistry;
import io.kaguya.ywzjphys.armor.VehicleBfArmorAdapter;
import io.kaguya.ywzjphys.network.DebugTerrainMeshPacket;
import io.kaguya.ywzjphys.network.DebugVehicleBodiesPacket;
import io.kaguya.ywzjphys.network.TogglePhysicsDebugPacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import io.kaguya.ywzjphys.runtime.TrackedVehicleController;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.RotatableUnit;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端 F6 物理与地形调试渲染器（1:1 复刻 SBW 同源零错位渲染架构）：
 * - 按 F6 或 Controllable 绑定键向服务端请求切换调试推送；
 * - 静止局部地形三角网在 {@code RenderLevelStageEvent.AFTER_ENTITIES} 世界坐标系绘制；
 * - 车体 OBB 与全部负重轮/固定导轮圆柱由 {@link #renderVehicleLocalBodies} 直接在
 *   {@code VehicleRender} 同一帧已应用 {@code frameSnapshot} 的车体局部 {@code PoseStack} 中绘制，
 *   与视觉车体、负重轮、3D 履带保持 **0.000 m / 0.000 ms** 绝对同步，彻底根除分离时间轴导致的严重滞后错位！
 */
@Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class F6PhysicsDebugRenderer {
    public static final KeyMapping TOGGLE_DEBUG_KEY = new KeyMapping(
            "key.ywzj_physic_rebuild.toggle_physics_debug",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F6,
            "key.categories.ywzj_physic_rebuild"
    );

    private static final float[] COLOR_RAMP = {1.0f, 0.62f, 0.08f};
    private static final float[] COLOR_NORMAL = {1.0f, 1.0f, 1.0f};
    private static final float[] COLOR_FLAT = {0.15f, 0.85f, 0.90f};
    private static final float[] COLOR_SLOPE = {0.95f, 0.82f, 0.15f};
    private static final float[] COLOR_WALL = {0.95f, 0.22f, 0.18f};
    private static final float[] COLOR_DOWN = {0.72f, 0.20f, 0.95f};

    private static final float[] COLOR_HULL = {1.0f, 0.86f, 0.15f};
    private static final float[] COLOR_WHEEL_GROUNDED = {0.20f, 0.95f, 0.35f};
    private static final float[] COLOR_WHEEL_AIR = {0.92f, 0.92f, 0.95f};
    private static final float[] COLOR_WHEEL_BROKEN_BARE = {1.0f, 0.42f, 0.12f};
    private static final float[] COLOR_BROKEN_TRACK_BODY = {0.10f, 0.90f, 1.0f};

    /** 3D 装甲壳层、附加防护（ERA/SLAT）与内部功能部件 OBB 语义分色（零车型硬编码）。 */
    private static final float[] COLOR_ARMOR_HEAVY = {0.98f, 0.14f, 0.18f};      // 重型复合主甲（>=500mm KE）
    private static final float[] COLOR_ARMOR_MEDIUM = {1.0f, 0.52f, 0.12f};      // 中厚主甲/侧裙
    private static final float[] COLOR_ARMOR_WEAK = {1.0f, 0.88f, 0.22f};        // 弱点区（首下/炮盾/座圈/驾驶窗/薄甲）
    private static final float[] COLOR_ARMOR_ERA_INTACT = {0.86f, 0.24f, 1.0f};  // 完好 ERA 反应装甲块
    private static final float[] COLOR_ARMOR_ERA_SPENT = {0.38f, 0.38f, 0.42f};  // 已爆毁消耗 ERA 块
    private static final float[] COLOR_ARMOR_SLAT = {1.0f, 0.45f, 0.86f};        // SLAT 格栅装甲
    private static final float[] COLOR_MOD_AMMO = {0.08f, 0.96f, 1.0f};          // 弹药架 / AZ·MZ 转盘 / 尾舱
    private static final float[] COLOR_MOD_POWERPACK = {0.16f, 0.94f, 0.40f};    // 发动机 / 变速箱 / 油箱
    private static final float[] COLOR_MOD_SYSTEM_CREW = {0.28f, 0.68f, 1.0f};   // 炮闩 / 火控 / 乘员 / 方向机
    private static final float[] COLOR_MOD_TRACK_BARREL = {0.78f, 0.82f, 0.88f}; // 履带判定框 / 炮管

    private static final int CYLINDER_SEGMENTS = 16;
    private static final float[] CIRCLE_COS = new float[CYLINDER_SEGMENTS + 1];
    private static final float[] CIRCLE_SIN = new float[CYLINDER_SEGMENTS + 1];

    private static final int[][] BOX_EDGES = {
            {0, 1}, {1, 2}, {2, 3}, {3, 0},
            {4, 5}, {5, 6}, {6, 7}, {7, 4},
            {0, 4}, {1, 5}, {2, 6}, {3, 7}
    };

    static {
        for (int i = 0; i <= CYLINDER_SEGMENTS; i++) {
            double angle = (Math.PI * 2.0 * i) / CYLINDER_SEGMENTS;
            CIRCLE_COS[i] = (float) Math.cos(angle);
            CIRCLE_SIN[i] = (float) Math.sin(angle);
        }
    }

    private static final class PendingMesh {
        final long epoch;
        final float[][] chunks;
        int received;

        PendingMesh(long epoch, int chunkCount) {
            this.epoch = epoch;
            this.chunks = new float[chunkCount][];
        }
    }

    private static final Map<Integer, float[]> TERRAIN_MESHES = new ConcurrentHashMap<>();
    private static final Map<Integer, PendingMesh> PENDING_TERRAIN = new ConcurrentHashMap<>();
    private static final Set<Integer> DEBUG_WATCHED_ENTITIES = ConcurrentHashMap.newKeySet();
    private static boolean wasToggleDown = false;

    private F6PhysicsDebugRenderer() {}

    @Mod.EventBusSubscriber(modid = YwzjPhysicRebuildMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
    public static final class ModEvents {
        @SubscribeEvent
        public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
            event.register(TOGGLE_DEBUG_KEY);
        }
    }

    public static boolean isDebugActiveFor(int entityId) {
        return DEBUG_WATCHED_ENTITIES.contains(entityId) || TERRAIN_MESHES.containsKey(entityId);
    }

    public static void acceptTerrainMesh(DebugTerrainMeshPacket msg) {
        if (msg.clear) {
            TERRAIN_MESHES.remove(msg.entityId);
            PENDING_TERRAIN.remove(msg.entityId);
            DEBUG_WATCHED_ENTITIES.remove(msg.entityId);
            return;
        }
        DEBUG_WATCHED_ENTITIES.add(msg.entityId);
        if (msg.chunkCount <= 1) {
            PENDING_TERRAIN.remove(msg.entityId);
            TERRAIN_MESHES.put(msg.entityId, msg.triangles);
            return;
        }
        if (msg.chunkIndex < 0 || msg.chunkIndex >= msg.chunkCount) {
            return;
        }
        PendingMesh pending = PENDING_TERRAIN.get(msg.entityId);
        if (pending == null || pending.epoch != msg.epoch || pending.chunks.length != msg.chunkCount) {
            pending = new PendingMesh(msg.epoch, msg.chunkCount);
            PENDING_TERRAIN.put(msg.entityId, pending);
        }
        if (pending.chunks[msg.chunkIndex] == null) {
            pending.received++;
        }
        pending.chunks[msg.chunkIndex] = msg.triangles;
        if (pending.received >= pending.chunks.length) {
            int totalFloats = 0;
            for (float[] part : pending.chunks) {
                if (part != null) totalFloats += part.length;
            }
            float[] merged = new float[totalFloats];
            int offset = 0;
            for (float[] part : pending.chunks) {
                if (part != null && part.length > 0) {
                    System.arraycopy(part, 0, merged, offset, part.length);
                    offset += part.length;
                }
            }
            TERRAIN_MESHES.put(msg.entityId, merged);
            PENDING_TERRAIN.remove(msg.entityId);
        }
    }

    public static void acceptVehicleBodies(DebugVehicleBodiesPacket msg) {
        if (msg.clear) {
            DEBUG_WATCHED_ENTITIES.remove(msg.entityId);
            return;
        }
        DEBUG_WATCHED_ENTITIES.add(msg.entityId);
    }

    public static void clearAll() {
        TERRAIN_MESHES.clear();
        PENDING_TERRAIN.clear();
        DEBUG_WATCHED_ENTITIES.clear();
        wasToggleDown = false;
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        clearAll();
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            wasToggleDown = false;
            return;
        }
        if (mc.screen != null || mc.getOverlay() != null) {
            while (TOGGLE_DEBUG_KEY.consumeClick()) {
                // 丢弃界面期间误按
            }
            wasToggleDown = false;
            return;
        }
        boolean clicked = false;
        while (TOGGLE_DEBUG_KEY.consumeClick()) {
            clicked = true;
        }
        boolean down = TOGGLE_DEBUG_KEY.isDown() || TrackedGamepad.isToggleDebugDown();
        if (clicked || (down && !wasToggleDown)) {
            YwzjPhysNetwork.sendToServer(TogglePhysicsDebugPacket.INSTANCE);
        }
        wasToggleDown = down;
    }

    /**
     * 世界坐标系内仅绘制静止不动的静态地形三角网格（零相对滞后）。
     * 运动中的车体 OBB 与负重轮圆柱由 {@link #renderVehicleLocalBodies} 在车体渲染同一 PoseStack 内同源绘制！
     */
    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) return;
        if (TERRAIN_MESHES.isEmpty() && DEBUG_WATCHED_ENTITIES.isEmpty()) return;

        Minecraft mc = Minecraft.getInstance();
        PoseStack poseStack = event.getPoseStack();
        Vec3 camera = event.getCamera().getPosition();
        MultiBufferSource.BufferSource buffer = mc.renderBuffers().bufferSource();
        VertexConsumer lines = buffer.getBuffer(RenderType.lines());

        poseStack.pushPose();
        poseStack.translate(-camera.x, -camera.y, -camera.z);

        for (float[] mesh : TERRAIN_MESHES.values()) {
            drawTerrainMesh(poseStack, lines, mesh);
        }

        // 绘制开启 F6 载具的服务端真实 Rapier 物理体断履刚体盒（16 节世界系刚体，眼见为实！）
        for (int entityId : DEBUG_WATCHED_ENTITIES) {
            io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher.EntityVfxState vst =
                    io.kaguya.ywzjphys.client.vfx.VehicleVfxClientDispatcher.getState(entityId);
            if (vst == null) continue;
            drawBrokenTrackPhysicsBoxes(poseStack, lines, vst.leftBrokenTrack);
            drawBrokenTrackPhysicsBoxes(poseStack, lines, vst.rightBrokenTrack);
        }

        poseStack.popPose();
        buffer.endBatch(RenderType.lines());
    }

    private static void drawBrokenTrackPhysicsBoxes(
            PoseStack poseStack,
            VertexConsumer lines,
            @Nullable io.kaguya.ywzjphys.client.vfx.BrokenTrackChainSimulator sim
    ) {
        if (sim == null || !sim.isServerPhysicsDriven()) return;
        float[] px = sim.getServerSegPx();
        float[] py = sim.getServerSegPy();
        float[] pz = sim.getServerSegPz();
        float[] nx = sim.getServerSegNx();
        float[] ny = sim.getServerSegNy();
        float[] nz = sim.getServerSegNz();
        float hw = sim.getServerSegHalfW();
        float ht = sim.getServerSegHalfT();
        float hl = sim.getServerSegHalfL();
        int n = px.length;
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 1);
            int b = Math.min(n - 1, i + 1);
            float tx = px[b] - px[a], ty = py[b] - py[a], tz = pz[b] - pz[a];
            float tLen = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (tLen < 1e-4f) { tx = 0f; ty = 0f; tz = 1f; }
            else { tx /= tLen; ty /= tLen; tz /= tLen; }
            float ux = nx[i], uy = ny[i], uz = nz[i];
            float uLen = (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
            if (uLen < 1e-4f) { ux = 0f; uy = 1f; uz = 0f; }
            else { ux /= uLen; uy /= uLen; uz /= uLen; }
            // rx = up × tan
            float rx = uy * tz - uz * ty;
            float ry = uz * tx - ux * tz;
            float rz = ux * ty - uy * tx;
            float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (rLen < 1e-4f) { rx = 1f; ry = 0f; rz = 0f; }
            else { rx /= rLen; ry /= rLen; rz /= rLen; }
            // 正交化 up = tan × right
            ux = ty * rz - tz * ry;
            uy = tz * rx - tx * rz;
            uz = tx * ry - ty * rx;

            float[][] corners = new float[8][3];
            int idx = 0;
            for (int sz = -1; sz <= 1; sz += 2) {
                for (int sy = -1; sy <= 1; sy += 2) {
                    for (int sx = -1; sx <= 1; sx += 2) {
                        corners[idx][0] = px[i] + rx * (sx * hw) + ux * (sy * ht) + tx * (sz * hl);
                        corners[idx][1] = py[i] + ry * (sx * hw) + uy * (sy * ht) + ty * (sz * hl);
                        corners[idx][2] = pz[i] + rz * (sx * hw) + uz * (sy * ht) + tz * (sz * hl);
                        idx++;
                    }
                }
            }
            int[][] obbEdges = {
                    {0,1},{2,3},{4,5},{6,7},
                    {0,2},{1,3},{4,6},{5,7},
                    {0,4},{1,5},{2,6},{3,7}
            };
            for (int[] e : obbEdges) {
                edge(poseStack, lines,
                        corners[e[0]][0], corners[e[0]][1], corners[e[0]][2],
                        corners[e[1]][0], corners[e[1]][1], corners[e[1]][2],
                        COLOR_BROKEN_TRACK_BODY);
            }
        }
    }

    /**
     * 1:1 复刻 SBW F6 同源零错位车体刚体绘制：
     * 直接在 {@code VehicleRender.render()} 已经用本帧 {@code frameSnapshot} 平移旋转好的车体局部
     * {@code PoseStack} 内绘制车体 OBB 与所有负重轮/主动轮/诱导轮圆柱，保证与车体模型/履带/负重轮 0 mm 贴合！
     */
    public static void renderVehicleLocalBodies(
            AbstractVehicle vehicle,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            @Nullable VehicleRenderSnapshot snap
    ) {
        if (!isDebugActiveFor(vehicle.getId())) return;
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) return;

        VertexConsumer lines = bufferSource.getBuffer(RenderType.lines());

        // 1. 车体局部 OBB（使用与服务端物理树 100% 同构的 computeWheelBoundedHullObb）
        Vec3d[] hullObb = TrackedVehicleController.computeWheelBoundedHullObb(config.chassis(), config);
        Vec3d hc = hullObb[0];
        Vec3d he = hullObb[1];
        drawLocalBox(
                poseStack, lines,
                (float) hc.getX(), (float) hc.getY(), (float) hc.getZ(),
                (float) he.getX(), (float) he.getY(), (float) he.getZ(),
                COLOR_HULL
        );

        // 2. 全部独立悬挂负重轮局部横置圆柱（叠加本帧插值后的真实垂向压缩量；断履侧同步缩绘为精确贴合裸轮半径+半宽！）
        ClientTrackedStateStore.ClientTrackEntry stateEntry = ClientTrackedStateStore.INSTANCE.getEntry(vehicle.getId());
        boolean leftBroken = stateEntry != null && stateEntry.isLeftTrackDisabled();
        boolean rightBroken = stateEntry != null && stateEntry.isRightTrackDisabled();
        float[] wheelOffsets = snap != null ? snap.getWheelCompressions() : null;
        int groundedMask = ClientTrackedStateStore.INSTANCE.getWheelGroundedMask(vehicle.getId());
        float halfWidth = (float) Math.max(0.18, config.trackBelt().trackHalfWidthM());
        float bareHalfWidth = (float) TrackedVehicleController.computeBareWheelHalfWidth(halfWidth);
        List<TrackedPhysicsConfig.WheelConfig> wheels = config.wheels();
        for (int i = 0; i < wheels.size(); i++) {
            TrackedPhysicsConfig.WheelConfig wc = wheels.get(i);
            Vec3d cMc = TrackedVehicleController.toMcLocal(wc.center());
            float dy = (wheelOffsets != null && i < wheelOffsets.length) ? wheelOffsets[i] : 0f;
            boolean sideBroken = wc.leftSide() ? leftBroken : rightBroken;
            float contactRadius = (float) Math.max(0.18, wc.suspensionParams().getWheelRadiusM());
            float radius = sideBroken
                    ? (float) Math.max(0.15, Math.min(contactRadius, wc.radius()))
                    : contactRadius;
            float hw = sideBroken ? bareHalfWidth : halfWidth;
            boolean grounded = i < 31 && ((groundedMask & (1 << i)) != 0);
            float[] col = sideBroken ? COLOR_WHEEL_BROKEN_BARE : (grounded ? COLOR_WHEEL_GROUNDED : COLOR_WHEEL_AIR);
            drawLocalCylinderX(
                    poseStack, lines,
                    (float) cMc.getX(), (float) cMc.getY() + dy, (float) cMc.getZ(),
                    radius, hw,
                    col
            );
        }

        // 3. 前诱导轮 / 后主动轮固定导轮局部圆柱（断履侧同样瞬间去履带厚缩至裸轮！）
        double padThick = Math.max(0.02, config.trackBelt().padThicknessM());
        int bitCursor = wheels.size();
        boolean[] sideFlags = {leftBroken, rightBroken};
        List<List<TrackedPhysicsConfig.FixedRollerConfig>> rollerSides = List.of(
                config.trackBelt().leftFixedRollers(), config.trackBelt().rightFixedRollers());
        for (int sIdx = 0; sIdx < rollerSides.size(); sIdx++) {
            boolean sideBroken = sideFlags[sIdx];
            for (TrackedPhysicsConfig.FixedRollerConfig r : rollerSides.get(sIdx)) {
                Vec3d cMc = TrackedVehicleController.toMcLocal(r.center());
                float radius = sideBroken
                        ? (float) Math.max(0.15, r.radius())
                        : (float) Math.max(0.18, r.radius() + padThick);
                float hw = sideBroken ? bareHalfWidth : halfWidth;
                boolean grounded = bitCursor < 31 && ((groundedMask & (1 << bitCursor)) != 0);
                bitCursor++;
                float[] col = sideBroken ? COLOR_WHEEL_BROKEN_BARE : (grounded ? COLOR_WHEEL_GROUNDED : COLOR_WHEEL_AIR);
                drawLocalCylinderX(
                        poseStack, lines,
                        (float) cMc.getX(), (float) cMc.getY(), (float) cMc.getZ(),
                        radius, hw,
                        col
                );
            }
        }

        // 4. Blockbench 3D 装甲壳层、可消耗 ERA/SLAT 块与全部内部功能部件 OBB（随炮塔偏航与炮管俯仰 0 mm 同源随动！）
        drawArmorAndModuleObbs(vehicle, config, poseStack, lines, snap);
    }

    /**
     * 在当前已应用车体 6-DOF 变换的局部 {@code PoseStack} 中，实时随动绘制该载具的完整 3D 装甲与内部部件 OBB。
     * 与服务端 {@link VehicleArmorModel#toWorldObb} 及客户端炮塔实时插值角使用完全同一套数学变换，零错位、零延迟、零车型硬编码。
     */
    private static void drawArmorAndModuleObbs(
            AbstractVehicle vehicle,
            TrackedPhysicsConfig config,
            PoseStack poseStack,
            VertexConsumer lines,
            @Nullable VehicleRenderSnapshot snap
    ) {
        VehicleArmorModel model = VehicleArmorRegistry.getOrLoadForVehicleClient(vehicle.getVehicleId()).orElse(null);
        if (model == null) return;
        double turretYawRad = snap != null ? snap.getTurretYawRad() : 0.0;
        double barrelPitchRad = snap != null ? snap.getBarrelPitchRad() : 0.0;
        String turretId = (config.hud() != null && config.hud().gunnerPartId() != null)
                ? config.hud().gunnerPartId() : "turret";
        PartUnit<?> turretPart = vehicle.getPartUnit(turretId).orElse(null);
        if (turretPart instanceof RotatableUnit<?> rot) {
            float pt = Minecraft.getInstance().getFrameTime();
            turretYawRad = Math.toRadians(-rot.getViewYRot(pt));
            barrelPitchRad = Math.toRadians(rot.getViewXRot(pt));
        }
        long destroyedEraMask = VehicleBfArmorAdapter.getDestroyedEraMask(vehicle.getId());

        for (VehicleArmorModel.ArmorPartBox part : model.parts()) {
            VehicleArmorModel.WorldObb localObb = model.toWorldObb(
                    part,
                    Vec3d.Companion.getZERO(),
                    Quatd.Companion.getIDENTITY(),
                    turretYawRad,
                    barrelPitchRad
            );
            float[] color = resolveArmorPartDebugColor(part, destroyedEraMask);
            drawLocalOrientedBox(
                    poseStack,
                    lines,
                    localObb.centerWorld(),
                    part.halfExtentsMc(),
                    localObb.rotWorld(),
                    color
            );
        }
    }

    /** 通用装甲/内部部件调试语义色标解析（纯静态可单测）。 */
    public static float[] resolveArmorPartDebugColor(VehicleArmorModel.ArmorPartBox part, long destroyedEraMask) {
        if (part == null) return COLOR_ARMOR_MEDIUM;
        return switch (part.role()) {
            case ERA -> {
                boolean spent = part.eraBitIndex() >= 0 && ((destroyedEraMask & (1L << part.eraBitIndex())) != 0L);
                yield spent ? COLOR_ARMOR_ERA_SPENT : COLOR_ARMOR_ERA_INTACT;
            }
            case SLAT -> COLOR_ARMOR_SLAT;
            case TRACK -> COLOR_MOD_TRACK_BARREL;
            case MODULE -> {
                String mod = part.moduleName() != null ? part.moduleName().toUpperCase(java.util.Locale.ROOT) : "";
                String lo = part.name().toLowerCase(java.util.Locale.ROOT);
                if (mod.contains("AMMO") || lo.contains("ammo") || lo.contains("carousel")) {
                    yield COLOR_MOD_AMMO;
                }
                if (mod.contains("ENGINE") || mod.contains("TRANS") || mod.contains("FUEL")
                        || lo.contains("engine") || lo.contains("transmission") || lo.contains("fuel")) {
                    yield COLOR_MOD_POWERPACK;
                }
                yield COLOR_MOD_SYSTEM_CREW;
            }
            case ARMOR -> {
                String lo = part.name().toLowerCase(java.util.Locale.ROOT);
                if (lo.contains("barrel")) {
                    yield COLOR_MOD_TRACK_BARREL;
                }
                if (lo.contains("lfp") || lo.contains("mantlet") || lo.contains("driver_port")
                        || lo.contains("turret_ring") || part.keRhaMm() < 130.0f) {
                    yield COLOR_ARMOR_WEAK;
                }
                if (part.keRhaMm() >= 500.0f) {
                    yield COLOR_ARMOR_HEAVY;
                }
                yield COLOR_ARMOR_MEDIUM;
            }
        };
    }

    /** 绘制带任意 3D 局部四元数旋转的 OBB 线框（支持倾斜首上、箭簇炮塔颊部与实时旋转炮塔/炮管）。 */
    public static float[][] computeOrientedBoxCorners(Vec3d center, Vec3d halfExtents, Quatd rot) {
        Vec3d rx = rot.rotate(new Vec3d(halfExtents.getX(), 0.0, 0.0));
        Vec3d ry = rot.rotate(new Vec3d(0.0, halfExtents.getY(), 0.0));
        Vec3d rz = rot.rotate(new Vec3d(0.0, 0.0, halfExtents.getZ()));
        float cx = (float) center.getX(), cy = (float) center.getY(), cz = (float) center.getZ();
        float x0 = (float) rx.getX(), x1 = (float) rx.getY(), x2 = (float) rx.getZ();
        float y0 = (float) ry.getX(), y1 = (float) ry.getY(), y2 = (float) ry.getZ();
        float z0 = (float) rz.getX(), z1 = (float) rz.getY(), z2 = (float) rz.getZ();
        return new float[][]{
                {cx - x0 - y0 - z0, cy - x1 - y1 - z1, cz - x2 - y2 - z2},
                {cx + x0 - y0 - z0, cy + x1 - y1 - z1, cz + x2 - y2 - z2},
                {cx + x0 + y0 - z0, cy + x1 + y1 - z1, cz + x2 + y2 - z2},
                {cx - x0 + y0 - z0, cy - x1 + y1 - z1, cz - x2 + y2 - z2},
                {cx - x0 - y0 + z0, cy - x1 - y1 + z1, cz - x2 - y2 + z2},
                {cx + x0 - y0 + z0, cy + x1 - y1 + z1, cz + x2 - y2 + z2},
                {cx + x0 + y0 + z0, cy + x1 + y1 + z1, cz + x2 + y2 + z2},
                {cx - x0 + y0 + z0, cy - x1 + y1 + z1, cz - x2 + y2 + z2}
        };
    }

    private static void drawLocalOrientedBox(
            PoseStack poseStack,
            VertexConsumer lines,
            Vec3d center,
            Vec3d halfExtents,
            Quatd rot,
            float[] color
    ) {
        float[][] c = computeOrientedBoxCorners(center, halfExtents, rot);
        for (int[] e : BOX_EDGES) {
            edge(poseStack, lines, c[e[0]][0], c[e[0]][1], c[e[0]][2], c[e[1]][0], c[e[1]][1], c[e[1]][2], color);
        }
    }

    private static void drawLocalBox(
            PoseStack poseStack, VertexConsumer lines,
            float px, float py, float pz,
            float hx, float hy, float hz,
            float[] color
    ) {
        float[][] c = {
                {px - hx, py - hy, pz - hz},
                {px + hx, py - hy, pz - hz},
                {px + hx, py + hy, pz - hz},
                {px - hx, py + hy, pz - hz},
                {px - hx, py - hy, pz + hz},
                {px + hx, py - hy, pz + hz},
                {px + hx, py + hy, pz + hz},
                {px - hx, py + hy, pz + hz}
        };
        for (int[] e : BOX_EDGES) {
            edge(poseStack, lines, c[e[0]][0], c[e[0]][1], c[e[0]][2], c[e[1]][0], c[e[1]][1], c[e[1]][2], color);
        }
    }

    private static void drawLocalCylinderX(
            PoseStack poseStack, VertexConsumer lines,
            float px, float py, float pz,
            float radius, float halfWidth,
            float[] color
    ) {
        float lx = px - halfWidth;
        float rx = px + halfWidth;
        for (int i = 0; i < CYLINDER_SEGMENTS; i++) {
            float y0 = py + radius * CIRCLE_COS[i];
            float z0 = pz + radius * CIRCLE_SIN[i];
            float y1 = py + radius * CIRCLE_COS[i + 1];
            float z1 = pz + radius * CIRCLE_SIN[i + 1];
            edge(poseStack, lines, lx, y0, z0, lx, y1, z1, color);
            edge(poseStack, lines, rx, y0, z0, rx, y1, z1, color);
            if ((i & 1) == 0) {
                edge(poseStack, lines, lx, y0, z0, rx, y0, z0, color);
            }
        }
    }

    private static void drawTerrainMesh(PoseStack poseStack, VertexConsumer lines, float[] values) {
        int width = DebugTerrainMeshPacket.FLOATS_PER_TRIANGLE;
        for (int cursor = 0; cursor + width <= values.length; cursor += width) {
            float ax = values[cursor];
            float ay = values[cursor + 1];
            float az = values[cursor + 2];
            float bx = values[cursor + 3];
            float by = values[cursor + 4];
            float bz = values[cursor + 5];
            float cx = values[cursor + 6];
            float cy = values[cursor + 7];
            float cz = values[cursor + 8];
            boolean ramp = values[cursor + 9] > 0.5f;

            float nx = (by - ay) * (cz - az) - (bz - az) * (cy - ay);
            float ny = (bz - az) * (cx - ax) - (bx - ax) * (cz - az);
            float nz = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1.0e-5f) continue;

            float[] color = colorOf(ramp, ny / len);
            edge(poseStack, lines, ax, ay, az, bx, by, bz, color);
            edge(poseStack, lines, bx, by, bz, cx, cy, cz, color);
            edge(poseStack, lines, cx, cy, cz, ax, ay, az, color);

            if (ramp) {
                float mx = (ax + bx + cx) / 3.0f;
                float my = (ay + by + cy) / 3.0f;
                float mz = (az + bz + cz) / 3.0f;
                edge(
                        poseStack, lines,
                        mx, my, mz,
                        mx + (nx / len) * 0.35f,
                        my + (ny / len) * 0.35f,
                        mz + (nz / len) * 0.35f,
                        COLOR_NORMAL
                );
            }
        }
    }

    private static float[] colorOf(boolean ramp, float upward) {
        if (ramp) return COLOR_RAMP;
        if (upward > 0.85f) return COLOR_FLAT;
        if (upward > 0.25f) return COLOR_SLOPE;
        if (upward < -0.25f) return COLOR_DOWN;
        return COLOR_WALL;
    }

    private static void edge(
            PoseStack poseStack,
            VertexConsumer buffer,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float[] color
    ) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float dz = z1 - z0;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0e-5f) return;
        float nx = dx / len;
        float ny = dy / len;
        float nz = dz / len;
        PoseStack.Pose pose = poseStack.last();
        buffer.vertex(pose.pose(), x0, y0, z0)
                .color(color[0], color[1], color[2], 1.0f)
                .normal(pose.normal(), nx, ny, nz)
                .endVertex();
        buffer.vertex(pose.pose(), x1, y1, z1)
                .color(color[0], color[1], color[2], 1.0f)
                .normal(pose.normal(), nx, ny, nz)
                .endVertex();
    }
}
