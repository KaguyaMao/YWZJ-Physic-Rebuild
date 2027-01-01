package org.ywzj.vehicle.entity.weapon;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public abstract class AmmoEntity extends Projectile {
    public AbstractVehicle vehicle;
    public Component name;
    public int life;
    public float headShot;
    public float damage;
    private boolean discard;

    public AmmoEntity(EntityType<? extends Projectile> type, Level level, ResourceLocation weaponId) {
        super(type, level);
    }

    protected AmmoEntity(EntityType<? extends Projectile> type, Level level) {
        super(type, level);
    }

    @Override
    protected void defineSynchedData() {}

    protected void tickHit() {}

    public ResourceLocation getWeaponId() {
        return null;
    }

    public void setWeaponId(ResourceLocation weaponId) {}

    public float getCaliber() {
        return 0.0f;
    }
}
