package com.nox1s.config;

import org.bukkit.Bukkit;
import org.bukkit.Material;

import java.util.Locale;

public final class MaterialResolver {
    private MaterialResolver() {
    }

    public static Material resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim();
        if (normalized.regionMatches(true, 0, "minecraft:", 0, 10)) {
            normalized = normalized.substring(10);
        }
        normalized = normalized.replace('-', '_').replace(' ', '_').toUpperCase(Locale.ROOT);
        try {
            return Material.valueOf(normalized);
        } catch (IllegalArgumentException ignored) {
            return Bukkit.getServer() != null ? Material.matchMaterial(raw.trim()) : null;
        }
    }
}
