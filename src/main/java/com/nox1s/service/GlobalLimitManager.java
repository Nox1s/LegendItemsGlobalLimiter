package com.nox1s.service;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.LimiterSettings;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ChunkHoldingSnapshot;
import com.nox1s.model.ChunkKey;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.TrackedItemRecord;
import com.nox1s.storage.LedgerStorage;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class GlobalLimitManager {
    private final JavaPlugin plugin;
    private final ItemTagHandler tagHandler;
    private final LedgerStorage storage;

    private LimiterSettings settings;

    private final Map<UUID, PlayerHoldingSnapshot> onlinePlayerHoldings = new HashMap<>();
    private final Map<UUID, PlayerHoldingSnapshot> offlinePlayerHoldings = new HashMap<>();
    private final Map<ChunkKey, ChunkHoldingSnapshot> loadedChunkHoldings = new HashMap<>();
    private final Map<ChunkKey, ChunkHoldingSnapshot> unloadedChunkHoldings = new HashMap<>();

    private final Map<UUID, TrackedItemRecord> instanceMetadata = new HashMap<>();
    private final Map<Material, Map<UUID, TrackedItemRecord>> metadataByMaterial = new EnumMap<>(Material.class);

    private final Map<Material, Long> pendingTickReservations = new EnumMap<>(Material.class);
    private final Map<Material, Long> lastLoggedUnresolvedExcess = new EnumMap<>(Material.class);
    private boolean reservationCleanupScheduled;
    private final Set<UUID> pendingPlayerVerifications = new HashSet<>();

    public GlobalLimitManager(
            JavaPlugin plugin,
            LimiterSettings initialSettings,
            ItemTagHandler tagHandler,
            LedgerStorage storage,
            LedgerStorage.LoadedDatabaseState initialState
    ) {
        this.plugin = plugin;
        this.settings = initialSettings;
        this.tagHandler = tagHandler;
        this.storage = storage;

        if (initialState != null) {
            for (TrackedItemRecord record : initialState.instanceMetadata()) {
                putMetadataInternal(record);
            }
            this.offlinePlayerHoldings.putAll(initialState.offlineHoldings());
            this.unloadedChunkHoldings.putAll(initialState.unloadedChunks());
        }
    }

    public LimiterSettings settings() {
        return settings;
    }

    public void updateSettings(LimiterSettings newSettings) {
        this.settings = newSettings;
        this.lastLoggedUnresolvedExcess.clear();
        applyConfiguredStalePurge();
    }

    public ItemLimitRule getRule(Material material) {
        return material == null ? null : settings.rules().get(material);
    }

    public MaterialQuotaView getQuotaView(Material material) {
        ItemLimitRule rule = getRule(material);
        if (rule == null) {
            return null;
        }
        return QuotaCalculator.compute(
                rule,
                onlinePlayerHoldings,
                offlinePlayerHoldings,
                loadedChunkHoldings,
                unloadedChunkHoldings,
                pendingTickReservations.getOrDefault(material, 0L)
        );
    }

    public List<MaterialQuotaView> getAllQuotaViews() {
        List<MaterialQuotaView> views = new ArrayList<>(settings.rules().size());
        for (ItemLimitRule rule : settings.rules().values()) {
            views.add(getQuotaView(rule.material()));
        }
        return views;
    }

    public long getRemainingQuota(Material material) {
        MaterialQuotaView view = getQuotaView(material);
        return view == null ? Long.MAX_VALUE : view.remaining();
    }

    public boolean canAcquire(Material material, int amount) {
        if (amount <= 0) {
            return true;
        }
        ItemLimitRule rule = getRule(material);
        if (rule == null) {
            return true;
        }
        return getRemainingQuota(material) >= amount;
    }

    public boolean tryReserveForTick(Material material, int amount) {
        if (amount <= 0) {
            return true;
        }
        if (!canAcquire(material, amount)) {
            return false;
        }
        pendingTickReservations.merge(material, (long) amount, Long::sum);
        scheduleReservationClear();
        return true;
    }

    private void scheduleReservationClear() {
        if (reservationCleanupScheduled || !plugin.isEnabled()) {
            return;
        }
        reservationCleanupScheduled = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            reservationCleanupScheduled = false;
            pendingTickReservations.clear();
        });
    }

    public ItemStack issueDirectItem(
            ItemStack stack,
            AcquisitionSource source,
            UUID creatorUuid,
            String creatorName,
            String holderDescription
    ) {
        if (stack == null || stack.getType().isAir()) {
            return stack;
        }
        ItemLimitRule rule = getRule(stack.getType());
        if (rule == null) {
            return stack;
        }

        long now = System.currentTimeMillis();
        pendingTickReservations.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
        scheduleReservationClear();

        if (rule.usesUniqueLedger()) {
            UUID id = UUID.randomUUID();
            TrackedItemRecord record = new TrackedItemRecord(
                    id, stack.getType(), ItemOrigin.TRACKED, source,
                    creatorUuid, creatorName, now, now, holderDescription
            );
            putMetadataInternal(record);
            storage.upsertInstancesAsync(List.of(record));
            return tagHandler.stampUniqueInstance(stack, id, ItemOrigin.TRACKED, source, creatorName, now);
        }

        if (rule.tagStackable()) {
            tagHandler.markStackableTracked(stack);
        }
        return stack;
    }

    public TrackedItemRecord registerOrTouchInstance(
            UUID instanceId,
            Material material,
            ItemOrigin origin,
            AcquisitionSource source,
            UUID creatorUuid,
            String creatorName,
            long createdAt,
            String holderDescription,
            List<TrackedItemRecord> dirtySink
    ) {
        long now = System.currentTimeMillis();
        TrackedItemRecord existing = instanceMetadata.get(instanceId);
        if (existing != null) {
            TrackedItemRecord updated = existing.withSeen(now, holderDescription);
            putMetadataInternal(updated);
            if (dirtySink != null) {
                dirtySink.add(updated);
            }
            return updated;
        }
        TrackedItemRecord created = new TrackedItemRecord(
                instanceId, material, origin, source,
                creatorUuid, creatorName, createdAt > 0 ? createdAt : now, now, holderDescription
        );
        putMetadataInternal(created);
        if (dirtySink != null) {
            dirtySink.add(created);
        } else {
            storage.upsertInstancesAsync(List.of(created));
        }
        return created;
    }

    public int retireInstances(Set<UUID> instanceIds, String reason) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return 0;
        }
        Set<UUID> actuallyRemoved = new HashSet<>();
        for (UUID id : instanceIds) {
            TrackedItemRecord removed = instanceMetadata.remove(id);
            if (removed != null) {
                Map<UUID, TrackedItemRecord> matMap = metadataByMaterial.get(removed.material());
                if (matMap != null) {
                    matMap.remove(id);
                }
                actuallyRemoved.add(id);
            }
        }
        if (!actuallyRemoved.isEmpty()) {
            storage.retireInstancesAsync(actuallyRemoved);
        }
        return actuallyRemoved.size();
    }

    public void putOnlinePlayerSnapshot(PlayerHoldingSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        onlinePlayerHoldings.put(snapshot.playerUuid(), snapshot);
        if (offlinePlayerHoldings.remove(snapshot.playerUuid()) != null) {
            storage.removePlayerHoldingsAsync(snapshot.playerUuid());
        }
    }

    public void onPlayerQuit(PlayerHoldingSnapshot finalSnapshot) {
        if (finalSnapshot == null) {
            return;
        }
        onlinePlayerHoldings.remove(finalSnapshot.playerUuid());
        if (finalSnapshot.counts().isEmpty()) {
            offlinePlayerHoldings.remove(finalSnapshot.playerUuid());
            storage.removePlayerHoldingsAsync(finalSnapshot.playerUuid());
        } else {
            offlinePlayerHoldings.put(finalSnapshot.playerUuid(), finalSnapshot);
            storage.savePlayerHoldingsAsync(finalSnapshot);
        }
    }

    public void putLoadedChunkSnapshot(ChunkHoldingSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        ChunkKey key = snapshot.chunk();
        if (snapshot.counts().isEmpty()) {
            loadedChunkHoldings.remove(key);
        } else {
            loadedChunkHoldings.put(key, snapshot);
        }
        if (unloadedChunkHoldings.remove(key) != null) {
            storage.removeChunkHoldingsAsync(key);
        }
    }

    public void onChunkUnloaded(ChunkHoldingSnapshot finalSnapshot) {
        if (finalSnapshot == null) {
            return;
        }
        ChunkKey key = finalSnapshot.chunk();
        loadedChunkHoldings.remove(key);
        if (finalSnapshot.counts().isEmpty()) {
            if (unloadedChunkHoldings.remove(key) != null) {
                storage.removeChunkHoldingsAsync(key);
            }
        } else {
            unloadedChunkHoldings.put(key, finalSnapshot);
            storage.saveChunkHoldingsAsync(finalSnapshot);
        }
    }

    public void replaceFullScanState(
            Collection<PlayerHoldingSnapshot> onlineSnapshots,
            Collection<ChunkHoldingSnapshot> loadedChunks,
            List<TrackedItemRecord> dirtyMetadata
    ) {
        onlinePlayerHoldings.clear();
        for (PlayerHoldingSnapshot snap : onlineSnapshots) {
            onlinePlayerHoldings.put(snap.playerUuid(), snap);
            if (offlinePlayerHoldings.remove(snap.playerUuid()) != null) {
                storage.removePlayerHoldingsAsync(snap.playerUuid());
            }
        }

        loadedChunkHoldings.clear();
        for (ChunkHoldingSnapshot chunkSnap : loadedChunks) {
            ChunkKey key = chunkSnap.chunk();
            if (!chunkSnap.counts().isEmpty()) {
                loadedChunkHoldings.put(key, chunkSnap);
            }
            if (unloadedChunkHoldings.remove(key) != null) {
                storage.removeChunkHoldingsAsync(key);
            }
        }

        if (dirtyMetadata != null && !dirtyMetadata.isEmpty()) {
            storage.upsertInstancesAsync(dirtyMetadata);
        }
        storage.saveQuotaSnapshotsAsync(getAllQuotaViews());
    }

    public void flushDirtyMetadataAndSnapshots(List<TrackedItemRecord> dirtyMetadata) {
        if (dirtyMetadata != null && !dirtyMetadata.isEmpty()) {
            storage.upsertInstancesAsync(dirtyMetadata);
        }
        storage.saveQuotaSnapshotsAsync(getAllQuotaViews());
    }

    public void logUnresolvedExcessOnce(Material material, long excess, long suppressed) {
        long unresolved = Math.max(0L, excess - suppressed);
        if (unresolved <= 0) {
            lastLoggedUnresolvedExcess.remove(material);
            return;
        }
        Long previous = lastLoggedUnresolvedExcess.put(material, unresolved);
        if (previous == null || previous != unresolved) {
            plugin.getLogger().warning("[Reconcile] Превышение для " + material
                    + " составляет " + excess + " шт. (подавлено в онлайне/загруженных чанках: " + suppressed
                    + " шт.; оставшиеся " + unresolved + " шт. находятся в офлайн-инвентарях или выгруженных чанках).");
        }
    }

    public void clearResolvedExcessLog(Material material) {
        lastLoggedUnresolvedExcess.remove(material);
    }

    public void clearAllOfflineAndUnloadedCaches() {
        offlinePlayerHoldings.clear();
        unloadedChunkHoldings.clear();
        instanceMetadata.clear();
        metadataByMaterial.clear();
        lastLoggedUnresolvedExcess.clear();
        storage.clearAllCachesAsync();
    }

    public int purgeStaleRecords(int olderThanDays) {
        if (olderThanDays <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(olderThanDays);
        int removed = 0;

        Iterator<Map.Entry<UUID, PlayerHoldingSnapshot>> pIt = offlinePlayerHoldings.entrySet().iterator();
        while (pIt.hasNext()) {
            Map.Entry<UUID, PlayerHoldingSnapshot> entry = pIt.next();
            if (entry.getValue().updatedAt() < cutoff) {
                storage.removePlayerHoldingsAsync(entry.getKey());
                pIt.remove();
                removed++;
            }
        }

        Iterator<Map.Entry<ChunkKey, ChunkHoldingSnapshot>> cIt = unloadedChunkHoldings.entrySet().iterator();
        while (cIt.hasNext()) {
            Map.Entry<ChunkKey, ChunkHoldingSnapshot> entry = cIt.next();
            if (entry.getValue().updatedAt() < cutoff) {
                storage.removeChunkHoldingsAsync(entry.getKey());
                cIt.remove();
                removed++;
            }
        }

        Set<UUID> staleIds = new HashSet<>();
        for (TrackedItemRecord record : instanceMetadata.values()) {
            if (record.lastSeenAt() < cutoff) {
                staleIds.add(record.instanceId());
            }
        }
        removed += retireInstances(staleIds, "purge-stale>" + olderThanDays + "d");
        return removed;
    }

    public void applyConfiguredStalePurge() {
        if (settings.staleExpireDays() > 0) {
            int purged = purgeStaleRecords(settings.staleExpireDays());
            if (purged > 0) {
                plugin.getLogger().info("[Ledger] Purged stale records: " + purged);
            }
        }
    }

    public Optional<TrackedItemRecord> findRecord(UUID instanceId) {
        return Optional.ofNullable(instanceMetadata.get(instanceId));
    }

    public List<TrackedItemRecord> getRecordsForMaterial(Material material) {
        Map<UUID, TrackedItemRecord> map = metadataByMaterial.get(material);
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        List<TrackedItemRecord> list = new ArrayList<>(map.values());
        list.sort(Comparator.comparingLong(TrackedItemRecord::lastSeenAt).reversed());
        return list;
    }

    public boolean markPlayerForTickVerification(UUID playerUuid) {
        return pendingPlayerVerifications.add(playerUuid);
    }

    public void unmarkPlayerVerification(UUID playerUuid) {
        pendingPlayerVerifications.remove(playerUuid);
    }

    public void flushShutdownToStorage() {
        Map<UUID, PlayerHoldingSnapshot> allPlayers = new HashMap<>(offlinePlayerHoldings);
        allPlayers.putAll(onlinePlayerHoldings);

        Map<ChunkKey, ChunkHoldingSnapshot> allChunks = new HashMap<>(unloadedChunkHoldings);
        allChunks.putAll(loadedChunkHoldings);

        storage.saveShutdownStateAsync(allPlayers.values(), allChunks.values(), getAllQuotaViews());
    }

    private void putMetadataInternal(TrackedItemRecord record) {
        instanceMetadata.put(record.instanceId(), record);
        metadataByMaterial
                .computeIfAbsent(record.material(), k -> new HashMap<>())
                .put(record.instanceId(), record);
    }

    public Map<Material, ItemLimitRule> activeRules() {
        return Collections.unmodifiableMap(settings.rules());
    }
}
