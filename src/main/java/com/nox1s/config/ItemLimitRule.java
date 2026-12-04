package com.nox1s.config;

import org.bukkit.Material;

import java.util.Objects;

public record ItemLimitRule(
        String id,
        Material material,
        String displayName,
        long limit,
        boolean enabled,
        boolean usesUniqueLedger,
        boolean tagStackable,
        boolean controlCraft,
        boolean controlCrafter,
        boolean controlSmithing,
        boolean controlSmelting,
        boolean controlCreative,
        boolean controlTrading,
        boolean controlLoot,
        boolean controlMobDrops
) {
    public ItemLimitRule {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Rule id cannot be blank");
        }
        Objects.requireNonNull(material, "Material cannot be null");
        if (limit < 0) {
            throw new IllegalArgumentException("Limit cannot be negative: " + limit);
        }
        if (displayName == null || displayName.isBlank()) {
            displayName = material.name();
        }
    }
}
