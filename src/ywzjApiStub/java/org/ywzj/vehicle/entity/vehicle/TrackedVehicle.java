package org.ywzj.vehicle.entity.vehicle;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

public class TrackedVehicle extends AbstractVehicle {
    public static EntityDataAccessor<Float> FORWARD_SPEED;
    public static EntityDataAccessor<Float> TURN_SPEED;

    public TrackedVehicle(EntityType<? extends AbstractVehicle> type, Level level) {
        super(type, level);
    }
    public float getForwardSpeed() { return 0f; }
    public float getTurnSpeed() { return 0f; }
    @Override protected Vec3 tickMove() { return Vec3.ZERO; }
    @Override protected void defineSynchedData() {}
    @Override protected void readAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}
    @Override protected void addAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}
}
