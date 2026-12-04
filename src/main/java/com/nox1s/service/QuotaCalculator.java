package com.nox1s.service;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.TrackedItemRecord;
import org.bukkit.Material;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class QuotaCalculator {
    private QuotaCalculator() {
    }

    public static MaterialQuotaView compute(
            ItemLimitRule rule,
            Collection<TrackedItemRecord> activeRecordsForMaterial,
            Map<Material, Long> onlineStackableCounts,
            Map<UUID, PlayerHoldingSnapshot> cachedPlayerHoldings,
            Set<UUID> currentlyOnlinePlayerIds,
            Map<Material, Long> loadedWorldStackableCounts,
            long pendingReserved
    ) {
        long safePending = Math.max(0L, pendingReserved);
        Material material = rule.material();

        if (rule.usesUniqueLedger()) {
            long tracked = 0L;
            long legacy = 0L;
            if (activeRecordsForMaterial != null) {
                for (TrackedItemRecord record : activeRecordsForMaterial) {
                    if (record.origin() == ItemOrigin.TRACKED) {
                        tracked++;
                    } else {
                        legacy++;
                    }
                }
            }
            long effective = tracked + legacy + safePending;
            long remaining = Math.max(0L, rule.limit() - effective);
            return new MaterialQuotaView(rule, tracked, legacy, 0L, 0L, 0L, safePending, effective, remaining);
        }

        long online = Math.max(0L, onlineStackableCounts.getOrDefault(material, 0L));
        long offline = 0L;
        if (cachedPlayerHoldings != null) {
            for (Map.Entry<UUID, PlayerHoldingSnapshot> entry : cachedPlayerHoldings.entrySet()) {
                if (currentlyOnlinePlayerIds == null || !currentlyOnlinePlayerIds.contains(entry.getKey())) {
                    offline += Math.max(0L, entry.getValue().countFor(material));
                }
            }
        }
        long world = Math.max(0L, loadedWorldStackableCounts.getOrDefault(material, 0L));
        long effective = online + offline + world + safePending;
        long remaining = Math.max(0L, rule.limit() - effective);

        return new MaterialQuotaView(rule, 0L, 0L, online, offline, world, safePending, effective, remaining);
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
