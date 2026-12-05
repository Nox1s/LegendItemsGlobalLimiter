package com.nox1s.model;

import com.nox1s.config.ItemLimitRule;

public record MaterialQuotaView(
        ItemLimitRule rule,
        long onlinePlayersCount,
        long offlinePlayersCount,
        long loadedChunksCount,
        long unloadedChunksCount,
        long pendingReserved,
        long effectiveTotal,
        long remaining
) {
}
