package com.github.mcmodderanchor.simplebedrockmodel.v2.client.mesh;

public record MeshFlushStats(
        int queuedItems,
        int drawnParts,
        int materialSetups,
        int bufferBinds,
        int discardedItems
) {}
