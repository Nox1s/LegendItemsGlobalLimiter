package com.nox1s.service;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.LimiterSettings;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.TrackedItemRecord;
import com.nox1s.storage.LedgerStorage;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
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

    private final Map<UUID, TrackedItemRecord> activeLedger = new HashMap<>();
    private final Map<Material, Map<UUID, TrackedItemRecord>> ledgerByMaterial = new EnumMap<>(Material.class);

    private final Map<Material, Long> onlineStackableCounts = new EnumMap<>(Material.class);
    private final Map<Material, Long> worldStackableCounts = new EnumMap<>(Material.class);
    private final Map<UUID, PlayerHoldingSnapshot> playerHoldingsCache = new HashMap<>();

    private final Map<Material, Long> pendingTickReservations = new EnumMap<>(Material.class);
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
            for (TrackedItemRecord record : initialState.activeInstances()) {
                putLedgerInternal(record);
            }
            this.playerHoldingsCache.putAll(initialState.playerHoldings());
        }
    }

    public LimiterSettings settings() {
        return settings;
    }

    public void updateSettings(LimiterSettings newSettings) {
        this.settings = newSettings;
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
        Set<UUID> onlineIds = new HashSet<>();
        for (Player online : Bukkit.getOnlinePlayers()) {
            onlineIds.add(online.getUniqueId());
        }
        Map<UUID, TrackedItemRecord> matLedger = ledgerByMaterial.get(material);
        return QuotaCalculator.compute(
                rule,
                matLedger == null ? List.of() : matLedger.values(),
                onlineStackableCounts,
                playerHoldingsCache,
                onlineIds,
                worldStackableCounts,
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

        if (rule.usesUniqueLedger()) {
            UUID id = UUID.randomUUID();
            long now = System.currentTimeMillis();
            TrackedItemRecord record = new TrackedItemRecord(
                    id, stack.getType(), ItemOrigin.TRACKED, source,
                    creatorUuid, creatorName, now, now, holderDescription
            );
            putLedgerInternal(record);
            storage.upsertInstancesAsync(List.of(record));
            return tagHandler.stampUniqueInstance(stack, id, ItemOrigin.TRACKED, source, creatorName);
        }

        if (rule.tagStackable()) {
            tagHandler.markStackableTracked(stack);
        }
        pendingTickReservations.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
        scheduleReservationClear();
        return stack;
    }

    public TrackedItemRecord registerOrTouchInstance(
            UUID instanceId,
            Material material,
            ItemOrigin origin,
            AcquisitionSource source,
            UUID creatorUuid,
            String creatorName,
            String holderDescription,
            List<TrackedItemRecord> dirtySink
    ) {
        long now = System.currentTimeMillis();
        TrackedItemRecord existing = activeLedger.get(instanceId);
        if (existing != null) {
            TrackedItemRecord updated = existing.withSeen(now, holderDescription);
            putLedgerInternal(updated);
            if (dirtySink != null) {
                dirtySink.add(updated);
            }
            return updated;
        }
        TrackedItemRecord created = new TrackedItemRecord(
                instanceId, material, origin, source,
                creatorUuid, creatorName, now, now, holderDescription
        );
        putLedgerInternal(created);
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
            TrackedItemRecord removed = activeLedger.remove(id);
            if (removed != null) {
                Map<UUID, TrackedItemRecord> matMap = ledgerByMaterial.get(removed.material());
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

    public Optional<TrackedItemRecord> findRecord(UUID instanceId) {
        return Optional.ofNullable(activeLedger.get(instanceId));
    }

    public List<TrackedItemRecord> getRecordsForMaterial(Material material) {
        Map<UUID, TrackedItemRecord> map = ledgerByMaterial.get(material);
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        List<TrackedItemRecord> list = new ArrayList<>(map.values());
        list.sort(Comparator.comparingLong(TrackedItemRecord::lastSeenAt).reversed());
        return list;
    }

    public int purgeStaleRecords(int olderThanDays) {
        if (olderThanDays <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(olderThanDays);
        Set<UUID> staleIds = new HashSet<>();
        for (TrackedItemRecord record : activeLedger.values()) {
            if (record.lastSeenAt() < cutoff) {
                staleIds.add(record.instanceId());
            }
        }
        return retireInstances(staleIds, "purge-stale>" + olderThanDays + "d");
    }

    public void applyConfiguredStalePurge() {
        if (settings.staleExpireDays() > 0) {
            int purged = purgeStaleRecords(settings.staleExpireDays());
            if (purged > 0) {
                plugin.getLogger().info("[Ledger] Purged stale instances: " + purged);
            }
        }
    }

    public void updateScanSnapshots(
            Map<Material, Long> onlineStackables,
            Map<Material, Long> worldStackables,
            Collection<PlayerHoldingSnapshot> onlineHoldings,
            List<TrackedItemRecord> dirtyRecords
    ) {
        this.onlineStackableCounts.clear();
        this.onlineStackableCounts.putAll(onlineStackables);

        this.worldStackableCounts.clear();
        this.worldStackableCounts.putAll(worldStackables);

        if (onlineHoldings != null) {
            for (PlayerHoldingSnapshot snapshot : onlineHoldings) {
                PlayerHoldingSnapshot prev = playerHoldingsCache.put(snapshot.playerUuid(), snapshot);
                if (prev == null || !prev.stackableCounts().equals(snapshot.stackableCounts())) {
                    storage.savePlayerHoldingsAsync(snapshot);
                }
            }
        }

        if (dirtyRecords != null && !dirtyRecords.isEmpty()) {
            storage.upsertInstancesAsync(dirtyRecords);
        }

        storage.saveQuotaSnapshotsAsync(getAllQuotaViews());
    }

    public void updateSinglePlayerSnapshot(PlayerHoldingSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        playerHoldingsCache.put(snapshot.playerUuid(), snapshot);
        storage.savePlayerHoldingsAsync(snapshot);
    }

    public boolean markPlayerForTickVerification(UUID playerUuid) {
        return pendingPlayerVerifications.add(playerUuid);
    }

    public void unmarkPlayerVerification(UUID playerUuid) {
        pendingPlayerVerifications.remove(playerUuid);
    }

    public void flushAllToStorage() {
        storage.saveQuotaSnapshotsAsync(getAllQuotaViews());
    }

    private void putLedgerInternal(TrackedItemRecord record) {
        activeLedger.put(record.instanceId(), record);
        ledgerByMaterial
                .computeIfAbsent(record.material(), k -> new HashMap<>())
                .put(record.instanceId(), record);
    }

    public Map<Material, ItemLimitRule> activeRules() {
        return Collections.unmodifiableMap(settings.rules());
    }
}
