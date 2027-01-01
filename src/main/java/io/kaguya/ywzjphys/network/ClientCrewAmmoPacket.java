package io.kaguya.ywzjphys.network;

import io.kaguya.ywzjphys.api.TrackedPhysicsConfig;
import io.kaguya.ywzjphys.client.ClientTrackedStateStore;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.registries.ForgeRegistries;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.entity.vehicle.TrackedVehicle;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;

import java.util.function.Supplier;

/**
 * 通用受管载具乘员弹药仓实时同步包：
 * 仅向车内乘员同步内部仓库备弹数量（YWZJ 客户端 {@code getStorageAmmo()} 恒为 0）。
 * 零硬编码：自动支持所有已接入 {@link YwzjPhysicsRegistry} 且拥有武器部位的载具。
 */
public record ClientCrewAmmoPacket(int entityId, int cannon, int coax, int smoke) {
    private static final ResourceLocation CREATIVE = new ResourceLocation("ywzj_vehicle", "ammo_creative");

    public static boolean supports(AbstractVehicle vehicle) {
        if (vehicle == null || !YwzjPhysicsRegistry.isManaged(vehicle)) {
            return false;
        }
        TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        return cfg != null && cfg.isEnabled();
    }

    public static boolean supports(TrackedVehicle vehicle) {
        return supports((AbstractVehicle) vehicle);
    }

    public static void sync(AbstractVehicle vehicle) {
        if (vehicle == null || !vehicle.isVehicle() || !supports(vehicle)) return;
        TrackedPhysicsConfig cfg = YwzjPhysicsRegistry.getConfig(vehicle.getVehicleId()).orElse(null);
        String gunnerPartId = cfg != null ? cfg.hud().gunnerPartId() : "turret";
        WeaponUnit turret = vehicle.getPartUnit(gunnerPartId).orElse(null) instanceof WeaponUnit w ? w : null;
        if (turret == null && !"turret".equals(gunnerPartId)) {
            turret = vehicle.getPartUnit("turret").orElse(null) instanceof WeaponUnit w ? w : null;
        }
        if (turret == null) return;

        var inventory = vehicle.getCapability(ForgeCapabilities.ITEM_HANDLER).orElse(null);
        if (inventory == null) return;
        AbstractVehicleWeapon<?> main = turret.getCurrentWeapon().orElse(null);
        AbstractVehicleWeapon<?> secondary = turret.getCurrentSecondaryWeapon().orElse(null);
        AbstractVehicleWeapon<?> grenades = turret.independentWeapons.isEmpty() ? null : turret.independentWeapons.get(0);
        int cannon = 0, coax = 0, smoke = 0;
        for (int i = 0; i < inventory.getSlots(); i++) {
            var stack = inventory.getStackInSlot(i);
            if (stack.isEmpty()) continue;
            if (CREATIVE.equals(ForgeRegistries.ITEMS.getKey(stack.getItem()))) {
                cannon = coax = smoke = -1;
                break;
            }
            if (main != null && main.isAmmoForWeapon(stack)) cannon += stack.getCount();
            if (secondary != null && secondary.isAmmoForWeapon(stack)) coax += stack.getCount();
            if (grenades != null && grenades.isAmmoForWeapon(stack)) smoke += stack.getCount();
        }
        var packet = new ClientCrewAmmoPacket(vehicle.getId(), cannon, coax, smoke);
        for (var rider : vehicle.getPassengers()) {
            if (rider instanceof ServerPlayer player) YwzjPhysNetwork.sendToPlayer(player, packet);
        }
    }

    public static void encode(ClientCrewAmmoPacket packet, FriendlyByteBuf buf) {
        buf.writeVarInt(packet.entityId);
        buf.writeVarInt(packet.cannon + 1);
        buf.writeVarInt(packet.coax + 1);
        buf.writeVarInt(packet.smoke + 1);
    }

    public static ClientCrewAmmoPacket decode(FriendlyByteBuf buf) {
        return new ClientCrewAmmoPacket(buf.readVarInt(), buf.readVarInt() - 1,
                buf.readVarInt() - 1, buf.readVarInt() - 1);
    }

    public static void handle(ClientCrewAmmoPacket packet, Supplier<NetworkEvent.Context> ctx) {
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> {
            var entry = ClientTrackedStateStore.INSTANCE.getEntry(packet.entityId);
            if (entry != null) entry.ammo = packet;
        });
        ctx.get().setPacketHandled(true);
    }
}
