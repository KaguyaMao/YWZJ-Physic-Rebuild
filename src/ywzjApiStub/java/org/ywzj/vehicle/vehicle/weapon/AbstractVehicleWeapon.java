package org.ywzj.vehicle.vehicle.weapon;

import net.minecraft.network.chat.Component;
import org.ywzj.vehicle.custom.weapon.data.BaseVehicleWeaponData;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;
import org.ywzj.vehicle.vehicle.part.WeaponUnit;

public abstract class AbstractVehicleWeapon<T extends BaseVehicleWeaponData> {
    protected AbstractVehicle vehicle;
    protected int reloadTime;

    public T getData() { return null; }
    public WeaponUnit getWeaponUnit() { return null; }
    public AbstractVehicle getVehicle() { return vehicle; }
    public boolean doClientShoot() { return false; }
    protected void setReloadTime(int reloadTime) { this.reloadTime = reloadTime; }
    public int getReloadTime() { return reloadTime; }
    public int getRemainAmmo() { return 0; }
    public int getMaxCapacity() { return 1; }
    public boolean isAmmoForWeapon(net.minecraft.world.item.ItemStack stack) { return false; }
    public int getStorageAmmo() { return 0; }
    public boolean isReloading() { return reloadTime > 0; }
    public boolean isCoolingDown() { return false; }
    public long getShootInterval() { return 0L; }
    public Component getDisplayName() { return Component.empty(); }
}
