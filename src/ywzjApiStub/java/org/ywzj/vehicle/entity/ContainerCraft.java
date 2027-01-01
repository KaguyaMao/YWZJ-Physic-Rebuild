package org.ywzj.vehicle.entity;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;

public abstract class ContainerCraft extends Entity {
    protected double lerpX;
    protected double lerpY;
    protected double lerpZ;
    protected int lerpSteps;

    protected ContainerCraft(EntityType<?> type, Level level) {
        super(type, level);
    }

    @Override
    public void lerpTo(double x, double y, double z, float yRot, float xRot, int steps, boolean teleport) {
        this.lerpX = x;
        this.lerpY = y;
        this.lerpZ = z;
        this.lerpSteps = steps;
    }

    public float getHealth() { return 100f; }
    public void setHealth(float health) {}
    public float getMaxHealth() { return 100f; }
    public void setMaxHealth(float maxHealth) {}
}
