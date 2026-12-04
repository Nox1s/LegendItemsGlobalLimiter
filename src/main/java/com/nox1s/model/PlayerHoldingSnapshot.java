package com.nox1s.model;

import org.bukkit.Material;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record PlayerHoldingSnapshot(
        UUID playerUuid,
        String playerName,
        Map<Material, Long> stackableCounts,
        long updatedAt
) {
    public PlayerHoldingSnapshot {
        Objects.requireNonNull(playerUuid, "playerUuid cannot be null");
        playerName = playerName == null ? "unknown" : playerName;
        Map<Material, Long> copy = new EnumMap<>(Material.class);
        if (stackableCounts != null) {
            stackableCounts.forEach((mat, val) -> {
                if (mat != null && val != null && val > 0) {
                    copy.put(mat, val);
                }
            });
        }
        stackableCounts = Collections.unmodifiableMap(copy);
    }

    public long countFor(Material material) {
        return stackableCounts.getOrDefault(material, 0L);
    }
}
