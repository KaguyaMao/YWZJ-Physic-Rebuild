package org.ywzj.vehicle.vehicle;

import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public class PhysicsEngine {
    public final AbstractVehicle vehicle;
    public PhysicsEngine(AbstractVehicle vehicle) { this.vehicle = vehicle; }
    public void tick(Vec3 force) {}
}
