package org.ywzj.vehicle.vehicle.part;

import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

public class RotatableUnit<T> extends PartUnit<T> {
    protected float xAimRot;
    protected float yAimRot;
    protected float xRot;
    protected float yRot;
    public float xRotO;
    public float yRotO;
    public float xRotSpeed;
    public float yRotSpeed;
    public float xRotMax;
    public float xRotMin;
    public float yRotMax;
    public float yRotMin;
    protected void tickRot() {}
    public void updateRot() {}
    public float getXAimRot() { return xAimRot; }
    public void setXAimRot(float v) { this.xAimRot = v; }
    public float getYAimRot() { return yAimRot; }
    public void setYAimRot(float v) { this.yAimRot = v; }
    public float getXRot() { return xRot; }
    public void setXRot(float v) { this.xRot = v; }
    public float getYRot() { return yRot; }
    public void setYRot(float v) { this.yRot = v; }
    public float getViewXRot(float partialTick) { return xRot; }
    public float getViewYRot(float partialTick) { return yRot; }
    public float getXRotSpeed() { return xRotSpeed; }
    public void setXRotSpeed(float v) { this.xRotSpeed = v; }
    public float getYRotSpeed() { return yRotSpeed; }
    public void setYRotSpeed(float v) { this.yRotSpeed = v; }
    public Vec2 aimRot(Vec3 target) { return Vec2.ZERO; }
    public Vec3 worldVec(float x, float y) { return Vec3.ZERO; }
    public Vec3 worldVec() { return Vec3.ZERO; }
}
