package com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime;

import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Matrix4f;

public class BoneTreeInstance {
    public BoneState getBone(String name) { return null; }
    public BoneState getBone(int index) { return null; }
    public BoneState[] getBoneIndexes() { return new BoneState[0]; }
    public int boneCount() { return 0; }
    public void resetPose() {}
    public Matrix4f getGlobalTransform(int index) { return new Matrix4f(); }
    public void mulGlobalTransform(PoseStack poseStack, int index) {}
    public void mulParentGlobalTransform(PoseStack poseStack, int index) {}
}
