package com.nox1s.scanner;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.MessageService;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ChunkHoldingSnapshot;
import com.nox1s.model.ChunkKey;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.ReconcileReport;
import com.nox1s.model.TrackedItemRecord;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.tag.ItemTagHandler;
import com.nox1s.tag.ItemTagHandler.TransformResult;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

public final class WorldScanEngine {
    private final GlobalLimitManager manager;
    private final ItemTagHandler tagHandler;
    private final MessageService messages;
    private final Logger logger;

    private final Deque<ChunkKey> pendingChunks = new ArrayDeque<>();
    private final Set<UUID> cycleSeenInstanceIds = new HashSet<>();
    private final List<TrackedItemRecord> cycleDirtyRecords = new ArrayList<>();
    private boolean cycleActive;
    private boolean initialBootCompleted;

    public WorldScanEngine(
            GlobalLimitManager manager,
            ItemTagHandler tagHandler,
            MessageService messages,
            Logger logger
    ) {
        this.manager = manager;
        this.tagHandler = tagHandler;
        this.messages = messages;
        this.logger = logger;
    }

    public void resetIncrementalCycle() {
        pendingChunks.clear();
        cycleSeenInstanceIds.clear();
        cycleDirtyRecords.clear();
        cycleActive = false;
    }

    public void runIncrementalStepIfActive() {
        if (cycleActive) {
            runIncrementalStep();
        }
    }

    public void runIncrementalStep() {
        if (manager.activeRules().isEmpty()) {
            resetIncrementalCycle();
            return;
        }
        if (!cycleActive) {
            startNewCycle();
        }

        int budget = manager.settings().chunksPerTick();
        int processed = 0;
        long[] dupesRemoved = {0L};
        Set<Inventory> stepVisited = Collections.newSetFromMap(new IdentityHashMap<>());

        while (processed < budget && !pendingChunks.isEmpty()) {
            ChunkKey key = pendingChunks.pollFirst();
            World world = Bukkit.getWorld(key.worldName());
            if (world == null || !world.isChunkLoaded(key.x(), key.z())) {
                continue;
            }
            Chunk chunk = world.getChunkAt(key.x(), key.z());
            ChunkHoldingSnapshot snap = inspectChunk(
                    chunk, stepVisited, cycleSeenInstanceIds, cycleDirtyRecords, dupesRemoved, false
            );
            manager.putLoadedChunkSnapshot(snap);
            processed++;
        }

        if (pendingChunks.isEmpty()) {
            finishCycle(stepVisited);
        }
    }

    private void startNewCycle() {
        resetIncrementalCycle();
        cycleActive = true;
        for (World world : Bukkit.getWorlds()) {
            String worldName = world.getName();
            for (Chunk chunk : world.getLoadedChunks()) {
                pendingChunks.addLast(new ChunkKey(worldName, chunk.getX(), chunk.getZ()));
            }
        }
    }

    private void finishCycle(Set<Inventory> visited) {
        long[] dupes = {0L};
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerHoldingSnapshot snap = inspectSinglePlayer(
                    player, visited, cycleSeenInstanceIds, cycleDirtyRecords, dupes, false
            );
            manager.putOnlinePlayerSnapshot(snap);
        }
        manager.flushDirtyMetadataAndSnapshots(cycleDirtyRecords);
        resetIncrementalCycle();

