package com.nox1s.command;

import com.nox1s.LegendItemsGlobalLimiter;
import com.nox1s.config.ItemLimitRule;
import com.nox1s.config.MaterialResolver;
import com.nox1s.config.MessageService;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.ReconcileReport;
import com.nox1s.model.TrackedItemRecord;
import com.nox1s.scanner.WorldScanEngine;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class LiglCommand implements CommandExecutor, TabCompleter {
    private static final String ADMIN_PERMISSION = "legenditemsgloballimiter.admin";
    private static final List<String> SUBCOMMANDS = List.of(
            "status", "reconcile", "inspect", "ledger", "purge-stale", "reload"
    );

    private final LegendItemsGlobalLimiter plugin;
    private final GlobalLimitManager manager;
    private final WorldScanEngine scanner;
    private final ItemTagHandler tagHandler;
    private final MessageService messages;

    public LiglCommand(
            LegendItemsGlobalLimiter plugin,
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

    @Override
    public boolean onCommand(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String label,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (args.length == 0) {
            handleStatus(sender);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status" -> handleStatus(sender);
            case "reconcile" -> handleReconcile(sender);
            case "inspect" -> handleInspect(sender);
            case "ledger" -> handleLedger(sender, args);
            case "purge-stale" -> handlePurgeStale(sender, args);
            case "reload" -> handleReload(sender);
            default -> messages.send(sender, "usage");
        }
        return true;
    }

    private void handleStatus(CommandSender sender) {
        List<MaterialQuotaView> views = manager.getAllQuotaViews();
        if (views.isEmpty()) {
            messages.send(sender, "status-empty");
            return;
        }
        messages.send(sender, "status-header");
        for (MaterialQuotaView view : views) {
            ItemLimitRule rule = view.rule();
            if (rule.usesUniqueLedger()) {
                messages.send(sender, "status-entry-unique", Map.of(
                        "item", rule.displayName(),
                        "material", rule.material().name(),
                        "current", Long.toString(view.effectiveTotal()),
                        "limit", Long.toString(rule.limit()),
                        "remaining", Long.toString(view.remaining()),
                        "tracked", Long.toString(view.activeTracked()),
                        "legacy", Long.toString(view.activeLegacy())
                ));
            } else {
                messages.send(sender, "status-entry-stackable", Map.of(
                        "item", rule.displayName(),
                        "material", rule.material().name(),
                        "current", Long.toString(view.effectiveTotal()),
                        "limit", Long.toString(rule.limit()),
                        "remaining", Long.toString(view.remaining()),
                        "online", Long.toString(view.onlineStackable()),
                        "offline", Long.toString(view.offlineStackable()),
                        "world", Long.toString(view.worldStackable())
                ));
            }
        }
    }

    private void handleReconcile(CommandSender sender) {
        ReconcileReport report = scanner.runFullReconcile(true);
        messages.send(sender, "reconcile-complete", Map.of(
                "rules", Integer.toString(report.rulesChecked()),
                "trimmed", Long.toString(report.trimmedTrackedItems()),
                "dupes", Long.toString(report.duplicatesRemoved())
        ));
    }

    private void handleInspect(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "player-only");
            return;
        }
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) {
            messages.send(sender, "inspect-empty-hand");
            return;
        }
        Optional<UUID> idOpt = tagHandler.readInstanceId(hand);
        if (idOpt.isEmpty()) {
            messages.send(sender, "inspect-untracked", Map.of("material", hand.getType().name()));
            return;
        }
        UUID id = idOpt.get();
        Optional<TrackedItemRecord> recOpt = manager.findRecord(id);
        String holder = recOpt.map(TrackedItemRecord::lastHolder).orElse("player:" + player.getName());
        String creator = recOpt.map(TrackedItemRecord::creatorName).orElseGet(() -> tagHandler.readCreatorName(hand));
        messages.send(sender, "inspect-info", Map.of(
                "material", hand.getType().name(),
                "id", id.toString(),
                "origin", tagHandler.readOrigin(hand).name(),
                "source", tagHandler.readSource(hand).name(),
                "creator", creator,
                "holder", holder
        ));
    }

    private void handleLedger(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "ledger-usage");
            return;
        }
        Material mat = MaterialResolver.resolve(args[1]);
        ItemLimitRule rule = manager.getRule(mat);
        if (mat == null || rule == null || !rule.usesUniqueLedger()) {
            messages.send(sender, "ledger-unknown-material", Map.of("material", args[1]));
            return;
        }
        List<TrackedItemRecord> records = manager.getRecordsForMaterial(mat);
        if (records.isEmpty()) {
            messages.send(sender, "ledger-empty", Map.of("material", mat.name()));
            return;
        }
        messages.send(sender, "ledger-header", Map.of(
                "material", mat.name(),
                "count", Integer.toString(records.size())
        ));
        int shown = Math.min(20, records.size());
        for (int i = 0; i < shown; i++) {
            TrackedItemRecord rec = records.get(i);
            messages.send(sender, "ledger-entry", Map.of(
                    "short_id", rec.instanceId().toString().substring(0, 8),
                    "origin", rec.origin().name(),
                    "source", rec.source().name(),
                    "holder", rec.lastHolder()
            ));
        }
    }

    private void handlePurgeStale(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.send(sender, "purge-usage");
            return;
        }
        int days;
        try {
            days = Integer.parseInt(args[1]);
        } catch (NumberFormatException ex) {
            messages.send(sender, "purge-invalid-days");
            return;
        }
        if (days <= 0) {
            messages.send(sender, "purge-invalid-days");
            return;
        }
        int removed = manager.purgeStaleRecords(days);
        messages.send(sender, "purge-complete", Map.of(
                "days", Integer.toString(days),
                "removed", Integer.toString(removed)
        ));
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadAll();
        messages.send(sender, "reloaded");
    }

    @Override
    public @Nullable List<String> onTabComplete(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String alias,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream().filter(sub -> sub.startsWith(prefix)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("ledger")) {
            String prefix = args[1].toUpperCase(Locale.ROOT);
            List<String> mats = new ArrayList<>();
            for (ItemLimitRule rule : manager.activeRules().values()) {
                if (rule.usesUniqueLedger() && rule.material().name().startsWith(prefix)) {
                    mats.add(rule.material().name());
                }
            }
            return mats;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("purge-stale")) {
            return List.of("7", "14", "30", "60");
        }
        return List.of();
    }
}
