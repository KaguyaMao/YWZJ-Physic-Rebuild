package org.ywzj.vehicle.vehicle.control;

import net.minecraft.world.entity.LivingEntity;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public class ControlUnit {
    public boolean holdGear;
    public boolean forward;
    public boolean backward;
    public boolean left;
    public boolean right;
    public boolean up;
    public boolean down;
    public boolean leftYaw;
    public boolean rightYaw;
    public boolean functionalUp;
    public boolean functionalDown;
    public boolean functionalLeft;
    public boolean functionalRight;
    public float xRot;
    public boolean xRotKeep;
    public float yRot;
    public boolean yRotKeep;

    public ControlUnit() {}
    public ControlUnit(AbstractVehicle vehicle) {}
    public void reset() {}
    public void update(ControlUnit other) {}
    public LivingEntity getOperator() { return null; }
}
