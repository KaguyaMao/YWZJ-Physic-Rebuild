package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.api.SparkPhysicsBackendWorld;
import cn.solarmoon.spark_core.physics.api.Vec3d;
import cn.solarmoon.spark_core.physics.spi.PhysicsBackendRegistry;
import cn.solarmoon.spark_core.physics.spi.PhysicsWorldConfig;
import cn.solarmoon.spark_core.physics.vehicle.ramp.TrackedTerrainAutoSampler;
import cn.solarmoon.spark_core.physics.vehicle.ramp.TrackedTerrainTilePool;
import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端分维度 60 Hz 物理世界管理器（1:1 融合 SBW 异步四层缓存地形 + Post-Solve 履带路径助推 + MCSP 单线程 SIMD 调优）：
 * 1. 每维度共享一个 {@link TrackedTerrainTilePool}，跨车复用 4×4×4 m 静态地形瓦片与增量换片；
 * 2. 以 {@link EventPriority#LOW} 运行在 {@code PhysicsLevelEvents (HIGH)} 与
 *    {@code TrackedTerrainAutoSampler (NORMAL)} 之后，彻底将方块读取与 Mesh 建坡移出主线程；
 * 3. Rust Rapier 采用单线程 + 4-wide SIMD + 8 次迭代（60 Hz × 8 TGS = 480 Hz 内部子步），
 *    配合 34:1 质量闭环实现隔行半砖台阶与斜坡极致收敛且保持极低 MSPT；
 * 4. 每子步严格执行 {@code prepareForSubstep -> stepBatch(1/60, 1) -> postSubstep(1/60)} 闭环，
 *    回读真实轮地冲量驱动 {@code SupportMotion} 与 Post-Solve {@code BeltPathTraction}。
 */
public final class ServerPhysicsWorldManager {
    public static final ServerPhysicsWorldManager INSTANCE = new ServerPhysicsWorldManager();
    public static final double FIXED_SUBSTEP_DT = 1.0 / 60.0;
    public static final int SUBSTEPS_PER_MC_TICK = 3;
    public static final int SOLVER_ITERATIONS = 6;

    private static final class LevelPhysicsContext {
        final ServerLevel level;
        final SparkPhysicsBackendWorld world;
        final TrackedTerrainTilePool terrain;
        final Map<Integer, TrackedVehicleController> controllers = new ConcurrentHashMap<>();

        LevelPhysicsContext(ServerLevel level, SparkPhysicsBackendWorld world) {
            this.level = level;
            this.world = world;
            this.terrain = new TrackedTerrainTilePool(world);
        }
    }

    private final Map<ResourceKey<Level>, LevelPhysicsContext> worlds = new ConcurrentHashMap<>();
    private final Map<UUID, CompoundTag> pendingModuleNbt = new ConcurrentHashMap<>();

    private ServerPhysicsWorldManager() {}

    /** 暂存尚未创建物理控制器时从实体 NBT 读取到的模块血量数据。 */
    public void stashModuleNbt(UUID entityUuid, CompoundTag tag) {
        if (entityUuid != null && tag != null) {
            pendingModuleNbt.put(entityUuid, tag.copy());
        }
    }

    @Nullable
    public CompoundTag consumePendingModuleNbt(UUID entityUuid) {
        return entityUuid != null ? pendingModuleNbt.remove(entityUuid) : null;
    }

    @Nullable
    public CompoundTag peekPendingModuleNbt(UUID entityUuid) {
        return entityUuid != null ? pendingModuleNbt.get(entityUuid) : null;
    }

    @Nullable
    public TrackedVehicleController getOrCreateController(TrackedVehicle vehicle) {
        if (!(vehicle.level() instanceof ServerLevel serverLevel)) {
            return null;
        }
        if (!YwzjPhysicsRegistry.isManaged(vehicle)) {
            return null;
        }
        TrackedPhysicsConfig config = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        if (config == null || !config.isEnabled()) {
            return null;
        }
        TrackedTerrainAutoSampler.ensureRegistered();
        LevelPhysicsContext ctx = worlds.computeIfAbsent(serverLevel.dimension(), key -> {
            SparkPhysicsBackendWorld backendWorld = PhysicsBackendRegistry.INSTANCE.createWorld(
                    new PhysicsWorldConfig(
                            "ywzj_" + key.location(),
                            new Vec3d(0.0, -9.80665, 0.0),
                            1,
                            SOLVER_ITERATIONS,
                            60,
                            8000.0
                    ),
                    System.getProperty("spark.physics.backend")
            );
            YwzjPhysicRebuildMod.LOGGER.info(
                    "[YWZJ-Physic-Rebuild] Created SparkCore Rapier world (1T SIMD, {} iter) for dimension {}",
                    SOLVER_ITERATIONS, key.location()
            );
            return new LevelPhysicsContext(serverLevel, backendWorld);
        });
        return ctx.controllers.computeIfAbsent(vehicle.getId(),
                id -> new TrackedVehicleController(serverLevel, ctx.world, vehicle, config, ctx.terrain));
    }

    @Nullable
    public TrackedVehicleController getController(AbstractVehicle vehicle) {
        if (!(vehicle.level() instanceof ServerLevel serverLevel)) {
            return null;
        }
        LevelPhysicsContext ctx = worlds.get(serverLevel.dimension());
        return ctx == null ? null : ctx.controllers.get(vehicle.getId());
    }

    /** 立即销毁并注销指定载具的 Rapier 多体刚体与局部地形（幂等安全，供蹲下收回背包等主动移除路径调用）。 */
    public void removeVehicle(AbstractVehicle vehicle) {
        if (vehicle == null || !(vehicle.level() instanceof ServerLevel serverLevel)) {
            return;
        }
        LevelPhysicsContext ctx = worlds.get(serverLevel.dimension());
        if (ctx == null) {
            return;
        }
        TrackedVehicleController ctrl = ctx.controllers.remove(vehicle.getId());
        if (ctrl != null) {
            ctrl.destroy();
        }
    }

    public List<TrackedVehicleController> getControllers(ServerLevel serverLevel) {
        LevelPhysicsContext ctx = worlds.get(serverLevel.dimension());
        if (ctx == null || ctx.controllers.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(ctx.controllers.values());
    }

    @SubscribeEvent(priority = EventPriority.LOW)
    public void onLevelTick(TickEvent.LevelTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !(event.level instanceof ServerLevel serverLevel)) {
            return;
        }
        LevelPhysicsContext ctx = worlds.get(serverLevel.dimension());
        if (ctx == null || ctx.controllers.isEmpty()) {
            return;
        }

        Iterator<Map.Entry<Integer, TrackedVehicleController>> it = ctx.controllers.entrySet().iterator();
        while (it.hasNext()) {
            TrackedVehicleController ctrl = it.next().getValue();
            if (!ctrl.isEntityAliveInLevel()) {
                ctrl.destroy();
                it.remove();
            }
        }

        if (ctx.controllers.isEmpty()) {
            return;
        }

        long serverTick = serverLevel.getGameTime();
        // 1. 百车深度休眠门控：区分活跃载具与深度休眠载具，消除 100 辆静置车每 tick 500 次 JNI 与空转步进！
        boolean anyActive = false;
        for (TrackedVehicleController ctrl : ctx.controllers.values()) {
            if (!ctrl.beginServerTick(serverTick)) {
                anyActive = true;
            }
        }
        // 若维度内存在任意活跃移动车，对深度休眠车做 1 次轻量碰撞唤醒探针，确保撞击静止车 0 ms 立即弹开
        if (anyActive) {
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.checkExternalCollisionWakeup();
            }
        }

        // 若全维度 100 辆载具本 tick 全部深度休眠（无乘客/无运动/无受击/非探针 tick），跳过 3 次 stepBatch，仅执行 O(1) 心跳保活！
        if (!anyActive) {
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.syncAfterStep(serverTick);
            }
            return;
        }

        boolean anyTerrainReady = false;
        for (TrackedVehicleController ctrl : ctx.controllers.values()) {
            if (ctrl.isFastSleepingThisTick()) {
                continue;
            }
            if (ctrl.commitAsyncTerrainBeforeTick()) {
                anyTerrainReady = true;
            }
        }

        if (!anyTerrainReady) {
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.syncAfterStep(serverTick);
            }
            return;
        }

        // 1:1 对齐 SBW 60 Hz 固定子步：prepare -> step -> postSubstep (回读真实轮地冲量 + Post-Solve BeltPathTraction)
        for (int substep = 0; substep < SUBSTEPS_PER_MC_TICK; substep++) {
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.prepareForSubstep(FIXED_SUBSTEP_DT);
            }
            ctx.world.stepBatch(FIXED_SUBSTEP_DT, 1);
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.postSubstep(FIXED_SUBSTEP_DT);
            }
        }

        for (TrackedVehicleController ctrl : ctx.controllers.values()) {
            ctrl.syncAfterStep(serverTick);
        }
    }

    @SubscribeEvent
    public void onEntityLeave(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        LevelPhysicsContext ctx = worlds.get(serverLevel.dimension());
        if (ctx == null) return;
        TrackedVehicleController ctrl = ctx.controllers.remove(event.getEntity().getId());
        if (ctrl != null) {
            ctrl.destroy();
        }
    }

    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        LevelPhysicsContext ctx = worlds.remove(serverLevel.dimension());
        if (ctx != null) {
            for (TrackedVehicleController ctrl : ctx.controllers.values()) {
                ctrl.destroy();
            }
            ctx.controllers.clear();
            try {
                ctx.world.close();
            } catch (Exception ignored) {
            }
            YwzjPhysicRebuildMod.LOGGER.info("[YWZJ-Physic-Rebuild] Closed Rapier world for dimension {}",
                    serverLevel.dimension().location());
        }
    }
}
