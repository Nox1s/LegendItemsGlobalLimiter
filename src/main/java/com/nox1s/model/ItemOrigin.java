package com.nox1s.model;

public enum ItemOrigin {
    LEGACY,
    TRACKED;

    public static ItemOrigin fromString(String raw) {
        if (raw == null) {
            return LEGACY;
        }
        return switch (raw.trim().toUpperCase()) {
            case "TRACKED", "NEW" -> TRACKED;
            default -> LEGACY;
        };
    }
}
