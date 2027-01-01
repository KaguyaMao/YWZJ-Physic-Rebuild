package org.ywzj.vehicle.vehicle.weapon;

import org.ywzj.vehicle.custom.weapon.data.BaseVehicleWeaponData;

import java.util.List;

public class VehicleMultiWeapons extends AbstractVehicleWeapon<BaseVehicleWeaponData> {
    public AbstractVehicleWeapon<?> getSelectedWeapon() { return null; }
    public int getSelectedIndex() { return 0; }
    public List<AbstractVehicleWeapon<?>> getSubWeapons() { return List.of(); }
}
