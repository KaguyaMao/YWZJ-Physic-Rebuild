package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh;

public enum MeshSubmitResult {
    QUEUED,
    QUEUED_PREVIOUS,
    PENDING,
    UNSUPPORTED;

    public boolean owned() { return this == QUEUED || this == QUEUED_PREVIOUS; }
    public boolean hasMesh() { return this == QUEUED || this == QUEUED_PREVIOUS; }
    public boolean usedPrevious() { return this == QUEUED_PREVIOUS; }
}
