package com.nox1s.listener;

import com.nox1s.scanner.WorldScanEngine;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.player.PlayerItemBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Set;
import java.util.UUID;

public final class ItemLifecycleListener implements Listener {
    private final GlobalLimitManager manager;
    private final WorldScanEngine scanner;
    private final ItemTagHandler tagHandler;

    public ItemLifecycleListener(
            GlobalLimitManager manager,
            WorldScanEngine scanner,
            ItemTagHandler tagHandler
    ) {
        this.manager = manager;
        this.scanner = scanner;
        this.tagHandler = tagHandler;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        scanner.scanPlayerNow(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        scanner.scanPlayerNow(event.getPlayer());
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
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerItemBreak(PlayerItemBreakEvent event) {
        Set<UUID> brokenIds = tagHandler.extractAllInstanceIds(event.getBrokenItem());
        if (!brokenIds.isEmpty()) {
            manager.retireInstances(brokenIds, "durability-break");
        }
    }
}
