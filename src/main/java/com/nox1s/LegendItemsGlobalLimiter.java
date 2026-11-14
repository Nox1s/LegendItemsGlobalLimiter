package com.nox1s;

import com.nox1s.limiter.ItemScanner;
import com.nox1s.limiter.LimitConfig;
import com.nox1s.limiter.LimitRule;
import com.nox1s.listener.LimitListener;
import com.nox1s.storage.SqliteStorage;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

public final class LegendItemsGlobalLimiter extends JavaPlugin {
    private final ItemScanner scanner = new ItemScanner();
    private final Map<Material, Long> observedCounts = new EnumMap<>(Material.class);

    private LimitConfig limitConfig;
    private SqliteStorage storage;
    private boolean reconcileScheduled;
    private final Map<Material, Long> pendingNewItems = new EnumMap<>(Material.class);
    private NamespacedKey newItemKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadPluginConfig();
        newItemKey = new NamespacedKey(this, "tracked_new_item");

        storage = new SqliteStorage(this);
        getServer().getPluginManager().registerEvents(new LimitListener(this), this);

        reconcileCounts();
        getServer().getScheduler().runTaskTimer(this, this::reconcileCounts,
                limitConfig.scanIntervalTicks(), limitConfig.scanIntervalTicks());

        getLogger().info("LegendItemsGlobalLimiter v" + getPluginMeta().getVersion() + " включён.");
    }

    @Override
    public void onDisable() {
        if (storage != null) {
            storage.saveSnapshot(Collections.unmodifiableMap(new EnumMap<>(observedCounts)));
            storage.close();
        }
    }

    public void reloadPluginConfig() {
        reloadConfig();
        limitConfig = LimitConfig.load(getConfig(), getLogger());
    }

    /** Schedules one coalesced reconciliation for the next tick. */
    public void scheduleReconcile() {
        if (reconcileScheduled || !isEnabled()) {
            return;
        }
        reconcileScheduled = true;
        getServer().getScheduler().runTask(this, () -> {
            reconcileScheduled = false;
            reconcileCounts();
        });
    }

    /** Recounts accessible item locations. This operation is strictly read-only. */
    public void reconcileCounts() {
        if (limitConfig == null) {
            return;
        }
        Map<Material, Long> snapshot = scanner.reconcile(limitConfig.rules().values(), newItemKey);
        observedCounts.clear();
        observedCounts.putAll(snapshot);
        pendingNewItems.clear();
        if (storage != null) {
            storage.saveSnapshot(snapshot);
        }
    }

    /** Kept as a compatibility alias for callers that only need a fresh count. */
    public void refreshCounts() {
        reconcileCounts();
    }


    /** Reserves capacity for an item that is about to be created by a supported event. */
    public boolean reserveNewItem(Material material, int amount) {
        LimitRule rule = getRule(material);
        if (rule == null || amount <= 0) return true;
        long pending = pendingNewItems.getOrDefault(material, 0L);
        if (getObservedCount(material) + pending + amount > rule.limit()) return false;
        pendingNewItems.merge(material, (long) amount, Long::sum);
        return true;
    }

    /** Marks a newly created stack so reconciliation can never confuse it with legacy items. */
    public ItemStack markNewItem(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return stack;
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(newItemKey, PersistentDataType.BYTE, (byte) 1);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public LimitRule getRule(Material material) {
        return limitConfig.rules().get(material);
    }

    public long getObservedCount(Material material) {
        return observedCounts.getOrDefault(material, 0L);
    }

    public String message(String key) {
        String prefix = getConfig().getString("messages.prefix", "");
        String body = getConfig().getString("messages." + key, "");
        return color(prefix + body);
    }

    private String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("legenditemsgloballimiter.admin")) {
            sender.sendMessage(message("no-permission"));
            return true;
        }
        if (args.length != 1) {
            sender.sendMessage(message("usage"));
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "reload" -> {
                reloadPluginConfig();
                reconcileCounts();
                sender.sendMessage(message("reloaded"));
            }
            case "reconcile" -> {
                reconcileCounts();
                sender.sendMessage(color("&aКоличество пересчитано. Существующие предметы не изменялись."));
            }
            case "status" -> {
                sender.sendMessage(message("status-header"));
                for (LimitRule rule : limitConfig.rules().values()) {
                    sender.sendMessage(message("status-entry")
                            .replace("%item%", rule.material().name())
                            .replace("%current%", Long.toString(getObservedCount(rule.material())))
                            .replace("%limit%", Long.toString(rule.limit())));
                }
            }
            default -> sender.sendMessage(message("usage"));
        }
        return true;
    }
}
