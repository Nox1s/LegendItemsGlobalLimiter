package com.nox1s.limiter;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.ShulkerBox;
import org.bukkit.block.data.type.Chest.Type;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Counts accessible Bukkit item locations and removes only plugin-tagged new items. */
public final class ItemScanner {
    private final Map<Material, Long> counts = new EnumMap<>(Material.class);
    private final Set<Inventory> visitedInventories = Collections.newSetFromMap(new IdentityHashMap<>());

    public Map<Material, Long> scan(Iterable<LimitRule> rules) {
        collect(rules);
        return Map.copyOf(counts);
    }

    /** Reconciliation: legacy items are never changed; only tagged new items may be trimmed. */
    public Map<Material, Long> reconcile(Iterable<LimitRule> rules, NamespacedKey newItemKey) {
        collect(rules);
        for (LimitRule rule : rules) {
            long excess = counts.getOrDefault(rule.material(), 0L) - rule.limit();
            if (excess > 0) {
                long removed = removeTagged(rule.material(), excess, newItemKey);
                long unresolved = excess - removed;
                if (unresolved > 0) {
                    Bukkit.getLogger().warning("[LegendItemsGlobalLimiter] Для " + rule.material()
                            + " превышение составляет " + excess + ", но удалось подавить только "
                            + removed + " помеченных новых предметов. Защищённые предметы не затронуты; "
                            + "остаток превышения: " + unresolved + ".");
                }
            }
        }
        collect(rules);
        return Map.copyOf(counts);
    }

    private void collect(Iterable<LimitRule> rules) {
        counts.clear();
        visitedInventories.clear();
        for (LimitRule rule : rules) counts.put(rule.material(), 0L);
        for (Player player : Bukkit.getOnlinePlayers()) {
            countInventory(player.getInventory());
            countInventory(player.getEnderChest());
            countStack(player.getItemOnCursor());
        }
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) scanChunk(chunk);
        }
    }

    private void scanChunk(Chunk chunk) {
        for (BlockState captured : chunk.getTileEntities()) {
            BlockState state = captured.getBlock().getState();
            if (state instanceof Chest chest
                    && state.getBlockData() instanceof org.bukkit.block.data.type.Chest data
                    && data.getType() == Type.RIGHT) continue;
            if (state instanceof InventoryHolder holder) countInventory(holder.getInventory());
        }
        for (Entity entity : chunk.getEntities()) {
            // Online players were already counted explicitly (inventory, ender chest and cursor).
            // Player implements InventoryHolder, so counting it here would double every inventory.
            if (entity instanceof Player) continue;

            if (entity instanceof Item item) {
                countStack(item.getItemStack());
            } else if (entity instanceof InventoryHolder holder) {
                countInventory(holder.getInventory());
            }

            if (entity instanceof ItemFrame frame) {
                countStack(frame.getItem());
            } else if (entity instanceof ArmorStand stand) {
                countEquipment(stand.getEquipment());
            }
        }
    }

    private void countEquipment(EntityEquipment equipment) {
        if (equipment == null) return;
        countStack(equipment.getHelmet()); countStack(equipment.getChestplate());
        countStack(equipment.getLeggings()); countStack(equipment.getBoots());
        countStack(equipment.getItemInMainHand()); countStack(equipment.getItemInOffHand());
    }

    private void countInventory(Inventory inventory) {
        if (inventory == null || !visitedInventories.add(inventory)) return;
        for (int slot = 0; slot < inventory.getSize(); slot++) countStack(inventory.getItem(slot));
    }

    private void countStack(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return;
        if (counts.containsKey(stack.getType())) counts.merge(stack.getType(), (long) stack.getAmount(), Long::sum);
        if (stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box) {
            for (ItemStack nested : box.getInventory().getContents()) countStack(nested);
        }
    }

    private long removeTagged(Material material, long requested, NamespacedKey key) {
        long[] remaining = {requested};
        for (Player player : Bukkit.getOnlinePlayers()) {
            trimInventory(player.getInventory(), material, remaining, key);
            trimInventory(player.getEnderChest(), material, remaining, key);
            if (remaining[0] > 0) player.setItemOnCursor(trimStack(player.getItemOnCursor(), material, remaining, key));
            if (remaining[0] <= 0) return requested;
        }
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                for (BlockState captured : chunk.getTileEntities()) {
                    BlockState state = captured.getBlock().getState();
                    if (state instanceof Chest chest
                            && state.getBlockData() instanceof org.bukkit.block.data.type.Chest data
                            && data.getType() == Type.RIGHT) continue;
                    if (state instanceof InventoryHolder holder) trimInventory(holder.getInventory(), material, remaining, key);
                    if (remaining[0] <= 0) return requested;
                }
                for (Entity entity : chunk.getEntities()) {
                    // Never process player inventories a second time; they were handled above.
                    if (entity instanceof Player) continue;
                    if (entity instanceof Item item) {
                        ItemStack updated = trimStack(item.getItemStack(), material, remaining, key);
                        if (updated == null || updated.getType().isAir()) item.remove(); else item.setItemStack(updated);
                    } else if (entity instanceof InventoryHolder holder) {
                        trimInventory(holder.getInventory(), material, remaining, key);
                    }
                    if (entity instanceof ItemFrame frame) {
                        ItemStack updated = trimStack(frame.getItem(), material, remaining, key);
                        frame.setItem(updated == null ? new ItemStack(Material.AIR) : updated);
                    } else if (entity instanceof ArmorStand stand) {
                        trimEquipment(stand.getEquipment(), material, remaining, key);
                    }
                    if (remaining[0] <= 0) return requested;
                }
            }
        }
        return requested - remaining[0];
    }

    private void trimInventory(Inventory inventory, Material material, long[] remaining, NamespacedKey key) {
        if (inventory == null || remaining[0] <= 0) return;
        for (int slot = 0; slot < inventory.getSize() && remaining[0] > 0; slot++) {
            inventory.setItem(slot, trimStack(inventory.getItem(slot), material, remaining, key));
        }
    }

    private void trimEquipment(EntityEquipment equipment, Material material, long[] remaining, NamespacedKey key) {
        if (equipment == null || remaining[0] <= 0) return;
        equipment.setHelmet(trimStack(equipment.getHelmet(), material, remaining, key));
        equipment.setChestplate(trimStack(equipment.getChestplate(), material, remaining, key));
        equipment.setLeggings(trimStack(equipment.getLeggings(), material, remaining, key));
        equipment.setBoots(trimStack(equipment.getBoots(), material, remaining, key));
        equipment.setItemInMainHand(trimStack(equipment.getItemInMainHand(), material, remaining, key));
        equipment.setItemInOffHand(trimStack(equipment.getItemInOffHand(), material, remaining, key));
    }

    private ItemStack trimStack(ItemStack stack, Material material, long[] remaining, NamespacedKey key) {
        if (stack == null || stack.getType().isAir() || remaining[0] <= 0) return stack;
        if (stack.getType() == material && isTagged(stack, key)) {
            int removed = (int) Math.min(remaining[0], stack.getAmount());
            remaining[0] -= removed;
            int left = stack.getAmount() - removed;
            if (left <= 0) return null;
            stack.setAmount(left);
        }
        if (stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box) {
            Inventory inventory = box.getInventory();
            for (int slot = 0; slot < inventory.getSize() && remaining[0] > 0; slot++) {
                inventory.setItem(slot, trimStack(inventory.getItem(slot), material, remaining, key));
            }
            meta.setBlockState(box);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private boolean isTagged(ItemStack stack, NamespacedKey key) {
        ItemMeta meta = stack.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }
}
