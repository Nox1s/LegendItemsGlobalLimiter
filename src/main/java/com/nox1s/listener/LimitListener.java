package com.nox1s.listener;

import com.nox1s.LegendItemsGlobalLimiter;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.inventory.ItemStack;

public final class LimitListener implements Listener {
    private final LegendItemsGlobalLimiter plugin;

    public LimitListener(LegendItemsGlobalLimiter plugin) { this.plugin = plugin; }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCreative(InventoryCreativeEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)
                || event.getClick() != ClickType.CREATIVE || bypasses(player)) return;
        ItemStack cursor = event.getCursor();
        if (cursor == null || cursor.getType().isAir() || plugin.getRule(cursor.getType()) == null) return;
        if (!plugin.reserveNewItem(cursor.getType(), cursor.getAmount())) {
            event.setCancelled(true);
            notifyLimit(player, cursor.getType());
            return;
        }
        event.setCursor(plugin.markNewItem(cursor.clone()));
        plugin.scheduleReconcile();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || bypasses(player)) return;
        ItemStack result = event.getCurrentItem();
        if (result == null || result.getType().isAir() || plugin.getRule(result.getType()) == null) return;
        // Shift-crafting is intentionally denied: one event can produce an unknown number of stacks.
        if (event.isShiftClick() || !plugin.reserveNewItem(result.getType(), result.getAmount())) {
            event.setCancelled(true);
            notifyLimit(player, result.getType());
            return;
        }
        event.setCurrentItem(plugin.markNewItem(result.clone()));
        plugin.scheduleReconcile();
    }

    private boolean bypasses(Player player) {
        return player.hasPermission("legenditemsgloballimiter.bypass");
    }

    private void notifyLimit(Player player, Material material) {
        player.sendMessage(plugin.message("limit-reached")
                .replace("%item%", material.name())
                .replace("%limit%", Long.toString(plugin.getRule(material).limit())));
    }
}
