package com.nox1s.listener;

import com.nox1s.scanner.WorldScanEngine;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerItemBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;
import java.util.UUID;

public final class ItemLifecycleListener implements Listener {
    private final JavaPlugin plugin;
    private final GlobalLimitManager manager;
    private final WorldScanEngine scanner;
    private final ItemTagHandler tagHandler;
    private boolean quickSyncScheduled;

    public ItemLifecycleListener(
            JavaPlugin plugin,
            GlobalLimitManager manager,
            WorldScanEngine scanner,
            ItemTagHandler tagHandler
    ) {
        this.plugin = plugin;
        this.manager = manager;
        this.scanner = scanner;
        this.tagHandler = tagHandler;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        scanner.refreshPlayerState(event.getPlayer(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        scanner.onPlayerQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        scanner.onChunkLoad(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        scanner.onChunkUnload(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemPickup(EntityPickupItemEvent event) {
        scheduleQuickActiveSync();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        scheduleQuickActiveSync();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        scheduleQuickActiveSync();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        scheduleQuickActiveSync();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveEvent event) {
        if (!(event.getEntity() instanceof Item itemEntity)) {
            return;
        }
        EntityRemoveEvent.Cause cause = event.getCause();
        boolean permanentlyDestroyed = switch (cause) {
            case DEATH, DESPAWN, OUT_OF_WORLD -> true;
            default -> false;
        };
        if (!permanentlyDestroyed) {
            return;
        }
        Set<UUID> destroyedIds = tagHandler.extractAllInstanceIds(itemEntity.getItemStack());
        if (!destroyedIds.isEmpty()) {
            manager.retireInstances(destroyedIds, "item-entity-" + cause.name().toLowerCase());
        }
        Chunk chunk = itemEntity.getLocation().getChunk();
        if (plugin.isEnabled() && chunk.isLoaded()) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (chunk.isLoaded()) {
                    scanner.onChunkLoad(chunk);
                }
            });
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerItemBreak(PlayerItemBreakEvent event) {
        Set<UUID> brokenIds = tagHandler.extractAllInstanceIds(event.getBrokenItem());
        if (!brokenIds.isEmpty()) {
            manager.retireInstances(brokenIds, "durability-break");
        }
        scheduleQuickActiveSync();
    }

    private void scheduleQuickActiveSync() {
        if (quickSyncScheduled || !plugin.isEnabled()) {
            return;
        }
        quickSyncScheduled = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            quickSyncScheduled = false;
            scanner.reconcileActivePlayersAndNearbyChunks();
        });
    }
}
