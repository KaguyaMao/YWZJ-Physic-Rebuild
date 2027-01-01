package org.ywzj.vehicle.custom.weapon.data;

import net.minecraft.resources.ResourceLocation;

public class BaseVehicleWeaponData {
    public static class Reload {
        public int getTime() { return 0; }
    }

    public ResourceLocation getWeaponId() { return null; }
    public String getName() { return ""; }
    public Float getCaliber() { return null; }
    public float getVelocity() { return 0f; }
    public float getDamage() { return 0f; }
    public float getRecoil() { return 0f; }
    public int getMaxCapacity() { return 1; }
    public long getShootInterval() { return 0L; }
    public Reload getReload() { return null; }
}
