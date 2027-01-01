package com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.baked;

import com.github.mcmodderanchor.simplebedrockmodel.v1.common.resource.pojo.BedrockModelPOJO;
import com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime.BakedModelInstance;

public class BakedBedrockModel {
    public static BakedBedrockModel bake(BedrockModelPOJO pojo) {
        return new BakedBedrockModel();
    }

    public BakedModelInstance createInstance() {
        return new BakedModelInstance();
    }

    public int getIndex(String boneName) {
        return -1;
    }
}
