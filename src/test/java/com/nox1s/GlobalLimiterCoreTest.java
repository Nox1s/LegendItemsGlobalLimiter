package com.nox1s;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.TrackedItemRecord;
import com.nox1s.service.QuotaCalculator;
import com.nox1s.storage.LedgerStorage;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GlobalLimiterCoreTest {

    @Test
    void uniqueLedgerCountsPersistEvenWhenOffline() {
        ItemLimitRule maceRule = new ItemLimitRule(
                "mace", Material.MACE, "Булава", 6,
                true, true, false, true, true, true, true, true, true, true, true
        );
        assertTrue(maceRule.usesUniqueLedger());

        TrackedItemRecord legacy1 = new TrackedItemRecord(
                UUID.randomUUID(), Material.MACE, ItemOrigin.LEGACY, AcquisitionSource.DISCOVERED,
                null, "legacy", 1000L, 1000L, "chest"
        );
        TrackedItemRecord tracked1 = new TrackedItemRecord(
                UUID.randomUUID(), Material.MACE, ItemOrigin.TRACKED, AcquisitionSource.CRAFT,
                UUID.randomUUID(), "Nox1s", 2000L, 2000L, "player:Nox1s"
        );

        MaterialQuotaView view = QuotaCalculator.compute(
                maceRule,
                List.of(legacy1, tracked1),
                Map.of(),
                Map.of(),
                Set.of(),
                Map.of(),
                1L
        );

        assertEquals(1L, view.activeLegacy());
        assertEquals(1L, view.activeTracked());
        assertEquals(3L, view.effectiveTotal());
        assertEquals(3L, view.remaining());
    }

    @Test
    void stackableDeduplicatesOnlineFromOfflineCache() {
        ItemLimitRule ingotRule = new ItemLimitRule(
                "netherite_ingot", Material.NETHERITE_INGOT, "Незеритовый слиток", 32,
                true, false, false, true, true, true, true, true, true, true, true
        );
        assertFalse(ingotRule.usesUniqueLedger());

        UUID onlinePlayer = UUID.randomUUID();
        UUID offlinePlayer = UUID.randomUUID();

        Map<UUID, PlayerHoldingSnapshot> cached = Map.of(
                onlinePlayer, new PlayerHoldingSnapshot(onlinePlayer, "OnlineGuy", Map.of(Material.NETHERITE_INGOT, 10L), 100L),
                offlinePlayer, new PlayerHoldingSnapshot(offlinePlayer, "OfflineGuy", Map.of(Material.NETHERITE_INGOT, 12L), 100L)
        );

        MaterialQuotaView view = QuotaCalculator.compute(
                ingotRule,
                List.of(),
                Map.of(Material.NETHERITE_INGOT, 15L),
                cached,
                Set.of(onlinePlayer),
                Map.of(Material.NETHERITE_INGOT, 3L),
                0L
        );

        assertEquals(15L, view.onlineStackable());
        assertEquals(12L, view.offlineStackable());
        assertEquals(3L, view.worldStackable());
        assertEquals(30L, view.effectiveTotal());
        assertEquals(2L, view.remaining());
    }

    @Test
    void shiftCraftCalculationUsesMinimumStack() {
        assertEquals(4, QuotaCalculator.computeMaxShiftCraftAmount(new int[]{4, 9, 64}, 1));
        assertEquals(16, QuotaCalculator.computeMaxShiftCraftAmount(new int[]{4, 8}, 4));
        assertEquals(0, QuotaCalculator.computeMaxShiftCraftAmount(new int[]{}, 1));
    }

    @Test
    void sqliteStoragePersistsAndRetiresRecords(@TempDir Path tempDir) {
        File dbFile = tempDir.resolve("limits.db").toFile();
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID playerUuid = UUID.randomUUID();

        try (LedgerStorage storage = new LedgerStorage(dbFile, Logger.getAnonymousLogger())) {
            LedgerStorage.LoadedDatabaseState empty = storage.initializeAndLoad();
            assertTrue(empty.activeInstances().isEmpty());

            TrackedItemRecord rec1 = new TrackedItemRecord(
                    id1, Material.MACE, ItemOrigin.LEGACY, AcquisitionSource.DISCOVERED,
                    null, "legacy", 100L, 100L, "world"
            );
            TrackedItemRecord rec2 = new TrackedItemRecord(
                    id2, Material.MACE, ItemOrigin.TRACKED, AcquisitionSource.CRAFT,
                    playerUuid, "Nox1s", 200L, 200L, "player:Nox1s"
            );
            storage.upsertInstancesAsync(List.of(rec1, rec2));
            storage.savePlayerHoldingsAsync(new PlayerHoldingSnapshot(
                    playerUuid, "Nox1s", Map.of(Material.NETHERITE_INGOT, 7L), 300L
            ));
            storage.retireInstancesAsync(Set.of(id2));
        }

        try (LedgerStorage reopened = new LedgerStorage(dbFile, Logger.getAnonymousLogger())) {
            LedgerStorage.LoadedDatabaseState reloaded = reopened.initializeAndLoad();
            assertEquals(1, reloaded.activeInstances().size());
            assertEquals(id1, reloaded.activeInstances().getFirst().instanceId());
            assertEquals(7L, reloaded.playerHoldings().get(playerUuid).countFor(Material.NETHERITE_INGOT));
        }
    }
}
