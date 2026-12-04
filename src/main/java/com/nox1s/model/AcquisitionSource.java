package com.nox1s.model;

public enum AcquisitionSource {
    CRAFT,
    CRAFTER,
    SMITHING,
    SMELTING,
    CREATIVE,
    TRADING,
    LOOT,
    VAULT,
    MOB_DROP,
    DISCOVERED,
    API;

    public static AcquisitionSource fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return DISCOVERED;
        }
        try {
            return AcquisitionSource.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return DISCOVERED;
        }
    }
}
