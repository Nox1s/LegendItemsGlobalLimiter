package com.nox1s.model;

import com.nox1s.config.ItemLimitRule;

public record MaterialQuotaView(
        ItemLimitRule rule,
        long activeTracked,
        long activeLegacy,
        long onlineStackable,
        long offlineStackable,
        long worldStackable,
        long pendingReserved,
        long effectiveTotal,
        long remaining
) {
}
