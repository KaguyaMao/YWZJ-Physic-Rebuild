package com.github.mcmodderanchor.simplebedrockmodel.v2.common.model.runtime;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public class BoneState {
    public float x;
    public float y;
    public float z;
    public final Quaternionf rotation = new Quaternionf();
    public final Vector3f rotationInEuler = new Vector3f();
    public float xScale = 1f;
    public float yScale = 1f;
    public float zScale = 1f;
    public boolean visible = true;
    public boolean illuminated = false;
    public String name() { return ""; }
    public int index() { return 0; }
    public Matrix4f getGlobalTransform(BoneTreeInstance tree) { return new Matrix4f(); }
}
