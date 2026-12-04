package com.nox1s.scanner;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.model.AcquisitionSource;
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
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

public final class WorldScanEngine {
    private final GlobalLimitManager manager;
    private final ItemTagHandler tagHandler;
    private final Logger logger;

    private record ChunkCoord(UUID worldId, int x, int z) {
    }

    private final Deque<ChunkCoord> pendingChunks = new ArrayDeque<>();
    private final Set<Inventory> cycleVisitedInventories = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<UUID> cycleSeenInstanceIds = new HashSet<>();
    private final Map<Material, Long> cycleWorldStackables = new EnumMap<>(Material.class);
    private final List<TrackedItemRecord> cycleDirtyRecords = new ArrayList<>();
    private boolean cycleActive;

    public WorldScanEngine(GlobalLimitManager manager, ItemTagHandler tagHandler, Logger logger) {
        this.manager = manager;
        this.tagHandler = tagHandler;
        this.logger = logger;
    }

    public void resetIncrementalCycle() {
        pendingChunks.clear();
        cycleVisitedInventories.clear();
        cycleSeenInstanceIds.clear();
        cycleWorldStackables.clear();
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
        long[] newLegacy = {0L};

        while (processed < budget && !pendingChunks.isEmpty()) {
            ChunkCoord coord = pendingChunks.pollFirst();
            World world = Bukkit.getWorld(coord.worldId());
            if (world == null || !world.isChunkLoaded(coord.x(), coord.z())) {
                continue;
            }
            Chunk chunk = world.getChunkAt(coord.x(), coord.z());
            inspectChunk(
                    chunk, cycleVisitedInventories, cycleSeenInstanceIds,
                    cycleWorldStackables, cycleDirtyRecords, dupesRemoved, newLegacy
            );
            processed++;
        }

        if (pendingChunks.isEmpty()) {
            finishCycle(dupesRemoved[0]);
        }
    }

    private void startNewCycle() {
        resetIncrementalCycle();
        cycleActive = true;
        for (World world : Bukkit.getWorlds()) {
            UUID worldId = world.getUID();
            for (Chunk chunk : world.getLoadedChunks()) {
                pendingChunks.addLast(new ChunkCoord(worldId, chunk.getX(), chunk.getZ()));
            }
        }
    }

    private void finishCycle(long chunkDupesRemoved) {
        Map<Material, Long> onlineStackables = new EnumMap<>(Material.class);
        List<PlayerHoldingSnapshot> playerSnapshots = new ArrayList<>();
        long[] playerDupes = {chunkDupesRemoved};
        long[] newLegacy = {0L};

        for (Player player : Bukkit.getOnlinePlayers()) {
            playerSnapshots.add(inspectSinglePlayer(
                    player, cycleVisitedInventories, cycleSeenInstanceIds,
                    onlineStackables, cycleDirtyRecords, playerDupes, newLegacy
            ));
        }

        manager.updateScanSnapshots(onlineStackables, cycleWorldStackables, playerSnapshots, cycleDirtyRecords);
        resetIncrementalCycle();

        if (manager.settings().autoTrimExcessTracked()) {
            suppressExcessTrackedIfAny();
        }
    }

