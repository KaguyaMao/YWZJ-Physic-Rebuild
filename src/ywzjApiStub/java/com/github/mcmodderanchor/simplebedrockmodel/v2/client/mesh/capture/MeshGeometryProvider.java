package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh.capture;

@FunctionalInterface
public interface MeshGeometryProvider {
    boolean capture(GeometryCollector collector);
}
