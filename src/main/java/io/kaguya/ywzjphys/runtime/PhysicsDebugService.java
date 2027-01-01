package io.kaguya.ywzjphys.runtime;

import cn.solarmoon.spark_core.physics.vehicle.ramp.TerrainMeshPlan;
import io.kaguya.ywzjphys.network.DebugTerrainMeshPacket;
import io.kaguya.ywzjphys.network.DebugVehicleBodiesPacket;
import io.kaguya.ywzjphys.network.YwzjPhysNetwork;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端 F6 物理与地形调试订阅服务（1:1 对齐 SBW TrackedTerrainDebugService）。
 * 按下 F6 后向该玩家推送当前维度内所有已接入 Rapier 物理载具的真实局部三角网与刚体线框。
 */
public final class PhysicsDebugService {
    public static final PhysicsDebugService INSTANCE = new PhysicsDebugService();

    private static final class Watch {
        final Map<Integer, Long> terrainEpoch = new ConcurrentHashMap<>();
        final Set<Integer> knownEntities = ConcurrentHashMap.newKeySet();
    }

    private final Map<UUID, Watch> watches = new ConcurrentHashMap<>();
    private long tickCounter = 0L;

    private PhysicsDebugService() {}

    public boolean isWatching(ServerPlayer player) {
        return watches.containsKey(player.getUUID());
    }

    public void toggle(ServerPlayer player) {
        if (isWatching(player)) {
            hide(player);
            player.displayClientMessage(Component.literal("已关闭物理载具调试视图。"), false);
        } else {
            int count = show(player);
            player.displayClientMessage(Component.literal(
                    "已显示物理与3D装甲调试视图（" + count + " 辆）："
                            + "地形[橙=自动建坡斜坡+白法线, 青=平地, 黄=缓斜, 红=垂墙]；"
                            + "物理[黄框=车体碰撞OBB, 绿/白圆柱=触地/悬空负重轮]；"
                            + "3D装甲与部位OBB[深红=重复合主甲, 橙=中厚侧甲, 亮黄=弱点区, 亮紫/暗灰=完好/已爆ERA, 粉紫=SLAT格栅, 亮青=弹药架, 翠绿=动力油箱, 天蓝=炮闩火控乘员, 亮灰=履带炮管]。"
                            + "再按 F6 关闭。"
            ), false);
        }
    }

    public int show(ServerPlayer player) {
        Watch watch = new Watch();
        watches.put(player.getUUID(), watch);
        return publishAll(player, watch, true);
    }

    public void hide(ServerPlayer player) {
        Watch watch = watches.remove(player.getUUID());
        if (watch == null) return;
        for (int entityId : watch.knownEntities) {
            YwzjPhysNetwork.sendToPlayer(player, DebugTerrainMeshPacket.clear(entityId));
            YwzjPhysNetwork.sendToPlayer(player, DebugVehicleBodiesPacket.clear(entityId));
        }
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || watches.isEmpty()) return;
        tickCounter++;
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) return;

        boolean pushBodies = (tickCounter % 2L) == 0L;
        List<UUID> stale = null;
        for (Map.Entry<UUID, Watch> entry : watches.entrySet()) {
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                if (stale == null) stale = new ArrayList<>();
                stale.add(entry.getKey());
                continue;
            }
            publishAll(player, entry.getValue(), false, pushBodies);
        }
        if (stale != null) {
            for (UUID id : stale) {
                watches.remove(id);
            }
        }
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        watches.remove(event.getEntity().getUUID());
    }

    private int publishAll(ServerPlayer player, Watch watch, boolean force) {
        return publishAll(player, watch, force, true);
    }

    private int publishAll(ServerPlayer player, Watch watch, boolean force, boolean pushBodies) {
        List<TrackedVehicleController> controllers =
                ServerPhysicsWorldManager.INSTANCE.getControllers(player.serverLevel());
        Set<Integer> live = new HashSet<>();
        int shown = 0;

        for (TrackedVehicleController ctrl : controllers) {
            if (!ctrl.isEntityAliveInLevel()) continue;
            int entityId = ctrl.vehicle().getId();
            live.add(entityId);
            watch.knownEntities.add(entityId);
            shown++;

            long epoch = ctrl.getTerrainPlanEpoch();
            Long lastEpoch = watch.terrainEpoch.get(entityId);
            if (force || lastEpoch == null || lastEpoch != epoch) {
                TerrainMeshPlan plan = ctrl.getInstalledTerrainPlan();
                for (DebugTerrainMeshPacket pkt : DebugTerrainMeshPacket.chunks(entityId, epoch, plan)) {
                    YwzjPhysNetwork.sendToPlayer(player, pkt);
                }
                watch.terrainEpoch.put(entityId, epoch);
            }

            if (force || pushBodies) {
                DebugVehicleBodiesPacket bodies = ctrl.buildDebugBodiesPacket();
                if (bodies != null) {
                    YwzjPhysNetwork.sendToPlayer(player, bodies);
                }
            }
        }

        List<Integer> gone = null;
        for (int entityId : watch.knownEntities) {
            if (!live.contains(entityId)) {
                if (gone == null) gone = new ArrayList<>();
                gone.add(entityId);
            }
        }
        if (gone != null) {
            for (int entityId : gone) {
                watch.knownEntities.remove(entityId);
                watch.terrainEpoch.remove(entityId);
                YwzjPhysNetwork.sendToPlayer(player, DebugTerrainMeshPacket.clear(entityId));
                YwzjPhysNetwork.sendToPlayer(player, DebugVehicleBodiesPacket.clear(entityId));
            }
        }
        return shown;
    }
}
