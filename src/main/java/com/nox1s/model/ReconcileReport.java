package com.nox1s.model;

public record ReconcileReport(
        int rulesChecked,
        long trimmedTrackedItems,
        long duplicatesRemoved,
        long newlyRegisteredLegacy
) {
}
