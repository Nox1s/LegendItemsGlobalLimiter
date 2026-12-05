package com.nox1s.service;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.model.ChunkHoldingSnapshot;
import com.nox1s.model.ChunkKey;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import org.bukkit.Material;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class QuotaCalculator {
    private QuotaCalculator() {
    }

    public static MaterialQuotaView compute(
            ItemLimitRule rule,
            Map<UUID, PlayerHoldingSnapshot> onlinePlayerHoldings,
            Map<UUID, PlayerHoldingSnapshot> offlinePlayerHoldings,
            Map<ChunkKey, ChunkHoldingSnapshot> loadedChunkHoldings,
            Map<ChunkKey, ChunkHoldingSnapshot> unloadedChunkHoldings,
            long pendingReserved
    ) {
        Material material = rule.material();
        long safePending = Math.max(0L, pendingReserved);

        long online = 0L;
        Set<UUID> onlineIds = onlinePlayerHoldings == null ? Set.of() : onlinePlayerHoldings.keySet();
        if (onlinePlayerHoldings != null) {
            for (PlayerHoldingSnapshot snap : onlinePlayerHoldings.values()) {
                online += Math.max(0L, snap.countFor(material));
            }
        }

        long offline = 0L;
        if (offlinePlayerHoldings != null) {
            for (Map.Entry<UUID, PlayerHoldingSnapshot> entry : offlinePlayerHoldings.entrySet()) {
                if (!onlineIds.contains(entry.getKey())) {
                    offline += Math.max(0L, entry.getValue().countFor(material));
                }
            }
        }

        long loaded = 0L;
        Set<ChunkKey> loadedKeys = loadedChunkHoldings == null ? Set.of() : loadedChunkHoldings.keySet();
        if (loadedChunkHoldings != null) {
            for (ChunkHoldingSnapshot snap : loadedChunkHoldings.values()) {
                loaded += Math.max(0L, snap.countFor(material));
            }
        }

        long unloaded = 0L;
        if (unloadedChunkHoldings != null) {
            for (Map.Entry<ChunkKey, ChunkHoldingSnapshot> entry : unloadedChunkHoldings.entrySet()) {
                if (!loadedKeys.contains(entry.getKey())) {
                    unloaded += Math.max(0L, entry.getValue().countFor(material));
                }
            }
        }

        long effective = online + offline + loaded + unloaded + safePending;
        long remaining = Math.max(0L, rule.limit() - effective);

        return new MaterialQuotaView(
                rule,
                online,
                offline,
                loaded,
                unloaded,
                safePending,
                effective,
                remaining
        );
    }

    public static int computeMaxShiftCraftAmount(int[] nonEmptyMatrixStackAmounts, int recipeOutputAmount) {
        if (recipeOutputAmount <= 0 || nonEmptyMatrixStackAmounts == null || nonEmptyMatrixStackAmounts.length == 0) {
            return 0;
        }
        int minIngredient = Integer.MAX_VALUE;
        for (int amount : nonEmptyMatrixStackAmounts) {
            if (amount > 0 && amount < minIngredient) {
                minIngredient = amount;
            }
        }
        if (minIngredient == Integer.MAX_VALUE) {
            return 0;
        }
        long total = (long) minIngredient * recipeOutputAmount;
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
    }
}
