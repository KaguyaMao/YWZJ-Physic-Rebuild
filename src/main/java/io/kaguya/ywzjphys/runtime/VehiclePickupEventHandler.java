package io.kaguya.ywzjphys.runtime;

import io.kaguya.ywzjphys.YwzjPhysicRebuildMod;
import io.kaguya.ywzjphys.api.YwzjAddonVehicleRegistry;
import io.kaguya.ywzjphys.registry.YwzjPhysicsRegistry;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.HasCustomInventoryScreen;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.registries.ForgeRegistries;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

/**
 * 受管载具车外右键交互处理器：
 * 1) 手持任意 YWZJ 弹药物品（{@code org.ywzj.vehicle.item.AmmoItem}，含创造弹药箱、炮弹、机枪弹、烟幕弹等）
 *    右键受管载具（无论是否蹲下），直接将弹药装入载具内部 54 格仓库，绝不误上车或误收车；
 *    若仓库已满或已含创造弹药箱，则直接打开载具仓库界面方便整理。
 * 2) 蹲下（Shift）+ 空手或持普通非工具/非弹药物品右键空载受管载具时，
 *    将载具仓库内物品安全退回玩家，销毁 Rapier 多体刚体与局部地形，并将载具召唤物品收回玩家背包。
 * 严格遵循隔离原则：绝不拦截任何未接管的 {@code ywzj_vehicle:*} 原版载具。
 */
public final class VehiclePickupEventHandler {
    public static final VehiclePickupEventHandler INSTANCE = new VehiclePickupEventHandler();

    private static final ResourceLocation YWZJ_AMMO_CREATIVE_ID =
            new ResourceLocation("ywzj_vehicle", "ammo_creative");

    private VehiclePickupEventHandler() {}

    @SubscribeEvent(priority = EventPriority.HIGH)
    public void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (event.getHand() != InteractionHand.MAIN_HAND) {
            return;
        }
        Player player = event.getEntity();
        if (player == null) {
            return;
        }
        if (!(event.getTarget() instanceof AbstractVehicle vehicle)) {
            return;
        }
        if (!YwzjPhysicsRegistry.isManaged(vehicle) || vehicle.isDestroyed() || vehicle.isRemoved()) {
            return;
        }

        ItemStack held = player.getItemInHand(InteractionHand.MAIN_HAND);

        // 1) 手持 YWZJ 弹药物品右键受管载具（站立或蹲下均可）：直接装填进载具弹药仓，绝不误收车或误上车
        if (!held.isEmpty() && isYwzjAmmoItem(held.getItem())) {
            if (!event.getLevel().isClientSide()) {
                handleQuickLoadAmmo(player, vehicle, held);
            }
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
            return;
        }

        // 2) 以下仅处理蹲下右键收回载具
        if (!player.isShiftKeyDown()) {
            return;
        }
        // 不拦截手持 YWZJ 专用维修/油桶/改装工具物品时的交互
        if (!held.isEmpty() && isYwzjVehicleTool(held.getItem())) {
            return;
        }

        if (!vehicle.getPassengers().isEmpty()) {
            if (!event.getLevel().isClientSide()) {
                player.displayClientMessage(Component.translatable("ywzj_physic_rebuild.pickup.occupied"), true);
            }
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
            return;
        }

        ResourceLocation vehicleId = vehicle.getVehicleId();
        if (vehicleId == null) {
            return;
        }

