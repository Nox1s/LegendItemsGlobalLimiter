package com.nox1s.tag;

import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ItemOrigin;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockState;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class ItemTagHandler {
    private static final int MAX_NESTING_DEPTH = 8;

    private final NamespacedKey instanceIdKey;
    private final NamespacedKey originKey;
    private final NamespacedKey pendingKey;
    private final NamespacedKey sourceKey;
    private final NamespacedKey creatorKey;
    private final NamespacedKey createdAtKey;
    private final NamespacedKey stackableTrackedKey;
    private final NamespacedKey legacyV1NewKey;

    public ItemTagHandler(Plugin plugin) {
        this.instanceIdKey = new NamespacedKey(plugin, "instance_id");
        this.originKey = new NamespacedKey(plugin, "origin");
        this.pendingKey = new NamespacedKey(plugin, "pending_new");
        this.sourceKey = new NamespacedKey(plugin, "source");
        this.creatorKey = new NamespacedKey(plugin, "creator");
        this.createdAtKey = new NamespacedKey(plugin, "created_at");
        this.stackableTrackedKey = new NamespacedKey(plugin, "tracked_stack");
        this.legacyV1NewKey = new NamespacedKey(plugin, "tracked_new_item");
    }

    public Optional<UUID> readInstanceId(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return Optional.empty();
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return Optional.empty();
        }
        String raw = meta.getPersistentDataContainer().get(instanceIdKey, PersistentDataType.STRING);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    public boolean hasAnyTrackingTag(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return false;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.has(instanceIdKey, PersistentDataType.STRING)
                || pdc.has(originKey, PersistentDataType.STRING)
                || pdc.has(stackableTrackedKey, PersistentDataType.BYTE)
                || pdc.has(legacyV1NewKey, PersistentDataType.BYTE)
                || pdc.has(pendingKey, PersistentDataType.BYTE);
    }

    public ItemOrigin readOrigin(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return ItemOrigin.LEGACY;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return ItemOrigin.LEGACY;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        String originRaw = pdc.get(originKey, PersistentDataType.STRING);
        if (originRaw != null) {
            return ItemOrigin.fromString(originRaw);
        }
        if (pdc.has(stackableTrackedKey, PersistentDataType.BYTE)
                || pdc.has(legacyV1NewKey, PersistentDataType.BYTE)
                || pdc.has(pendingKey, PersistentDataType.BYTE)) {
            return ItemOrigin.TRACKED;
        }
        return ItemOrigin.LEGACY;
    }

    public long readCreatedAt(ItemStack stack, long fallback) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return fallback;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return fallback;
        }
        Long val = meta.getPersistentDataContainer().get(createdAtKey, PersistentDataType.LONG);
        return val == null ? fallback : val;
    }

    public AcquisitionSource readSource(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return AcquisitionSource.DISCOVERED;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return AcquisitionSource.DISCOVERED;
        }
        return AcquisitionSource.fromString(
                meta.getPersistentDataContainer().get(sourceKey, PersistentDataType.STRING));
    }

    public String readCreatorName(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return "unknown";
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return "unknown";
        }
        String creator = meta.getPersistentDataContainer().get(creatorKey, PersistentDataType.STRING);
        return (creator == null || creator.isBlank()) ? "unknown" : creator;
    }

    public boolean isPendingNew(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = stack.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(pendingKey, PersistentDataType.BYTE);
    }

    public boolean isStackableTracked(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return false;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return false;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.has(stackableTrackedKey, PersistentDataType.BYTE)
                || pdc.has(legacyV1NewKey, PersistentDataType.BYTE)
                || ItemOrigin.TRACKED == readOrigin(stack);
    }

    public ItemStack stampUniqueInstance(
            ItemStack stack,
            UUID instanceId,
            ItemOrigin origin,
            AcquisitionSource source,
            String creatorName,
            long createdAt
    ) {
        if (stack == null || stack.getType().isAir()) {
            return stack;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return stack;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(instanceIdKey, PersistentDataType.STRING, instanceId.toString());
        pdc.set(originKey, PersistentDataType.STRING, origin.name());
        pdc.set(sourceKey, PersistentDataType.STRING, source.name());
        pdc.set(createdAtKey, PersistentDataType.LONG, createdAt);
        if (creatorName != null && !creatorName.isBlank()) {
            pdc.set(creatorKey, PersistentDataType.STRING, creatorName);
        }
        pdc.remove(pendingKey);
        stack.setItemMeta(meta);
        return stack;
    }

    public ItemStack markPendingAcquisition(ItemStack stack, AcquisitionSource source, String creatorName) {
        if (stack == null || stack.getType().isAir()) {
            return stack;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return stack;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(pendingKey, PersistentDataType.BYTE, (byte) 1);
        pdc.set(originKey, PersistentDataType.STRING, ItemOrigin.TRACKED.name());
        pdc.set(sourceKey, PersistentDataType.STRING, source.name());
        pdc.set(createdAtKey, PersistentDataType.LONG, System.currentTimeMillis());
        if (creatorName != null && !creatorName.isBlank()) {
            pdc.set(creatorKey, PersistentDataType.STRING, creatorName);
        }
        stack.setItemMeta(meta);
        return stack;
    }

    public ItemStack markStackableTracked(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return stack;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return stack;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(stackableTrackedKey, PersistentDataType.BYTE, (byte) 1);
        pdc.remove(pendingKey);
        stack.setItemMeta(meta);
        return stack;
    }

    public ItemStack clearPendingOnly(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return stack;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return stack;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        if (pdc.has(pendingKey, PersistentDataType.BYTE)) {
            pdc.remove(pendingKey);
            pdc.remove(originKey);
            pdc.remove(sourceKey);
            pdc.remove(creatorKey);
            pdc.remove(createdAtKey);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public Map<Material, Long> countMaterialsInTree(ItemStack root, Set<Material> targetMaterials) {
        if (root == null || root.getType().isAir() || targetMaterials == null || targetMaterials.isEmpty()) {
            return Map.of();
        }
        Map<Material, Long> counts = new EnumMap<>(Material.class);
        countMaterialsRecursive(root, targetMaterials, counts, 0);
        return counts;
    }

    private void countMaterialsRecursive(
            ItemStack stack,
            Set<Material> targets,
            Map<Material, Long> sink,
            int depth
    ) {
        if (stack == null || stack.getType().isAir() || depth > MAX_NESTING_DEPTH) {
            return;
        }
        if (targets.contains(stack.getType())) {
            sink.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
        }
        if (!stack.hasItemMeta()) {
            return;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof BlockStateMeta blockMeta && blockMeta.hasBlockState()) {
            BlockState state = blockMeta.getBlockState();
            if (state instanceof InventoryHolder holder) {
                for (ItemStack nested : holder.getInventory().getContents()) {
                    countMaterialsRecursive(nested, targets, sink, depth + 1);
                }
            }
        }
        if (meta instanceof BundleMeta bundleMeta && bundleMeta.hasItems()) {
            for (ItemStack nested : bundleMeta.getItems()) {
                countMaterialsRecursive(nested, targets, sink, depth + 1);
            }
        }
    }

    public Set<UUID> extractAllInstanceIds(ItemStack root) {
        Set<UUID> result = new HashSet<>();
        collectIdsRecursive(root, result, 0);
        return result;
    }

    private void collectIdsRecursive(ItemStack stack, Set<UUID> sink, int depth) {
        if (stack == null || stack.getType().isAir() || depth > MAX_NESTING_DEPTH) {
            return;
        }
        readInstanceId(stack).ifPresent(sink::add);
        if (!stack.hasItemMeta()) {
            return;
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof BlockStateMeta blockMeta && blockMeta.hasBlockState()) {
            BlockState state = blockMeta.getBlockState();
            if (state instanceof InventoryHolder holder) {
                for (ItemStack nested : holder.getInventory().getContents()) {
                    collectIdsRecursive(nested, sink, depth + 1);
                }
            }
        }
        if (meta instanceof BundleMeta bundleMeta && bundleMeta.hasItems()) {
            for (ItemStack nested : bundleMeta.getItems()) {
                collectIdsRecursive(nested, sink, depth + 1);
            }
        }
    }

    public TransformResult transformTree(ItemStack stack, Function<ItemStack, TransformResult> processor) {
        return transformRecursive(stack, processor, 0);
    }

    private TransformResult transformRecursive(
            ItemStack stack,
            Function<ItemStack, TransformResult> processor,
            int depth
    ) {
        if (stack == null || stack.getType().isAir() || depth > MAX_NESTING_DEPTH) {
            return new TransformResult(stack, false);
        }

        TransformResult direct = processor.apply(stack);
        ItemStack current = direct.stack();
        boolean changed = direct.modified();
        if (current == null || current.getType().isAir() || !current.hasItemMeta()) {
            return new TransformResult(current, changed);
        }

        ItemMeta meta = current.getItemMeta();
        boolean metaModified = false;

        if (meta instanceof BlockStateMeta blockMeta && blockMeta.hasBlockState()) {
            BlockState state = blockMeta.getBlockState();
            if (state instanceof InventoryHolder holder) {
                Inventory inv = holder.getInventory();
                boolean innerChanged = false;
                for (int slot = 0; slot < inv.getSize(); slot++) {
                    ItemStack nested = inv.getItem(slot);
                    if (nested == null || nested.getType().isAir()) {
                        continue;
                    }
                    TransformResult nestedRes = transformRecursive(nested, processor, depth + 1);
                    if (nestedRes.modified()) {
                        inv.setItem(slot, nestedRes.stack());
                        innerChanged = true;
                    }
                }
                if (innerChanged) {
                    blockMeta.setBlockState(state);
                    metaModified = true;
                }
            }
        }

        if (meta instanceof BundleMeta bundleMeta && bundleMeta.hasItems()) {
            List<ItemStack> original = bundleMeta.getItems();
            List<ItemStack> updatedList = new ArrayList<>(original.size());
            boolean bundleChanged = false;
            for (ItemStack nested : original) {
                TransformResult nestedRes = transformRecursive(nested, processor, depth + 1);
                if (nestedRes.modified()) {
                    bundleChanged = true;
                }
                if (nestedRes.stack() != null && !nestedRes.stack().getType().isAir()) {
                    updatedList.add(nestedRes.stack());
                }
            }
            if (bundleChanged) {
                bundleMeta.setItems(updatedList);
                metaModified = true;
            }
        }

        if (metaModified) {
            current.setItemMeta(meta);
            changed = true;
        }
        return new TransformResult(current, changed);
    }

    public record TransformResult(ItemStack stack, boolean modified) {
        public static TransformResult unchanged(ItemStack stack) {
            return new TransformResult(stack, false);
        }

        public static TransformResult changed(ItemStack stack) {
            return new TransformResult(stack == null || stack.getType() == Material.AIR ? null : stack, true);
        }
    }
}
