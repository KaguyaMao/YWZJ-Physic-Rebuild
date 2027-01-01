package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh;

public enum MeshDrawResult {
    DRAWN,
    DRAWN_PREVIOUS,
    PENDING,
    UNSUPPORTED;

    public boolean owned() { return this == DRAWN || this == DRAWN_PREVIOUS; }
    public boolean drawn() { return this == DRAWN || this == DRAWN_PREVIOUS; }
    public boolean usedPrevious() { return this == DRAWN_PREVIOUS; }
}
