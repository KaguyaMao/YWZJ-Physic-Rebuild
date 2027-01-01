package org.ywzj.vehicle.audio;

import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.phys.Vec3;

public class VehicleSound {
    public VehicleSound(
            SoundEvent sound,
            Vec3 offset,
            float volume,
            float scale,
            float pitch,
            boolean looping,
            int fadeTicks,
            boolean fadeIn,
            boolean fadeOut,
            int entityId
    ) {}

    public void play() {}
    public void stop() {}
}
