package com.nox1s.model;

import org.bukkit.Material;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

public record ChunkHoldingSnapshot(
        ChunkKey chunk,
        Map<Material, Long> counts,
        long updatedAt
) {
    public ChunkHoldingSnapshot {
        Objects.requireNonNull(chunk, "chunk cannot be null");
        Map<Material, Long> copy = new EnumMap<>(Material.class);
        if (counts != null) {
            counts.forEach((mat, val) -> {
                if (mat != null && val != null && val > 0) {
                    copy.put(mat, val);
                }
            });
        }
        counts = Collections.unmodifiableMap(copy);
    }

    public long countFor(Material material) {
        return counts.getOrDefault(material, 0L);
    }
}
