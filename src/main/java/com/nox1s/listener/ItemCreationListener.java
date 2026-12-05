package com.nox1s.listener;

import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.MessageService;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.scanner.WorldScanEngine;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.service.QuotaCalculator;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseLootEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.FurnaceSmeltEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.SmithItemEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ItemCreationListener implements Listener {
    private final JavaPlugin plugin;
    private final GlobalLimitManager manager;
    private final WorldScanEngine scanner;
    private final ItemTagHandler tagHandler;
    private final MessageService messages;

    public ItemCreationListener(
            JavaPlugin plugin,
            GlobalLimitManager manager,
            WorldScanEngine scanner,
            ItemTagHandler tagHandler,
            MessageService messages
    ) {
        this.plugin = plugin;
        this.manager = manager;
        this.scanner = scanner;
        this.tagHandler = tagHandler;
        this.messages = messages;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerCraft(CraftItemEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        ItemStack result = event.getCurrentItem();
        if (result == null || result.getType().isAir()) {
            result = event.getRecipe().getResult();
        }
        if (result == null || result.getType().isAir()) {
            return;
        }

        ItemLimitRule rule = manager.getRule(result.getType());
        if (rule == null || !rule.controlCraft() || isNoOpClick(event, result)) {
            return;
        }

        int requestedAmount = event.isShiftClick()
                ? calculateShiftCraftOutput(event.getInventory(), result.getAmount())
                : result.getAmount();
        if (requestedAmount <= 0) {
            return;
        }

        if (!manager.settings().canBypass(player)) {
            long remaining = manager.getRemainingQuota(rule.material());
            if (remaining <= 0) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
            if (event.isShiftClick() && requestedAmount > remaining) {
                event.setCancelled(true);
                notifyShiftExceeds(player, rule, requestedAmount, remaining);
                return;
            }
            if (!manager.tryReserveForTick(rule.material(), requestedAmount)) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
        }

        if (rule.usesUniqueLedger() || rule.tagStackable()) {
            event.setCurrentItem(tagHandler.markPendingAcquisition(
                    result.clone(), AcquisitionSource.CRAFT, player.getName()));
        }
        schedulePlayerVerification(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCrafterAutocraft(CrafterCraftEvent event) {
        ItemStack result = event.getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        ItemLimitRule rule = manager.getRule(result.getType());
        if (rule == null || !rule.controlCrafter()) {
            return;
        }
        if (!manager.canAcquire(rule.material(), result.getAmount())) {
            event.setCancelled(true);
            return;
        }
        String loc = "crafter:" + event.getBlock().getWorld().getName()
                + "@" + event.getBlock().getX() + "," + event.getBlock().getY() + "," + event.getBlock().getZ();
        event.setResult(manager.issueDirectItem(
                result.clone(), AcquisitionSource.CRAFTER, null, "crafter", loc));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSmithing(SmithItemEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        ItemStack result = event.getCurrentItem();
        if (result == null || result.getType().isAir()) {
            return;
        }
        ItemLimitRule rule = manager.getRule(result.getType());
        if (rule == null || !rule.controlSmithing() || isNoOpClick(event, result)) {
            return;
        }

        if (!manager.settings().canBypass(player)) {
            int needed = event.isShiftClick()
                    ? calculateSmithingShiftAmount(event) * result.getAmount()
                    : result.getAmount();
            long remaining = manager.getRemainingQuota(rule.material());
            if (remaining <= 0) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
            if (event.isShiftClick() && needed > remaining) {
                event.setCancelled(true);
                notifyShiftExceeds(player, rule, needed, remaining);
                return;
            }
            if (!manager.tryReserveForTick(rule.material(), needed)) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
        }

        if (rule.usesUniqueLedger() || rule.tagStackable()) {
            event.setCurrentItem(tagHandler.markPendingAcquisition(
                    result.clone(), AcquisitionSource.SMITHING, player.getName()));
        }
        schedulePlayerVerification(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFurnaceSmelt(FurnaceSmeltEvent event) {
        ItemStack result = event.getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        ItemLimitRule rule = manager.getRule(result.getType());
        if (rule == null || !rule.controlSmelting()) {
            return;
        }
        if (!manager.canAcquire(rule.material(), result.getAmount())) {
            event.setCancelled(true);
            return;
        }
        String loc = "furnace:" + event.getBlock().getWorld().getName()
                + "@" + event.getBlock().getX() + "," + event.getBlock().getY() + "," + event.getBlock().getZ();
        event.setResult(manager.issueDirectItem(
                result.clone(), AcquisitionSource.SMELTING, null, "furnace", loc));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCreativeInventory(InventoryCreativeEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        Set<Material> trackedMaterials = manager.activeRules().keySet();
        if (trackedMaterials.isEmpty()) {
            return;
        }

        scanner.refreshPlayerState(player, false);

        ItemStack placed = event.getCursor();
        ItemStack replaced = event.getSlotType() == InventoryType.SlotType.OUTSIDE ? null : event.getCurrentItem();

        Map<Material, Long> afterCounts = tagHandler.countMaterialsInTree(placed, trackedMaterials);
        Map<Material, Long> beforeCounts = tagHandler.countMaterialsInTree(replaced, trackedMaterials);

        Set<Material> affected = new HashSet<>(afterCounts.keySet());
        affected.addAll(beforeCounts.keySet());

        boolean anyPositiveAddition = false;
        for (Material mat : affected) {
            ItemLimitRule rule = manager.getRule(mat);
            if (rule == null || !rule.controlCreative()) {
                continue;
            }
            long delta = afterCounts.getOrDefault(mat, 0L) - beforeCounts.getOrDefault(mat, 0L);
            if (delta > 0) {
                anyPositiveAddition = true;
                if (!manager.settings().canBypass(player) && !manager.tryReserveForTick(mat, (int) delta)) {
                    event.setCancelled(true);
                    Bukkit.getScheduler().runTask(plugin, player::updateInventory);
                    notifyLimitReached(player, rule);
                    return;
                }
            }
        }

        if (anyPositiveAddition && placed != null && !placed.getType().isAir()) {
            ItemLimitRule directRule = manager.getRule(placed.getType());
            if (directRule != null && (directRule.usesUniqueLedger() || directRule.tagStackable())) {
                event.setCursor(tagHandler.markPendingAcquisition(
                        placed.clone(), AcquisitionSource.CREATIVE, player.getName()));
            }
        }

        schedulePlayerVerification(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerchantTrade(InventoryClickEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory)) {
            return;
        }
        if (event.getSlotType() != InventoryType.SlotType.RESULT || event.getRawSlot() != 2) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        ItemStack result = event.getCurrentItem();
        if (result == null || result.getType().isAir()) {
            return;
        }
        ItemLimitRule rule = manager.getRule(result.getType());
        if (rule == null || !rule.controlTrading() || isNoOpClick(event, result)) {
            return;
        }

        if (!manager.settings().canBypass(player)) {
            long remaining = manager.getRemainingQuota(rule.material());
            if (remaining < result.getAmount()) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
            if (event.isShiftClick()) {
                event.setCancelled(true);
                notifyShiftExceeds(player, rule, result.getAmount() * 2, remaining);
                return;
            }
            if (!manager.tryReserveForTick(rule.material(), result.getAmount())) {
                event.setCancelled(true);
                notifyLimitReached(player, rule);
                return;
            }
        }

        if (rule.usesUniqueLedger() || rule.tagStackable()) {
            event.setCurrentItem(tagHandler.markPendingAcquisition(
                    result.clone(), AcquisitionSource.TRADING, player.getName()));
        }
        schedulePlayerVerification(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLootGenerate(LootGenerateEvent event) {
        var locObj = event.getLootContext().getLocation();
        String loc = "loot:" + event.getWorld().getName()
                + "@" + locObj.getBlockX() + "," + locObj.getBlockY() + "," + locObj.getBlockZ();
        filterGeneratedLootList(event.getLoot(), AcquisitionSource.LOOT, loc, true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVaultDispenseLoot(BlockDispenseLootEvent event) {
        List<ItemStack> mutable = new ArrayList<>(event.getDispensedLoot());
        String loc = "vault:" + event.getBlock().getWorld().getName()
                + "@" + event.getBlock().getX() + "," + event.getBlock().getY() + "," + event.getBlock().getZ();
        if (filterGeneratedLootList(mutable, AcquisitionSource.VAULT, loc, true)) {
            event.setDispensedLoot(mutable);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMobDeathDrops(EntityDeathEvent event) {
        if (event.getEntity() instanceof Player) {
            return;
        }
        String loc = "mob:" + event.getEntity().getType().name().toLowerCase()
                + "@" + event.getEntity().getWorld().getName();
        filterGeneratedLootList(event.getDrops(), AcquisitionSource.MOB_DROP, loc, false);
    }

    private boolean filterGeneratedLootList(
            List<ItemStack> items,
            AcquisitionSource source,
            String holderDescription,
            boolean isLootTable
    ) {
        if (items == null || items.isEmpty()) {
            return false;
        }
        boolean modified = false;
        Iterator<ItemStack> it = items.iterator();
        List<ItemStack> replacements = new ArrayList<>();

        while (it.hasNext()) {
            ItemStack stack = it.next();
            if (stack == null || stack.getType().isAir()) {
                continue;
            }
            ItemLimitRule rule = manager.getRule(stack.getType());
            if (rule == null) {
                continue;
            }
            if ((isLootTable && !rule.controlLoot()) || (!isLootTable && !rule.controlMobDrops())) {
                continue;
            }
            if (tagHandler.readInstanceId(stack).isPresent()) {
                continue;
            }

            long remaining = manager.getRemainingQuota(rule.material());
            if (remaining <= 0) {
                it.remove();
                modified = true;
                continue;
            }

            int allowed = (int) Math.min(remaining, stack.getAmount());
            if (allowed < stack.getAmount()) {
                stack.setAmount(allowed);
            }
            it.remove();
            replacements.add(manager.issueDirectItem(
                    stack.clone(), source, null, source.name().toLowerCase(), holderDescription));
            modified = true;
        }

        if (!replacements.isEmpty()) {
            items.addAll(replacements);
        }
        return modified;
    }

    private void schedulePlayerVerification(Player player) {
        if (!plugin.isEnabled() || !manager.markPlayerForTickVerification(player.getUniqueId())) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            manager.unmarkPlayerVerification(player.getUniqueId());
            if (player.isOnline()) {
                scanner.refreshPlayerState(player, true);
            }
        });
    }

    private static int calculateShiftCraftOutput(CraftingInventory inventory, int resultPerCraft) {
        ItemStack[] matrix = inventory.getMatrix();
        List<Integer> amounts = new ArrayList<>(matrix.length);
        for (ItemStack item : matrix) {
            if (item != null && !item.getType().isAir()) {
                amounts.add(item.getAmount());
            }
        }
        return QuotaCalculator.computeMaxShiftCraftAmount(
                amounts.stream().mapToInt(Integer::intValue).toArray(), resultPerCraft);
    }

    private static int calculateSmithingShiftAmount(SmithItemEvent event) {
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < 3 && i < event.getInventory().getSize(); i++) {
            ItemStack ingredient = event.getInventory().getItem(i);
            if (ingredient != null && !ingredient.getType().isAir()) {
                min = Math.min(min, ingredient.getAmount());
            }
        }
        return min == Integer.MAX_VALUE ? 1 : min;
    }

    private static boolean isNoOpClick(InventoryClickEvent event, ItemStack result) {
        ClickType click = event.getClick();
        if (click == ClickType.MIDDLE || click == ClickType.DOUBLE_CLICK || click == ClickType.WINDOW_BORDER_LEFT
                || click == ClickType.WINDOW_BORDER_RIGHT || click == ClickType.UNKNOWN) {
            return true;
        }
        if (click == ClickType.NUMBER_KEY) {
            int btn = event.getHotbarButton();
            if (btn >= 0) {
                ItemStack hotbar = event.getWhoClicked().getInventory().getItem(btn);
                return hotbar != null && !hotbar.getType().isAir();
            }
        }
        if (click == ClickType.SWAP_OFFHAND) {
            return !event.getWhoClicked().getInventory().getItemInOffHand().getType().isAir();
        }
        if (!event.isShiftClick() && (click == ClickType.LEFT || click == ClickType.RIGHT)) {
            ItemStack cursor = event.getCursor();
            if (cursor != null && !cursor.getType().isAir()) {
                if (!cursor.isSimilar(result)) {
                    return true;
                }
                return cursor.getAmount() + result.getAmount() > cursor.getMaxStackSize();
            }
        }
        return false;
    }

    private void notifyLimitReached(Player player, ItemLimitRule rule) {
        MaterialQuotaView view = manager.getQuotaView(rule.material());
        long current = view == null ? rule.limit() : view.effectiveTotal();
        Map<String, String> vars = Map.of(
                "item", rule.displayName(),
                "material", rule.material().name(),
                "current", Long.toString(current),
                "limit", Long.toString(rule.limit())
        );
        messages.send(player, "limit-reached", vars);
        if (manager.settings().actionbarEnabled()) {
            messages.sendActionBar(player, "limit-reached-actionbar", vars);
        }
        if (manager.settings().denySoundEnabled()) {
            messages.playSound(player, manager.settings().denySound());
        }
    }

    private void notifyShiftExceeds(Player player, ItemLimitRule rule, int attempted, long remaining) {
        Map<String, String> vars = Map.of(
                "item", rule.displayName(),
                "material", rule.material().name(),
                "amount", Integer.toString(attempted),
                "remaining", Long.toString(remaining),
                "limit", Long.toString(rule.limit())
        );
        messages.send(player, "shift-craft-exceeds", vars);
        if (manager.settings().denySoundEnabled()) {
            messages.playSound(player, manager.settings().denySound());
        }
    }
}
