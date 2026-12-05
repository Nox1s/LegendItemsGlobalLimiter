package com.nox1s;

import com.nox1s.api.LegendLimiterApi;
import com.nox1s.command.LiglCommand;
import com.nox1s.config.LimiterSettings;
import com.nox1s.config.MessageService;
import com.nox1s.listener.ItemCreationListener;
import com.nox1s.listener.ItemLifecycleListener;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.scanner.WorldScanEngine;
import com.nox1s.service.GlobalLimitManager;
import com.nox1s.storage.LedgerStorage;
import com.nox1s.tag.ItemTagHandler;
import org.bukkit.Material;
import org.bukkit.command.PluginCommand;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class LegendItemsGlobalLimiter extends JavaPlugin implements LegendLimiterApi {
    private static LegendLimiterApi apiInstance;

    private MessageService messageService;
    private ItemTagHandler tagHandler;
    private LedgerStorage storage;
    private GlobalLimitManager limitManager;
    private WorldScanEngine scanEngine;
    private BukkitTask backgroundScanTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        LimiterSettings settings = LimiterSettings.load(getConfig(), getLogger());
        this.messageService = new MessageService(this);
        this.tagHandler = new ItemTagHandler(this);

        File dbFile = new File(getDataFolder(), "limits.db");
        this.storage = new LedgerStorage(dbFile, getLogger());
        LedgerStorage.LoadedDatabaseState initialState = storage.initializeAndLoad();

        this.limitManager = new GlobalLimitManager(this, settings, tagHandler, storage, initialState);
        this.limitManager.applyConfiguredStalePurge();
        this.scanEngine = new WorldScanEngine(limitManager, tagHandler, messageService, getLogger());

        registerListenersAndCommands();
        getServer().getServicesManager().register(LegendLimiterApi.class, this, this, ServicePriority.Normal);
        apiInstance = this;

        scanEngine.runFullReconcile(settings.autoTrimExcessTracked());
        restartBackgroundScanner();

        getLogger().info("LegendItemsGlobalLimiter v" + getPluginMeta().getVersion()
                + " enabled. Active rules: " + settings.rules().size()
                + ", enforce-on-admins=" + settings.enforceOnAdmins()
                + ", strict-limit=" + settings.strictLimit() + ".");
    }

    @Override
    public void onDisable() {
        if (backgroundScanTask != null) {
            backgroundScanTask.cancel();
            backgroundScanTask = null;
        }
        getServer().getServicesManager().unregister(LegendLimiterApi.class, this);
        apiInstance = null;

        if (scanEngine != null && limitManager != null) {
            scanEngine.runFullReconcile(false);
            limitManager.flushShutdownToStorage();
        }
        if (storage != null) {
            storage.close();
        }
    }

    public void reloadAll() {
        reloadConfig();
        LimiterSettings updated = LimiterSettings.load(getConfig(), getLogger());
        messageService.reload();
        limitManager.updateSettings(updated);
        scanEngine.runFullReconcile(updated.autoTrimExcessTracked());
        restartBackgroundScanner();
    }

    private void restartBackgroundScanner() {
        if (backgroundScanTask != null) {
            backgroundScanTask.cancel();
            backgroundScanTask = null;
        }
        final long cycleInterval = limitManager.settings().cycleIntervalTicks();
        final long[] ticksSinceLastCycle = {0L};
        this.backgroundScanTask = getServer().getScheduler().runTaskTimer(this, () -> {
            ticksSinceLastCycle[0]++;
            if (ticksSinceLastCycle[0] >= cycleInterval) {
                ticksSinceLastCycle[0] = 0L;
                scanEngine.runIncrementalStep();
            } else {
                scanEngine.runIncrementalStepIfActive();
            }
        }, 20L, 1L);
    }

    private void registerListenersAndCommands() {
        var pm = getServer().getPluginManager();
        pm.registerEvents(new ItemCreationListener(this, limitManager, scanEngine, tagHandler, messageService), this);
        pm.registerEvents(new ItemLifecycleListener(this, limitManager, scanEngine, tagHandler), this);

        PluginCommand cmd = Objects.requireNonNull(getCommand("ligl"), "Command 'ligl' missing in plugin.yml");
        LiglCommand executor = new LiglCommand(this, limitManager, scanEngine, tagHandler, messageService);
        cmd.setExecutor(executor);
        cmd.setTabCompleter(executor);
    }

    public static Optional<LegendLimiterApi> api() {
        return Optional.ofNullable(apiInstance);
    }

    @Override
    public Optional<MaterialQuotaView> getQuota(Material material) {
        return Optional.ofNullable(limitManager.getQuotaView(material));
    }

    @Override
    public boolean canIssue(Material material, int amount) {
        return limitManager.canAcquire(material, amount);
    }

    @Override
    public Optional<ItemStack> tryIssueItem(
            ItemStack stack,
            UUID actorUuid,
            String actorName,
            String holderDescription
    ) {
        if (stack == null || stack.getType().isAir()) {
            return Optional.empty();
        }
        if (!limitManager.canAcquire(stack.getType(), stack.getAmount())) {
            return Optional.empty();
        }
        return Optional.of(limitManager.issueDirectItem(
                stack.clone(), AcquisitionSource.API, actorUuid, actorName, holderDescription));
    }

    @Override
    public ItemStack forceIssueItem(
            ItemStack stack,
            AcquisitionSource source,
            UUID actorUuid,
            String actorName,
            String holderDescription
    ) {
        return limitManager.issueDirectItem(
                stack.clone(),
                source == null ? AcquisitionSource.API : source,
                actorUuid,
                actorName,
                holderDescription
        );
    }
}
