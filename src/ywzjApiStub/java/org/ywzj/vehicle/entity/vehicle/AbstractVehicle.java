package org.ywzj.vehicle.entity.vehicle;

import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.ywzj.vehicle.entity.ContainerCraft;
import org.ywzj.vehicle.vehicle.PhysicsEngine;
import org.ywzj.vehicle.vehicle.control.ControlUnit;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.SuspensionUnit;

import java.util.List;

public abstract class AbstractVehicle extends ContainerCraft {
    public static class Seat {
        public final Integer seatIndex;
        public final PartUnit<?> partUnit;
        public Integer passengerId = -1;

        public Seat(Integer seatIndex, PartUnit<?> partUnit) {
            this.seatIndex = seatIndex;
            this.partUnit = partUnit;
        }
    }

    public org.ywzj.vehicle.vehicle.pojo.EnergyInfo energyInfo;
    public List<Seat> seats = List.of();
    public final ControlUnit controlUnit = new ControlUnit();
    public Vec3 centerOffset = Vec3.ZERO;
    public PhysicsEngine physicsEngine;
    public float zRot;
    public float zRotO;
    public long lastRenderTime;

    protected AbstractVehicle(EntityType<?> type, Level level) {
        super(type, level);
    }

    public ResourceLocation getVehicleId() { return null; }
    public ResourceLocation getDisplayId() { return null; }
    public LivingEntity getDriver() { return null; }
    public boolean hasPower() { return true; }
    public float getPower() { return 100f; }
    public void setPower(float power) {}
    public float getEnergy() { return 0f; }
    public void setEnergy(float energy) {}
    public boolean isEngineOn() { return false; }
    public void toggleEngine(Boolean on) {}
    public void setEngineSpeed(float speed) {}
    public float getEngineSpeed() { return 0f; }
    public net.minecraft.sounds.SoundEvent getEngineStartSound() { return null; }
    public net.minecraft.sounds.SoundEvent getEngineStopSound() { return null; }
    public net.minecraft.sounds.SoundEvent getEngineIdleSound() { return null; }
    public net.minecraft.sounds.SoundEvent getEngineRunSound() { return null; }
    public boolean isDestroyed() { return false; }
    public List<PartUnit<?>> getPartUnits() { return List.of(); }
    public java.util.Optional<PartUnit<?>> getPartUnit(String id) { return java.util.Optional.empty(); }
    public java.util.Map<String, Object> getDecorationUnits() { return java.util.Map.of(); }
    public List<SuspensionUnit<?>> getSuspensionUnits() { return List.of(); }
    public void updateOBBs() {}
    public void afterVehicleRot(float dxRot, float dyRot, float dzRot) {}
    public PartUnit<?> getOwnOperatorUnit(LivingEntity entity) { return null; }
    public void toggleViewZoom() {}
    public float getZRot() { return zRot; }
    public void setZRot(float rot) { this.zRot = rot; }
    public Quaternionf rotYXZ(float partialTick) { return new Quaternionf(); }
    public Quaternionf rotYXZ() { return new Quaternionf(); }
    public Vec3 position(float partialTick) { return position(); }
    public BakedModelInstance getVehicleModelInstance() { return null; }
    protected Vec3 tickMove() { return Vec3.ZERO; }
    protected void tickPosAndRot() {}
    public void aiStep() {}
    @Override public void tick() { super.tick(); }
    @Override protected void addAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}
    @Override protected void readAdditionalSaveData(net.minecraft.nbt.CompoundTag tag) {}
}
