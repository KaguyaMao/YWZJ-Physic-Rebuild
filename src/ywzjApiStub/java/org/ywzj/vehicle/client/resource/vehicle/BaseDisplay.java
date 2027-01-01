package org.ywzj.vehicle.client.resource.vehicle;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;

import java.util.Collections;
import java.util.Map;

public class BaseDisplay {
    public ResourceLocation getDisplayId() {
        return null;
    }

    public ResourceLocation getModelPath() {
        return null;
    }

    public ResourceLocation getTexture() {
        return null;
    }

    public VehicleBedrockModel getModel() {
        return null;
    }

    public Map<String, SoundEvent> getSoundEvents() {
        return Collections.emptyMap();
    }
}