    public ReconcileReport runFullReconcile(boolean suppressExcess) {
        resetIncrementalCycle();
        Map<Material, ItemLimitRule> rules = manager.activeRules();
        if (rules.isEmpty()) {
            return new ReconcileReport(0, 0, 0, 0);
        }

        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenIds = new HashSet<>();
        Map<Material, Long> onlineStackables = new EnumMap<>(Material.class);
        Map<Material, Long> worldStackables = new EnumMap<>(Material.class);
        List<PlayerHoldingSnapshot> playerSnapshots = new ArrayList<>();
        List<TrackedItemRecord> dirtyRecords = new ArrayList<>();
        long[] dupesRemoved = {0L};
        long[] legacyRegistered = {0L};

        for (Player player : Bukkit.getOnlinePlayers()) {
            playerSnapshots.add(inspectSinglePlayer(
                    player, visited, seenIds, onlineStackables,
                    dirtyRecords, dupesRemoved, legacyRegistered
            ));
        }

        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                inspectChunk(
                        chunk, visited, seenIds, worldStackables,
                        dirtyRecords, dupesRemoved, legacyRegistered
                );
            }
        }

        manager.updateScanSnapshots(onlineStackables, worldStackables, playerSnapshots, dirtyRecords);

        long trimmedTotal = 0L;
        if (suppressExcess) {
            trimmedTotal = suppressExcessTrackedIfAny();
        }
        return new ReconcileReport(rules.size(), trimmedTotal, dupesRemoved[0], legacyRegistered[0]);
    }

    public PlayerHoldingSnapshot scanPlayerNow(Player player) {
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<UUID> seenInPlayer = new HashSet<>();
        Map<Material, Long> playerStackables = new EnumMap<>(Material.class);
        List<TrackedItemRecord> dirty = new ArrayList<>();
        long[] dupes = {0L};
        long[] legacy = {0L};

        PlayerHoldingSnapshot snapshot = inspectSinglePlayer(
                player, visited, seenInPlayer, playerStackables, dirty, dupes, legacy
        );

        for (Entity nearby : player.getNearbyEntities(4.0, 4.0, 4.0)) {
            if (nearby instanceof Item droppedItem) {
                ItemStack stack = droppedItem.getItemStack();
                if (tagHandler.isPendingNew(stack)) {
                    String holder = "drop@" + formatEntityLocation(droppedItem);
                    TransformResult res = tagHandler.transformTree(stack, s ->
                            inspectAndNormalizeStack(s, holder, player.getUniqueId(), player.getName(),
                                    seenInPlayer, null, dirty, dupes, legacy));
                    if (res.modified()) {
                        if (res.stack() == null || res.stack().getType().isAir()) {
                            droppedItem.remove();
                        } else {
                            droppedItem.setItemStack(res.stack());
                        }
                    }
                }
            }
        }

        if (!dirty.isEmpty()) {
            manager.updateScanSnapshots(
                    recountAllOnlineStackables(),
                    getCachedWorldStackables(),
                    List.of(snapshot),
                    dirty
            );
        } else {
            manager.updateSinglePlayerSnapshot(snapshot);
        }
        return snapshot;
    }

    private Map<Material, Long> recountAllOnlineStackables() {
        Map<Material, Long> totals = new EnumMap<>(Material.class);
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Player online : Bukkit.getOnlinePlayers()) {
            accumulateStackablesInInventory(online.getInventory(), visited, totals);
            accumulateStackablesInInventory(online.getEnderChest(), visited, totals);
            accumulateStackablesInStack(online.getItemOnCursor(), totals);
            Inventory top = getVirtualTopInventory(online);
            if (top != null) {
                accumulateStackablesInInventory(top, visited, totals);
            }
        }
        return totals;
    }

    private Map<Material, Long> getCachedWorldStackables() {
        Map<Material, Long> current = new EnumMap<>(Material.class);
        for (MaterialQuotaView view : manager.getAllQuotaViews()) {
            if (!view.rule().usesUniqueLedger() && view.worldStackable() > 0) {
                current.put(view.rule().material(), view.worldStackable());
            }
        }
        return current;
    }

    private void accumulateStackablesInInventory(Inventory inv, Set<Inventory> visited, Map<Material, Long> sink) {
        if (inv == null || !visited.add(inv)) {
            return;
        }
        for (int slot = 0; slot < inv.getSize(); slot++) {
            accumulateStackablesInStack(inv.getItem(slot), sink);
        }
    }

    private void accumulateStackablesInStack(ItemStack stack, Map<Material, Long> sink) {
        if (stack == null || stack.getType().isAir()) {
            return;
        }
        tagHandler.transformTree(stack, s -> {
            ItemLimitRule rule = manager.getRule(s.getType());
            if (rule != null && !rule.usesUniqueLedger()) {
                sink.merge(s.getType(), (long) s.getAmount(), Long::sum);
            }
            return TransformResult.unchanged(s);
        });
    }

    private PlayerHoldingSnapshot inspectSinglePlayer(
            Player player,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> globalOnlineStackablesSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            long[] legacyRegistered
    ) {
        Map<Material, Long> playerOwnStackables = new EnumMap<>(Material.class);
        String holder = "player:" + player.getName();
        UUID pUuid = player.getUniqueId();
        String pName = player.getName();

        inspectInventory(player.getInventory(), holder, pUuid, pName, visitedInventories,
                seenInstanceIds, playerOwnStackables, dirtyRecordsSink, dupesRemoved, legacyRegistered);
        inspectInventory(player.getEnderChest(), "enderchest:" + pName, pUuid, pName, visitedInventories,
                seenInstanceIds, playerOwnStackables, dirtyRecordsSink, dupesRemoved, legacyRegistered);

        ItemStack cursor = player.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            TransformResult cursorRes = tagHandler.transformTree(cursor, s ->
                    inspectAndNormalizeStack(s, "cursor:" + pName, pUuid, pName,
                            seenInstanceIds, playerOwnStackables, dirtyRecordsSink, dupesRemoved, legacyRegistered));
            if (cursorRes.modified()) {
                player.setItemOnCursor(cursorRes.stack());
            }
        }

        Inventory virtualTop = getVirtualTopInventory(player);
        if (virtualTop != null) {
            inspectInventory(virtualTop, "workbench:" + pName, pUuid, pName, visitedInventories,
                    seenInstanceIds, playerOwnStackables, dirtyRecordsSink, dupesRemoved, legacyRegistered);
        }

        if (globalOnlineStackablesSink != null) {
            playerOwnStackables.forEach((mat, count) -> globalOnlineStackablesSink.merge(mat, count, Long::sum));
        }

        return new PlayerHoldingSnapshot(pUuid, pName, playerOwnStackables, System.currentTimeMillis());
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

    private void inspectChunk(
            Chunk chunk,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> worldStackablesSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            long[] legacyRegistered
    ) {
        for (BlockState state : chunk.getTileEntities(false)) {
            if (state instanceof Chest
                    && state.getBlockData() instanceof org.bukkit.block.data.type.Chest chestData
                    && chestData.getType() == org.bukkit.block.data.type.Chest.Type.RIGHT) {
                continue;
            }
            if (state instanceof InventoryHolder holder) {
                String loc = "block:" + state.getWorld().getName()
                        + "@" + state.getX() + "," + state.getY() + "," + state.getZ();
                inspectInventory(holder.getInventory(), loc, null, null, visitedInventories,
                        seenInstanceIds, worldStackablesSink, dirtyRecordsSink, dupesRemoved, legacyRegistered);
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
                                seenInstanceIds, worldStackablesSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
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
                                    seenInstanceIds, worldStackablesSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
                    if (res.modified()) {
                        frame.setItem(res.stack() == null ? ItemStack.empty() : res.stack());
                    }
                }
            }

            if (entity instanceof InventoryHolder holder) {
                inspectInventory(holder.getInventory(), entLoc, null, null, visitedInventories,
                        seenInstanceIds, worldStackablesSink, dirtyRecordsSink, dupesRemoved, legacyRegistered);
            }

            if (entity instanceof LivingEntity living && !(entity instanceof AbstractHorse)) {
                inspectEquipment(living.getEquipment(), entLoc, seenInstanceIds,
                        worldStackablesSink, dirtyRecordsSink, dupesRemoved, legacyRegistered);
            }
        }
    }

    private void inspectInventory(
            Inventory inventory,
            String holderLabel,
            UUID ownerUuid,
            String ownerName,
            Set<Inventory> visitedInventories,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> stackableSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            long[] legacyRegistered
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
                            seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
            if (res.modified()) {
                inventory.setItem(slot, res.stack());
            }
        }
    }

    private void inspectEquipment(
            EntityEquipment equipment,
            String holderLabel,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> stackableSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            long[] legacyRegistered
    ) {
        if (equipment == null) {
            return;
        }
        TransformResult helmet = tagHandler.transformTree(equipment.getHelmet(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (helmet.modified()) equipment.setHelmet(helmet.stack());

        TransformResult chest = tagHandler.transformTree(equipment.getChestplate(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (chest.modified()) equipment.setChestplate(chest.stack());

        TransformResult legs = tagHandler.transformTree(equipment.getLeggings(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (legs.modified()) equipment.setLeggings(legs.stack());

        TransformResult boots = tagHandler.transformTree(equipment.getBoots(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (boots.modified()) equipment.setBoots(boots.stack());

        TransformResult main = tagHandler.transformTree(equipment.getItemInMainHand(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (main.modified()) equipment.setItemInMainHand(main.stack());

        TransformResult off = tagHandler.transformTree(equipment.getItemInOffHand(), s ->
                inspectAndNormalizeStack(s, holderLabel, null, null, seenInstanceIds, stackableSink, dirtyRecordsSink, dupesRemoved, legacyRegistered));
        if (off.modified()) equipment.setItemInOffHand(off.stack());
    }

    private TransformResult inspectAndNormalizeStack(
            ItemStack stack,
            String holderLabel,
            UUID ownerUuid,
            String ownerName,
            Set<UUID> seenInstanceIds,
            Map<Material, Long> stackableSink,
            List<TrackedItemRecord> dirtyRecordsSink,
            long[] dupesRemoved,
            long[] legacyRegistered
    ) {
        ItemLimitRule rule = manager.getRule(stack.getType());
        if (rule == null) {
            return TransformResult.unchanged(stack);
        }

        if (!rule.usesUniqueLedger()) {
            if (stackableSink != null) {
                stackableSink.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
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
                    logger.warning("[AntiDupe] Removed duplicate " + stack.getType()
                            + " UUID=" + id + " at " + holderLabel);
                    return TransformResult.changed(null);
                }
            }
            ItemOrigin origin = tagHandler.readOrigin(stack);
            AcquisitionSource source = tagHandler.readSource(stack);
            String creator = tagHandler.readCreatorName(stack);
            manager.registerOrTouchInstance(id, stack.getType(), origin, source, ownerUuid, creator, holderLabel, dirtyRecordsSink);
            return TransformResult.unchanged(stack);
        }

        ItemOrigin origin = pendingNew ? ItemOrigin.TRACKED : tagHandler.readOrigin(stack);
        AcquisitionSource source = pendingNew ? tagHandler.readSource(stack) : AcquisitionSource.DISCOVERED;
        String creator = pendingNew ? tagHandler.readCreatorName(stack) : (ownerName == null ? "legacy" : ownerName);

        UUID assignedId = UUID.randomUUID();
        seenInstanceIds.add(assignedId);
        if (origin == ItemOrigin.LEGACY) {
            legacyRegistered[0]++;
        }
        manager.registerOrTouchInstance(assignedId, stack.getType(), origin, source, ownerUuid, creator, holderLabel, dirtyRecordsSink);
        ItemStack stamped = tagHandler.stampUniqueInstance(stack.clone(), assignedId, origin, source, creator);
        return TransformResult.changed(stamped);
    }

    private long suppressExcessTrackedIfAny() {
        long totalTrimmed = 0L;
        for (MaterialQuotaView view : manager.getAllQuotaViews()) {
            ItemLimitRule rule = view.rule();
            long excess = view.effectiveTotal() - rule.limit();
            if (excess <= 0) {
                continue;
            }
            Set<UUID> retiredIds = new HashSet<>();
            long removed = removeTrackedInLoadedWorld(rule, excess, retiredIds);
            if (!retiredIds.isEmpty()) {
                manager.retireInstances(retiredIds, "reconcile-excess-suppression");
            }
            totalTrimmed += removed;
            long unresolved = excess - removed;
            if (unresolved > 0) {
                logger.warning("[Reconcile] Excess for " + rule.material()
                        + " is " + excess + ", suppressed tracked: " + removed
                        + ". Remaining " + unresolved + " items are protected LEGACY or in offline storage.");
            }
        }
        if (totalTrimmed > 0) {
            runFullReconcile(false);
        }
        return totalTrimmed;
    }

    private long removeTrackedInLoadedWorld(ItemLimitRule rule, long targetToRemove, Set<UUID> retiredIdsSink) {
        long[] remaining = {targetToRemove};
        Set<Inventory> visited = Collections.newSetFromMap(new IdentityHashMap<>());

        for (Player player : Bukkit.getOnlinePlayers()) {
            trimInventory(player.getInventory(), rule, remaining, visited, retiredIdsSink);
            trimInventory(player.getEnderChest(), rule, remaining, visited, retiredIdsSink);
            if (remaining[0] > 0) {
                ItemStack cursor = player.getItemOnCursor();
                TransformResult res = tagHandler.transformTree(cursor, s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
                if (res.modified()) {
                    player.setItemOnCursor(res.stack());
                }
            }
            if (remaining[0] <= 0) {
                return targetToRemove;
            }
        }

        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                for (BlockState state : chunk.getTileEntities(false)) {
                    if (state instanceof Chest
                            && state.getBlockData() instanceof org.bukkit.block.data.type.Chest chestData
                            && chestData.getType() == org.bukkit.block.data.type.Chest.Type.RIGHT) {
                        continue;
                    }
                    if (state instanceof InventoryHolder holder) {
                        trimInventory(holder.getInventory(), rule, remaining, visited, retiredIdsSink);
                    }
                    if (remaining[0] <= 0) {
                        return targetToRemove;
                    }
                }
                for (Entity entity : chunk.getEntities()) {
                    if (entity instanceof Player) {
                        continue;
                    }
                    if (entity instanceof Item itemEntity) {
                        TransformResult res = tagHandler.transformTree(itemEntity.getItemStack(),
                                s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
                        if (res.modified()) {
                            if (res.stack() == null || res.stack().getType().isAir()) {
                                itemEntity.remove();
                            } else {
                                itemEntity.setItemStack(res.stack());
                            }
                        }
                    } else if (entity instanceof InventoryHolder holder) {
                        trimInventory(holder.getInventory(), rule, remaining, visited, retiredIdsSink);
                    }
                    if (entity instanceof ItemFrame frame && !frame.getItem().getType().isAir()) {
                        TransformResult res = tagHandler.transformTree(frame.getItem(),
                                s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
                        if (res.modified()) {
                            frame.setItem(res.stack() == null ? ItemStack.empty() : res.stack());
                        }
                    }
                    if (entity instanceof LivingEntity living && !(entity instanceof AbstractHorse)) {
                        trimEquipment(living.getEquipment(), rule, remaining, retiredIdsSink);
                    }
                    if (remaining[0] <= 0) {
                        return targetToRemove;
                    }
                }
            }
        }

        return targetToRemove - remaining[0];
    }

    private void trimInventory(
            Inventory inv,
            ItemLimitRule rule,
            long[] remaining,
            Set<Inventory> visited,
            Set<UUID> retiredIdsSink
    ) {
        if (inv == null || remaining[0] <= 0 || !visited.add(inv)) {
            return;
        }
        for (int slot = 0; slot < inv.getSize() && remaining[0] > 0; slot++) {
            ItemStack item = inv.getItem(slot);
            if (item == null || item.getType().isAir()) {
                continue;
            }
            TransformResult res = tagHandler.transformTree(item, s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
            if (res.modified()) {
                inv.setItem(slot, res.stack());
            }
        }
    }

    private void trimEquipment(
            EntityEquipment eq,
            ItemLimitRule rule,
            long[] remaining,
            Set<UUID> retiredIdsSink
    ) {
        if (eq == null || remaining[0] <= 0) {
            return;
        }
        TransformResult h = tagHandler.transformTree(eq.getHelmet(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (h.modified()) eq.setHelmet(h.stack());
        TransformResult c = tagHandler.transformTree(eq.getChestplate(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (c.modified()) eq.setChestplate(c.stack());
        TransformResult l = tagHandler.transformTree(eq.getLeggings(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (l.modified()) eq.setLeggings(l.stack());
        TransformResult b = tagHandler.transformTree(eq.getBoots(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (b.modified()) eq.setBoots(b.stack());
        TransformResult m = tagHandler.transformTree(eq.getItemInMainHand(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (m.modified()) eq.setItemInMainHand(m.stack());
        TransformResult o = tagHandler.transformTree(eq.getItemInOffHand(), s -> trimSingleStack(s, rule, remaining, retiredIdsSink));
        if (o.modified()) eq.setItemInOffHand(o.stack());
    }

    private TransformResult trimSingleStack(
            ItemStack stack,
            ItemLimitRule rule,
            long[] remaining,
            Set<UUID> retiredIdsSink
    ) {
        if (remaining[0] <= 0 || stack.getType() != rule.material()) {
            return TransformResult.unchanged(stack);
        }

        if (rule.usesUniqueLedger()) {
            if (tagHandler.readOrigin(stack) != ItemOrigin.TRACKED) {
                return TransformResult.unchanged(stack);
            }
            tagHandler.readInstanceId(stack).ifPresent(retiredIdsSink::add);
            remaining[0] -= stack.getAmount();
            return TransformResult.changed(null);
        }

        if (!tagHandler.isStackableTracked(stack)) {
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
