package com.nox1s.model;

public record ReconcileReport(
        int rulesChecked,
        long trimmedItems,
        long duplicatesRemoved
) {
}
