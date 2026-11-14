package com.nox1s.limiter;

import org.bukkit.Material;

public record LimitRule(String key, Material material, long limit) {
    public LimitRule {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Rule key must not be blank");
        }
        if (material == null || !material.isItem()) {
            throw new IllegalArgumentException("Material must be an item");
        }
        if (limit < 0) {
            throw new IllegalArgumentException("Limit must not be negative");
        }
    }
}
