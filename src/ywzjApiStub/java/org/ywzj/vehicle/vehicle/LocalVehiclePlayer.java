package org.ywzj.vehicle.vehicle;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.PartUnit;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

public class LocalVehiclePlayer {
    public static LocalVehiclePlayer instance = new LocalVehiclePlayer();
    public float cameraAimRotX;
    public float cameraAimRotY;
    public float cameraAimRotZ;
    public float cameraAimRotXO;
    public float cameraAimRotYO;
    public float cameraAimRotZO;
    public boolean lostControl;
    public float playerLerpSteps;
    public float playerLerpXRot;
    public float playerLerpYRot;
    public double aimLocationDistance;
    public boolean outOfRangeFinding;
    public boolean thermalImaging;
    public AbstractVehicle.Seat seat;
    public AbstractVehicle vehicle;
    public ViewType viewType = ViewType.THIRD_PERSON;

    public enum ViewType {
        THIRD_PERSON, SCOPE, OPERATOR
    }

    public Player getPlayer() { return null; }
    public boolean onVehicle() { return false; }
    public WeaponUnit getWeaponUnit() { return null; }
    public void switchViewType(ViewType toViewType) {}
    public Vec3 cameraPosition(PartUnit<?> partUnit, float partialTick) { return Vec3.ZERO; }
    public org.joml.Quaternionf cameraRotation() { return new org.joml.Quaternionf(); }
    public org.joml.Quaternionf cameraRotationO() { return new org.joml.Quaternionf(); }
    private void tickAim() {}
    public boolean handlePlayerTurn(double pYRot, double pXRot) { return false; }
    public void thirdPersonCameraAimAt(Vec3 worldPos, AbstractVehicle vehicle) {}
    public Vec3 scopeAimPos() { return Vec3.ZERO; }
    public Vec3 freeAimPos() { return Vec3.ZERO; }
    public Vec3 cameraDirection(float partialTick) { return Vec3.ZERO; }
    public Vec3 cameraAimHit(float partialTick) { return null; }
}
