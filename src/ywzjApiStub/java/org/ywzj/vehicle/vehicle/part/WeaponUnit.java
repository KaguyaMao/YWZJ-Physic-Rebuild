package org.ywzj.vehicle.vehicle.part;

import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.custom.part.data.WeaponUnitData;
import org.ywzj.vehicle.vehicle.weapon.AbstractVehicleWeapon;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class WeaponUnit extends RotatableUnit<WeaponUnitData> {
    public final List<AbstractVehicleWeapon<?>> weapons = new ArrayList<>();
    public final List<AbstractVehicleWeapon<?>> secondaryWeapons = new ArrayList<>();
    public final List<AbstractVehicleWeapon<?>> fullSalvoWeapons = new ArrayList<>();
    public final List<AbstractVehicleWeapon<?>> independentWeapons = new ArrayList<>();
    public boolean rotByAim = true;
    public Vec3 weaponHitPosO;
    public Vec3 weaponHitPos;
    public double weaponHitRange;

    public WeaponUnitData.FiringMode getFiringMode() { return WeaponUnitData.FiringMode.SINGLE; }
    public Optional<AbstractVehicleWeapon<?>> getCurrentWeapon() { return Optional.empty(); }
    public Optional<AbstractVehicleWeapon<?>> getCurrentSecondaryWeapon() { return Optional.empty(); }
    public int getCurrentWeaponIndex() { return 0; }
    public List<AbstractVehicleWeapon<?>> getIndexedWeapons() { return weapons; }
    public boolean withThermalImager() { return false; }
    public boolean withStabilizer() { return false; }
    public WeaponUnitData.OpticalSightType getOpticalSightType() { return WeaponUnitData.OpticalSightType.NONE; }
    public float getZoom() { return 1.0f; }
    public void switchZoom() {}
    public void fireControlLock() {}
    public void aim(Vec3 worldPos) {}
    public Vec3 worldPivotPosition() { return Vec3.ZERO; }
    public Vec3 worldOpticalSightPosition(float partialTick) { return Vec3.ZERO; }
}
