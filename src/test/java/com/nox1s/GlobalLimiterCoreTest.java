package com.nox1s;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.LimiterSettings;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ChunkHoldingSnapshot;
import com.nox1s.model.ChunkKey;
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
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GlobalLimiterCoreTest {

    @Test
    void fourZoneAccountingPreventsGhostsAndOfflineBypass() {
        ItemLimitRule maceRule = new ItemLimitRule(
                "mace", Material.MACE, "Булава", 6,
                true, true, false, true, true, true, true, true, true, true, true
        );

        UUID onlinePlayer = UUID.randomUUID();
        UUID offlinePlayer = UUID.randomUUID();
        ChunkKey loadedChunk = new ChunkKey("world", 10, 20);
        ChunkKey unloadedChunk = new ChunkKey("world", 500, -300);

        Map<UUID, PlayerHoldingSnapshot> onlineMap = Map.of(
                onlinePlayer, new PlayerHoldingSnapshot(onlinePlayer, "Nox1s", Map.of(Material.MACE, 1L), 200L)
        );
        Map<UUID, PlayerHoldingSnapshot> offlineMap = Map.of(
                onlinePlayer, new PlayerHoldingSnapshot(onlinePlayer, "Nox1s", Map.of(Material.MACE, 4L), 100L),
                offlinePlayer, new PlayerHoldingSnapshot(offlinePlayer, "Sleepy", Map.of(Material.MACE, 2L), 100L)
        );

        Map<ChunkKey, ChunkHoldingSnapshot> loadedChunks = Map.of(
                loadedChunk, new ChunkHoldingSnapshot(loadedChunk, Map.of(Material.MACE, 1L), 200L)
        );
        Map<ChunkKey, ChunkHoldingSnapshot> unloadedChunks = Map.of(
                loadedChunk, new ChunkHoldingSnapshot(loadedChunk, Map.of(Material.MACE, 5L), 100L),
                unloadedChunk, new ChunkHoldingSnapshot(unloadedChunk, Map.of(Material.MACE, 2L), 100L)
        );

        MaterialQuotaView view = QuotaCalculator.compute(
                maceRule, onlineMap, offlineMap, loadedChunks, unloadedChunks, 0L
        );

        assertEquals(1L, view.onlinePlayersCount());
        assertEquals(2L, view.offlinePlayersCount());
        assertEquals(1L, view.loadedChunksCount());
        assertEquals(2L, view.unloadedChunksCount());
        assertEquals(6L, view.effectiveTotal());
        assertEquals(0L, view.remaining());
    }

    @Test
    void enforceOnAdminsBlocksBypassPermission() {
        LimiterSettings strictAdminSettings = new LimiterSettings(
                true, true, 100L, 25, true, true, 0, true, "block.note_block.bass", true, Map.of()
        );
        assertFalse(strictAdminSettings.canBypass(null));
    }

    @Test
    void sqlitePersistsOfflinePlayersAndUnloadedChunks(@TempDir Path tempDir) {
        File dbFile = tempDir.resolve("limits.db").toFile();
        UUID playerUuid = UUID.randomUUID();
        ChunkKey farChunk = new ChunkKey("world_nether", -42, 99);
        UUID instanceId = UUID.randomUUID();

        try (LedgerStorage storage = new LedgerStorage(dbFile, Logger.getAnonymousLogger())) {
            storage.initializeAndLoad();
            storage.upsertInstancesAsync(List.of(new TrackedItemRecord(
                    instanceId, Material.MACE, ItemOrigin.TRACKED, AcquisitionSource.CRAFT,
                    playerUuid, "Nox1s", 100L, 100L, "player:Nox1s"
            )));
            storage.savePlayerHoldingsAsync(new PlayerHoldingSnapshot(
                    playerUuid, "Nox1s", Map.of(Material.MACE, 2L), 500L
            ));
            storage.saveChunkHoldingsAsync(new ChunkHoldingSnapshot(
                    farChunk, Map.of(Material.MACE, 3L), 600L
            ));
        }

        try (LedgerStorage reopened = new LedgerStorage(dbFile, Logger.getAnonymousLogger())) {
            LedgerStorage.LoadedDatabaseState state = reopened.initializeAndLoad();
            assertEquals(1, state.instanceMetadata().size());
            assertEquals(2L, state.offlineHoldings().get(playerUuid).countFor(Material.MACE));
            assertEquals(3L, state.unloadedChunks().get(farChunk).countFor(Material.MACE));
        }
    }
}