        if (!event.getLevel().isClientSide()) {
            // 收回前将载具仓库里的弹药和物品退回玩家背包（满时掉落），避免损失
            returnVehicleStorageItems(player, vehicle);

            ItemStack spawnStack = createVehicleSpawnStack(vehicleId);
            if (!spawnStack.isEmpty()) {
                giveOrDrop(player, spawnStack);
            }
            event.getLevel().playSound(
                    null,
                    vehicle.getX(),
                    vehicle.getY() + 0.8,
                    vehicle.getZ(),
                    SoundEvents.ITEM_PICKUP,
                    SoundSource.PLAYERS,
                    0.85f,
                    0.95f
            );
            ServerPhysicsWorldManager.INSTANCE.removeVehicle(vehicle);
            vehicle.discard();
            YwzjPhysicRebuildMod.LOGGER.info(
                    "[YWZJ-Physic-Rebuild] Player {} picked up managed vehicle {} (id={}).",
                    player.getScoreboardName(), vehicleId, vehicle.getId()
            );
        }

        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
    }

    private static void handleQuickLoadAmmo(Player player, AbstractVehicle vehicle, ItemStack held) {
        IItemHandler handler = vehicle.getCapability(ForgeCapabilities.ITEM_HANDLER).orElse(null);
        if (handler == null) {
            if (vehicle instanceof HasCustomInventoryScreen inv) {
                inv.openCustomInventoryScreen(player);
            }
            return;
        }

        ResourceLocation itemKey = ForgeRegistries.ITEMS.getKey(held.getItem());
        boolean isCreativeAmmo = YWZJ_AMMO_CREATIVE_ID.equals(itemKey);
        if (isCreativeAmmo && containsItem(handler, held.getItem())) {
            player.displayClientMessage(
                    Component.translatable("ywzj_physic_rebuild.ammo.already_creative"),
                    true
            );
            if (vehicle instanceof HasCustomInventoryScreen inv) {
                inv.openCustomInventoryScreen(player);
            }
            return;
        }

        ItemStack toInsert = held.copy();
        if (isCreativeAmmo) {
            toInsert.setCount(1);
        }
        int attempted = toInsert.getCount();
        ItemStack remainder = ItemHandlerHelper.insertItemStacked(handler, toInsert, false);
        int inserted = attempted - remainder.getCount();

        if (inserted > 0) {
            if (!player.getAbilities().instabuild) {
                held.shrink(inserted);
            }
            if (vehicle instanceof Container container) {
                container.setChanged();
            }
            vehicle.level().playSound(
                    null,
                    vehicle.getX(),
                    vehicle.getY() + 1.0,
                    vehicle.getZ(),
                    SoundEvents.ARMOR_EQUIP_IRON,
                    SoundSource.PLAYERS,
                    0.95f,
                    0.92f
            );
            player.displayClientMessage(
                    Component.translatable("ywzj_physic_rebuild.ammo.loaded", held.getHoverName(), inserted),
                    true
            );
        } else {
            player.displayClientMessage(
                    Component.translatable("ywzj_physic_rebuild.ammo.storage_full"),
                    true
            );
            if (vehicle instanceof HasCustomInventoryScreen inv) {
                inv.openCustomInventoryScreen(player);
            }
        }
    }

    private static boolean containsItem(IItemHandler handler, Item item) {
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack stack = handler.getStackInSlot(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                return true;
            }
        }
        return false;
    }

    private static void returnVehicleStorageItems(Player player, AbstractVehicle vehicle) {
        if (!(vehicle instanceof Container container)) {
            return;
        }
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (!stack.isEmpty()) {
                giveOrDrop(player, stack.copy());
                container.setItem(i, ItemStack.EMPTY);
            }
        }
        container.setChanged();
    }

    private static void giveOrDrop(Player player, ItemStack stack) {
        if (!player.getInventory().add(stack)) {
            player.drop(stack, false);
        }
    }

    private static boolean isYwzjAmmoItem(Item item) {
        for (Class<?> cls = item.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            if ("org.ywzj.vehicle.item.AmmoItem".equals(cls.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isYwzjVehicleTool(Item item) {
        for (Class<?> cls = item.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            if ("org.ywzj.vehicle.item.VehicleItem".equals(cls.getName())) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack createVehicleSpawnStack(ResourceLocation vehicleId) {
        Item spawnItem = ForgeRegistries.ITEMS.getValue(YwzjAddonVehicleRegistry.YWZJ_VEHICLE_SPAWN_ITEM_ID);
        if (spawnItem == null || spawnItem == Items.AIR) {
            return ItemStack.EMPTY;
        }
        return YwzjAddonVehicleRegistry.createSpawnStack(vehicleId);
    }
}