        if (manager.settings().autoTrimExcessTracked()) {
            suppressExcessItems();
        }
    }

    public ReconcileReport runFullReconcile(boolean suppressExcess) {
        resetIncrementalCycle();
        boolean isFirstBoot = !initialBootCompleted;
        initialBootCompleted = true;

        Map<Material, ItemLimitRule> rules = manager.activeRules();
        if (rules.isEmpty()) {
            return new ReconcileReport(0, 0, 0);
        }

        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        List<PlayerHoldingSnapshot> playerSnapshots = new ArrayList<>();
        List<ChunkHoldingSnapshot> chunkSnapshots = new ArrayList<>();
        List<TrackedItemRecord> dirtyRecords = new ArrayList<>();
        long[] dupesRemoved = {0L};

        for (Player player : Bukkit.getOnlinePlayers()) {
            playerSnapshots.add(inspectSinglePlayer(
                    player, visited, seenIds, dirtyRecords, dupesRemoved, isFirstBoot
            ));
        }

        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                chunkSnapshots.add(inspectChunk(
                        chunk, visited, seenIds, dirtyRecords, dupesRemoved, isFirstBoot
                ));
            }
        }

        manager.replaceFullScanState(playerSnapshots, chunkSnapshots, dirtyRecords);

        long trimmedTotal = 0L;
        if (suppressExcess) {
            trimmedTotal = suppressExcessItems();
        }
        return new ReconcileReport(rules.size(), trimmedTotal, dupesRemoved[0]);
    }

    public PlayerHoldingSnapshot refreshPlayerState(Player player, boolean enforceExcessTrim) {
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};

        PlayerHoldingSnapshot playerSnap = inspectSinglePlayer(
                player, visited, seenIds, dirty, dupes, false
        );
        manager.putOnlinePlayerSnapshot(playerSnap);

        Chunk chunk = player.getLocation().getChunk();
        if (chunk.isLoaded()) {
            ChunkHoldingSnapshot chunkSnap = inspectChunk(
                    chunk, visited, seenIds, dirty, dupes, false
            );
            manager.putLoadedChunkSnapshot(chunkSnap);
        }

        if (!dirty.isEmpty()) {
            manager.flushDirtyMetadataAndSnapshots(dirty);
        }
        if (enforceExcessTrim && manager.settings().autoTrimExcessTracked()) {
            suppressExcessItems();
        }
        return playerSnap;
    }

    public void reconcileActivePlayersAndNearbyChunks() {
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        Set<ChunkKey> scannedChunks = new HashSet<>();
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};

        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerHoldingSnapshot pSnap = inspectSinglePlayer(
                    player, visited, seenIds, dirty, dupes, false
            );
            manager.putOnlinePlayerSnapshot(pSnap);

            Chunk c = player.getLocation().getChunk();
            ChunkKey key = new ChunkKey(c.getWorld().getName(), c.getX(), c.getZ());
            if (c.isLoaded() && scannedChunks.add(key)) {
                manager.putLoadedChunkSnapshot(inspectChunk(c, visited, seenIds, dirty, dupes, false));
            }
        }

        if (!dirty.isEmpty()) {
            manager.flushDirtyMetadataAndSnapshots(dirty);
        }
        suppressExcessItems();
    }

    public void onPlayerQuit(Player player) {
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};

        PlayerHoldingSnapshot finalSnap = inspectSinglePlayer(
                player, visited, seenIds, dirty, dupes, false
        );
        manager.onPlayerQuit(finalSnap);
        if (!dirty.isEmpty()) {
            manager.flushDirtyMetadataAndSnapshots(dirty);
        }
    }

    public void onChunkLoad(Chunk chunk) {
        if (manager.activeRules().isEmpty()) {
            return;
        }
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};

        ChunkHoldingSnapshot snap = inspectChunk(chunk, visited, seenIds, dirty, dupes, false);
        manager.putLoadedChunkSnapshot(snap);
        if (!dirty.isEmpty()) {
            manager.flushDirtyMetadataAndSnapshots(dirty);
        }
    }

    public void onChunkUnload(Chunk chunk) {
        if (manager.activeRules().isEmpty()) {
            return;
        }
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};

        ChunkHoldingSnapshot snap = inspectChunk(chunk, visited, seenIds, dirty, dupes, false);
        manager.onChunkUnloaded(snap);
        if (!dirty.isEmpty()) {
            manager.flushDirtyMetadataAndSnapshots(dirty);
        }
    }

    private PlayerHoldingSnapshot inspectSinglePlayer(
            Player player,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            boolean treatUntaggedAsLegacy
    ) {
        Map<Material, Long> counts = new EnumMap<>(Material.class);
        UUID pUuid = player.getUniqueId();
        String pName = player.getName();

        inspectInventory(player.getInventory(), "player:" + pName, pUuid, pName, visitedInventories,
                seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
        inspectInventory(player.getEnderChest(), "enderchest:" + pName, pUuid, pName, visitedInventories,
                seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);

        ItemStack cursor = player.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            TransformResult cursorRes = tagHandler.transformTree(cursor, s ->
                    inspectAndNormalizeStack(s, "cursor:" + pName, pUuid, pName,
                            seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
            if (cursorRes.modified()) {
                player.setItemOnCursor(cursorRes.stack());
            }
        }

        Inventory virtualTop = getVirtualTopInventory(player);
        if (virtualTop != null) {
            inspectInventory(virtualTop, "workbench:" + pName, pUuid, pName, visitedInventories,
                    seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
        }

        return new PlayerHoldingSnapshot(pUuid, pName, counts, System.currentTimeMillis());
    }

    private Inventory getVirtualTopInventory(Player player) {
        InventoryView view = player.getOpenInventory();
        Inventory top = view.getTopInventory();
        if (top.getHolder() != null) {
            return null;
        }
        InventoryType type = top.getType();
        return switch (type) {
            case CRAFTING, WORKBENCH, ANVIL, SMITHING, GRINDSTONE, STONECUTTER, CARTOGRAPHY, LOOM, ENCHANTING -> top;
            default -> null;
        };
    }

    private ChunkHoldingSnapshot inspectChunk(
            Chunk chunk,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            boolean treatUntaggedAsLegacy
    ) {
        Map<Material, Long> counts = new EnumMap<>(Material.class);
        ChunkKey chunkKey = new ChunkKey(chunk.getWorld().getName(), chunk.getX(), chunk.getZ());

        for (BlockState state : chunk.getTileEntities(false)) {
            String loc = "block:" + state.getWorld().getName()
                    + "@" + state.getX() + "," + state.getY() + "," + state.getZ();
            if (state instanceof Chest chest) {
                inspectInventory(chest.getBlockInventory(), loc, null, null, visitedInventories,
                        seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
            } else if (state instanceof InventoryHolder holder) {
                inspectInventory(holder.getInventory(), loc, null, null, visitedInventories,
                        seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
            }
        }

        for (Entity entity : chunk.getEntities()) {
            if (entity instanceof Player) {
                continue;
            }
            String entLoc = entity.getType().name().toLowerCase() + "@" + formatEntityLocation(entity);

            if (entity instanceof Item itemEntity) {
                ItemStack stack = itemEntity.getItemStack();
                TransformResult res = tagHandler.transformTree(stack, s ->
                        inspectAndNormalizeStack(s, entLoc, null, null,
                                seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
                if (res.modified()) {
                    if (res.stack() == null || res.stack().getType().isAir()) {
                        itemEntity.remove();
                    } else {
                        itemEntity.setItemStack(res.stack());
                    }
                }
                continue;
            }

            if (entity instanceof ItemFrame frame) {
                ItemStack stack = frame.getItem();
                if (!stack.getType().isAir()) {
                    TransformResult res = tagHandler.transformTree(stack, s ->
                            inspectAndNormalizeStack(s, entLoc, null, null,
                                    seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
                    if (res.modified()) {
                        frame.setItem(res.stack() == null ? ItemStack.empty() : res.stack());
                    }
                }
            }

            if (entity instanceof InventoryHolder holder) {
                inspectInventory(holder.getInventory(), entLoc, null, null, visitedInventories,
                        seenInstanceIds, counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
            }

            if (entity instanceof LivingEntity living && !(entity instanceof AbstractHorse)) {
                inspectEquipment(living.getEquipment(), entLoc, seenInstanceIds,
                        counts, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy);
            }
        }

        return new ChunkHoldingSnapshot(chunkKey, counts, System.currentTimeMillis());
    }

    private void inspectInventory(
            Inventory inventory,
            String holderLabel,
            UUID ownerUuid,
            String ownerName,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> countsSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            boolean treatUntaggedAsLegacy
    ) {
        if (inventory == null || !visitedInventories.add(inventory)) {
            return;
        }
        boolean skipResultSlot = inventory.getHolder() == null
                && (inventory.getType() == InventoryType.WORKBENCH
                || inventory.getType() == InventoryType.CRAFTING
                || inventory.getType() == InventoryType.SMITHING
                || inventory.getType() == InventoryType.ANVIL
                || inventory.getType() == InventoryType.GRINDSTONE
                || inventory.getType() == InventoryType.STONECUTTER);

        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (skipResultSlot && slot == 0 && (inventory.getType() == InventoryType.WORKBENCH
                    || inventory.getType() == InventoryType.CRAFTING)) {
                continue;
            }
            if (skipResultSlot && slot == 3 && inventory.getType() == InventoryType.SMITHING) {
                continue;
            }
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType().isAir()) {
                continue;
            }
            TransformResult res = tagHandler.transformTree(item, s ->
                    inspectAndNormalizeStack(s, holderLabel, ownerUuid, ownerName,
                            seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
            if (res.modified()) {
                inventory.setItem(slot, res.stack());
            }
        }
    }

    private void inspectEquipment(
            EntityEquipment equipment,
            String holderLabel,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> countsSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            boolean treatUntaggedAsLegacy
    ) {
        if (equipment == null) {
            return;
        }
        TransformResult helmet = tagHandler.transformTree(equipment.getHelmet(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (helmet.modified()) equipment.setHelmet(helmet.stack());

        TransformResult chest = tagHandler.transformTree(equipment.getChestplate(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (chest.modified()) equipment.setChestplate(chest.stack());

        TransformResult legs = tagHandler.transformTree(equipment.getLeggings(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (legs.modified()) equipment.setLeggings(legs.stack());

        TransformResult boots = tagHandler.transformTree(equipment.getBoots(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (boots.modified()) equipment.setBoots(boots.stack());

        TransformResult main = tagHandler.transformTree(equipment.getItemInMainHand(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (main.modified()) equipment.setItemInMainHand(main.stack());

        TransformResult off = tagHandler.transformTree(equipment.getItemInOffHand(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, countsSink, dirtyRecordsSink, dupesRemoved, treatUntaggedAsLegacy));
        if (off.modified()) equipment.setItemInOffHand(off.stack());
    }

    private TransformResult inspectAndNormalizeStack(
            ItemStack stack,
            String holderLabel,
            UUID ownerUuid,
            String ownerName,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> countsSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            boolean treatUntaggedAsLegacy
    ) {
        ItemLimitRule rule = manager.getRule(stack.getType());
        if (rule == null) {
            return TransformResult.unchanged(stack);
        }

        if (!rule.usesUniqueLedger()) {
            if (countsSink != null) {
                countsSink.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
            }
            if (tagHandler.isPendingNew(stack)) {
                ItemStack updated = rule.tagStackable()
                        ? tagHandler.markStackableTracked(stack.clone())
                        : tagHandler.clearPendingOnly(stack.clone());
                return TransformResult.changed(updated);
            }
            return TransformResult.unchanged(stack);
        }

        Optional<UUID> existingIdOpt = tagHandler.readInstanceId(stack);
        boolean pendingNew = tagHandler.isPendingNew(stack);

        if (existingIdOpt.isPresent() && !pendingNew) {
            UUID id = existingIdOpt.get();
            if (!seenInstanceIds.add(id)) {
                if (manager.settings().antiDupe()) {
                    dupesRemoved[0] += stack.getAmount();
                    logger.warning("[AntiDupe] Удалён дубликат " + stack.getType()
                            + " UUID=" + id + " в " + holderLabel);
                    return TransformResult.changed(null);
                }
            }
            if (countsSink != null) {
                countsSink.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
            }
            ItemOrigin origin = tagHandler.readOrigin(stack);
            AcquisitionSource source = tagHandler.readSource(stack);
            String creator = tagHandler.readCreatorName(stack);
            long createdAt = tagHandler.readCreatedAt(stack, System.currentTimeMillis());
            manager.registerOrTouchInstance(id, stack.getType(), origin, source, ownerUuid, creator, createdAt, holderLabel, dirtyRecordsSink);
            return TransformResult.unchanged(stack);
        }

        long now = System.currentTimeMillis();
        ItemOrigin origin;
        if (pendingNew) {
            origin = ItemOrigin.TRACKED;
        } else if (tagHandler.hasAnyTrackingTag(stack)) {
            origin = tagHandler.readOrigin(stack);
        } else {
            origin = (treatUntaggedAsLegacy && !manager.settings().strictLimit())
                    ? ItemOrigin.LEGACY
                    : ItemOrigin.TRACKED;
        }

        AcquisitionSource source = pendingNew ? tagHandler.readSource(stack) : AcquisitionSource.DISCOVERED;
        String creator = pendingNew ? tagHandler.readCreatorName(stack) : (ownerName == null ? "discovered" : ownerName);
        UUID assignedId = UUID.randomUUID();
        seenInstanceIds.add(assignedId);
        if (countsSink != null) {
            countsSink.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
        }
        manager.registerOrTouchInstance(assignedId, stack.getType(), origin, source, ownerUuid, creator, now, holderLabel, dirtyRecordsSink);
        ItemStack stamped = tagHandler.stampUniqueInstance(stack.clone(), assignedId, origin, source, creator, now);
        return TransformResult.changed(stamped);
    }

    private record TrimCandidate(
            Player ownerPlayer,
            Supplier<ItemStack> getter,
            Consumer<ItemStack> setter,
            int priorityTier,
            long createdAt
    ) {
    }

    private long suppressExcessItems() {
        long totalTrimmed = 0L;
        boolean strict = manager.settings().strictLimit();

        for (MaterialQuotaView view : manager.getAllQuotaViews()) {
            ItemLimitRule rule = view.rule();
            long excess = view.effectiveTotal() - rule.limit();
            if (excess <= 0) {
                manager.clearResolvedExcessLog(rule.material());
                continue;
            }

            List<TrimCandidate> candidates = collectTrimCandidates(rule, strict);
            candidates.sort(Comparator
                    .comparingInt(TrimCandidate::priorityTier)
                    .thenComparing(Comparator.comparingLong(TrimCandidate::createdAt).reversed()));

            long[] remaining = {excess};
            Set<UUID> retiredIds = new HashSet<>();
            Map<Player, Long> removedFromPlayers = new HashMap<>();

            for (TrimCandidate candidate : candidates) {
                if (remaining[0] <= 0) {
                    break;
                }
                ItemStack current = candidate.getter().get();
                if (current == null || current.getType().isAir()) {
                    continue;
                }
                long before = remaining[0];
                TransformResult res = tagHandler.transformTree(current,
                        s -> trimSingleStack(s, rule, strict, remaining, retiredIds));
                if (res.modified()) {
                    candidate.setter().accept(res.stack());
                    long delta = before - remaining[0];
                    if (delta > 0 && candidate.ownerPlayer() != null) {
                        removedFromPlayers.merge(candidate.ownerPlayer(), delta, Long::sum);
                    }
                }
            }

            long suppressed = excess - remaining[0];
            if (!retiredIds.isEmpty()) {
                manager.retireInstances(retiredIds, "excess-suppression");
            }
            totalTrimmed += suppressed;

            for (Map.Entry<Player, Long> entry : removedFromPlayers.entrySet()) {
                Player p = entry.getKey();
                if (p.isOnline()) {
                    messages.send(p, "excess-removed", Map.of(
                            "item", rule.displayName(),
                            "material", rule.material().name(),
                            "limit", Long.toString(rule.limit()),
                            "removed", Long.toString(entry.getValue())
                    ));
                    if (manager.settings().denySoundEnabled()) {
                        messages.playSound(p, manager.settings().denySound());
                    }
                }
            }

            manager.logUnresolvedExcessOnce(rule.material(), excess, suppressed);
        }

        if (totalTrimmed > 0) {
            runFullReconcile(false);
        }
        return totalTrimmed;
    }

    private List<TrimCandidate> collectTrimCandidates(ItemLimitRule rule, boolean strict) {
        List<TrimCandidate> list = new ArrayList<>();
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());

        for (Player player : Bukkit.getOnlinePlayers()) {
            collectFromInventory(player.getInventory(), player, rule, strict, visited, list);
            collectFromInventory(player.getEnderChest(), player, rule, strict, visited, list);
            ItemStack cursor = player.getItemOnCursor();
            if (cursor != null && !cursor.getType().isAir()) {
                evaluateRootCandidate(cursor, rule, strict).ifPresent(meta ->
                        list.add(new TrimCandidate(player, player::getItemOnCursor, player::setItemOnCursor, meta[0].intValue(), meta[1])));
            }
        }

        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                for (BlockState state : chunk.getTileEntities(false)) {
                    if (state instanceof Chest chest) {
                        collectFromInventory(chest.getBlockInventory(), null, rule, strict, visited, list);
                    } else if (state instanceof InventoryHolder holder) {
                        collectFromInventory(holder.getInventory(), null, rule, strict, visited, list);
                    }
                }
                for (Entity entity : chunk.getEntities()) {
                    if (entity instanceof Player) {
                        continue;
                    }
                    if (entity instanceof Item itemEntity) {
                        evaluateRootCandidate(itemEntity.getItemStack(), rule, strict).ifPresent(meta ->
                                list.add(new TrimCandidate(null, itemEntity::getItemStack, updated -> {
                                    if (updated == null || updated.getType().isAir()) {
                                        itemEntity.remove();
                                    } else {
                                        itemEntity.setItemStack(updated);
                                    }
                                }, meta[0].intValue(), meta[1])));
                    } else if (entity instanceof InventoryHolder holder) {
                        collectFromInventory(holder.getInventory(), null, rule, strict, visited, list);
                    }
                    if (entity instanceof ItemFrame frame && !frame.getItem().getType().isAir()) {
                        evaluateRootCandidate(frame.getItem(), rule, strict).ifPresent(meta ->
                                list.add(new TrimCandidate(null, frame::getItem,
                                        updated -> frame.setItem(updated == null ? ItemStack.empty() : updated),
                                        meta[0].intValue(), meta[1])));
                    }
                    if (entity instanceof LivingEntity living && !(entity instanceof AbstractHorse)) {
                        EntityEquipment eq = living.getEquipment();
                        if (eq != null) {
                            evaluateRootCandidate(eq.getItemInMainHand(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getItemInMainHand, eq::setItemInMainHand, meta[0].intValue(), meta[1])));
                            evaluateRootCandidate(eq.getItemInOffHand(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getItemInOffHand, eq::setItemInOffHand, meta[0].intValue(), meta[1])));
                            evaluateRootCandidate(eq.getHelmet(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getHelmet, eq::setHelmet, meta[0].intValue(), meta[1])));
                            evaluateRootCandidate(eq.getChestplate(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getChestplate, eq::setChestplate, meta[0].intValue(), meta[1])));
                            evaluateRootCandidate(eq.getLeggings(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getLeggings, eq::setLeggings, meta[0].intValue(), meta[1])));
                            evaluateRootCandidate(eq.getBoots(), rule, strict).ifPresent(meta ->
                                    list.add(new TrimCandidate(null, eq::getBoots, eq::setBoots, meta[0].intValue(), meta[1])));
                        }
                    }
                }
            }
        }
        return list;
    }

    private void collectFromInventory(
            Inventory inv,
            Player owner,
            ItemLimitRule rule,
            boolean strict,
            Set<Inventory> visited,
            List<TrimCandidate> sink
    ) {
        if (inv == null || !visited.add(inv)) {
            return;
        }
        for (int slot = 0; slot < inv.getSize(); slot++) {
            ItemStack item = inv.getItem(slot);
            if (item == null || item.getType().isAir()) {
                continue;
            }
            final int targetSlot = slot;
            evaluateRootCandidate(item, rule, strict).ifPresent(meta ->
                    sink.add(new TrimCandidate(owner, () -> inv.getItem(targetSlot),
                            updated -> inv.setItem(targetSlot, updated), meta[0].intValue(), meta[1])));
        }
    }

    private Optional<Long[]> evaluateRootCandidate(ItemStack root, ItemLimitRule rule, boolean strict) {
        if (root == null || root.getType().isAir()) {
            return Optional.empty();
        }
        long[] bestTier = {Integer.MAX_VALUE};
        long[] newestTimestamp = {0L};
        tagHandler.transformTree(root, s -> {
            if (s.getType() == rule.material()) {
                ItemOrigin origin = tagHandler.readOrigin(s);
                boolean eligible = strict || origin == ItemOrigin.TRACKED || tagHandler.isStackableTracked(s);
                if (eligible) {
                    int tier = (origin == ItemOrigin.TRACKED || !tagHandler.hasAnyTrackingTag(s)) ? 0 : 1;
                    long ts = tagHandler.readCreatedAt(s, System.currentTimeMillis());
                    if (tier < bestTier[0] || (tier == bestTier[0] && ts > newestTimestamp[0])) {
                        bestTier[0] = tier;
                        newestTimestamp[0] = ts;
                    }
                }
            }
            return TransformResult.unchanged(s);
        });
        if (bestTier[0] == Integer.MAX_VALUE) {
            return Optional.empty();
        }
        return Optional.of(new Long[]{bestTier[0], newestTimestamp[0]});
    }

    private TransformResult trimSingleStack(
            ItemStack stack,
            ItemLimitRule rule,
            boolean strict,
            long[] remaining,
            Set<UUID> retiredIdsSink
    ) {
        if (remaining[0] <= 0 || stack.getType() != rule.material()) {
            return TransformResult.unchanged(stack);
        }

        if (rule.usesUniqueLedger()) {
            if (!strict && tagHandler.readOrigin(stack) != ItemOrigin.TRACKED) {
                return TransformResult.unchanged(stack);
            }
            tagHandler.readInstanceId(stack).ifPresent(retiredIdsSink::add);
            remaining[0] -= stack.getAmount();
            return TransformResult.changed(null);
        }

        if (!strict && !tagHandler.isStackableTracked(stack)) {
            return TransformResult.unchanged(stack);
        }
        int cut = (int) Math.min(remaining[0], stack.getAmount());
        remaining[0] -= cut;
        int left = stack.getAmount() - cut;
        if (left <= 0) {
            return TransformResult.changed(null);
        }
        ItemStack copy = stack.clone();
        copy.setAmount(left);
        return TransformResult.changed(copy);
    }

    private static String formatEntityLocation(Entity entity) {
        return entity.getWorld().getName() + ":"
                + entity.getLocation().getBlockX() + ","
                + entity.getLocation().getBlockY() + ","
                + entity.getLocation().getBlockZ();
    }
}
