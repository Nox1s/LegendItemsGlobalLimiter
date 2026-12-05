package com.nox1s.model;

import java.util.Objects;

public record ChunkKey(String worldName, int x, int z) {
    public ChunkKey {
        Objects.requireNonNull(worldName, "worldName cannot be null");
    }
}
