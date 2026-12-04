package com.nox1s.model;

import org.bukkit.Material;

import java.util.Objects;
import java.util.UUID;

public record TrackedItemRecord(
        UUID instanceId,
        Material material,
        ItemOrigin origin,
        AcquisitionSource source,
        UUID creatorUuid,
        String creatorName,
        long createdAt,
        long lastSeenAt,
        String lastHolder
) {
    public TrackedItemRecord {
        Objects.requireNonNull(instanceId, "instanceId cannot be null");
        Objects.requireNonNull(material, "material cannot be null");
        origin = origin == null ? ItemOrigin.LEGACY : origin;
        source = source == null ? AcquisitionSource.DISCOVERED : source;
        creatorName = (creatorName == null || creatorName.isBlank()) ? "system" : creatorName;
        lastHolder = (lastHolder == null || lastHolder.isBlank()) ? "unknown" : lastHolder;
    }

    public TrackedItemRecord withSeen(long timestamp, String holder) {
        return new TrackedItemRecord(
                instanceId,
                material,
                origin,
                source,
                creatorUuid,
                creatorName,
                createdAt,
                timestamp,
                holder == null || holder.isBlank() ? this.lastHolder : holder
        );
    }
}
