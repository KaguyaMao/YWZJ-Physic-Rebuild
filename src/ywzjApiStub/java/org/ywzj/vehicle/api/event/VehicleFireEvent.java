package org.ywzj.vehicle.api.event;

import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.eventbus.api.Event;
import org.jetbrains.annotations.Nullable;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;

public abstract class VehicleFireEvent extends Event {
    public AbstractVehicle getVehicle() { return null; }
    public AbstractVehicleWeapon<?> getWeapon() { return null; }
    public boolean isClientSide() { return false; }
    @Nullable public LivingEntity getOperator() { return null; }
    public static class Post extends VehicleFireEvent {}
}
