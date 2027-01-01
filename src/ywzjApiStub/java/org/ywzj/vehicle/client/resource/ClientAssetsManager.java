package org.ywzj.vehicle.client.resource;

import com.github.mcmodderanchor.simplebedrockmodel.v1.common.resource.pojo.BedrockModelPOJO;
import net.minecraft.resources.ResourceLocation;
import org.ywzj.vehicle.client.resource.vehicle.BaseDisplay;
import org.ywzj.vehicle.client.resource.vehicle.VehicleDisplay;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;

public enum ClientAssetsManager {
    INSTANCE;

    public Map<ResourceLocation, BedrockModelPOJO> getModels() {
        return Collections.emptyMap();
    }

    public Optional<BedrockModelPOJO> getModel(ResourceLocation modelId) {
        return Optional.empty();
    }

    public Optional<VehicleDisplay<?, ?>> getVehicleDisplay(ResourceLocation displayId) {
        return Optional.empty();
    }

    public Optional<BaseDisplay> getWeaponDisplay(ResourceLocation weaponId) {
        return Optional.empty();
    }
}
