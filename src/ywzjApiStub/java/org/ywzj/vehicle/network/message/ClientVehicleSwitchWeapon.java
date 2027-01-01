package org.ywzj.vehicle.network.message;

public record ClientVehicleSwitchWeapon(
        int vehicleEntityId,
        WeaponSwitchType switchType,
        boolean next
) {
    public enum WeaponSwitchType {
        PRIMARY,
        SECONDARY,
        MULTI
    }
}
