package org.ywzj.vehicle.entity.weapon;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.ywzj.vehicle.entity.vehicle.AbstractVehicle;

public class BulletEntity extends AmmoEntity {
    public BulletEntity(EntityType<? extends Projectile> type, Level level) {
        super(type, level);
    }

    public void shoot(AbstractVehicle vehicle, Component name, Vec3 pos, float xRot, float yRot, float velocity, float inaccuracy, LivingEntity shooter) {}

    public void tickMove() {}

    public Vec3 getStartPos() {
        return Vec3.ZERO;
    }

    public void setDamage(float damage) {}

    public float getDamage() {
        return 0.0f;
    }

    @Override
    public float getCaliber() {
        return 0.0f;
    }
}
