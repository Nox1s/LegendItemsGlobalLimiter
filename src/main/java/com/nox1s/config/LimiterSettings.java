package com.nox1s.config;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.permissions.Permissible;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.logging.Logger;

public record LimiterSettings(
        boolean enforceOnAdmins,
        boolean strictLimit,
        long cycleIntervalTicks,
        int chunksPerTick,
        boolean antiDupe,
        boolean autoTrimExcessTracked,
        int staleExpireDays,
        boolean denySoundEnabled,
        String denySound,
        boolean actionbarEnabled,
        Map<Material, ItemLimitRule> rules
) {
    public static final String BYPASS_PERMISSION = "legenditemsgloballimiter.bypass";

    public LimiterSettings {
        cycleIntervalTicks = Math.max(20L, cycleIntervalTicks);
        chunksPerTick = Math.max(1, chunksPerTick);
        staleExpireDays = Math.max(0, staleExpireDays);
        denySound = (denySound == null || denySound.isBlank()) ? "block.note_block.bass" : denySound;
        Map<Material, ItemLimitRule> copy = new EnumMap<>(Material.class);
        if (rules != null) {
            copy.putAll(rules);
        }
        rules = Collections.unmodifiableMap(copy);
    }

    public boolean canBypass(Permissible permissible) {
        if (enforceOnAdmins || permissible == null) {
            return false;
        }
        return permissible.hasPermission(BYPASS_PERMISSION);
    }

    public static LimiterSettings load(FileConfiguration config, Logger logger) {
        boolean enforceOnAdmins = config.getBoolean("enforcement.enforce-on-admins", true);
        boolean strictLimit = config.getBoolean("enforcement.strict-limit", true);

        long fallbackInterval = config.getLong("scan-interval-ticks", 100L);
        long cycleInterval = Math.max(20L, config.getLong("scanner.cycle-interval-ticks", fallbackInterval));
        int chunksPerTick = Math.max(1, config.getInt("scanner.chunks-per-tick", 25));
        boolean antiDupe = config.getBoolean("scanner.anti-dupe", true);
        boolean autoTrim = config.getBoolean("scanner.auto-trim-excess-tracked", true);
        int staleExpireDays = Math.max(0, config.getInt("ledger.stale-expire-days", 0));

        boolean denySoundEnabled = config.getBoolean("notifications.deny-sound-enabled", true);
        String denySound = config.getString("notifications.deny-sound", "block.note_block.bass");
        boolean actionbarEnabled = config.getBoolean("notifications.actionbar-enabled", true);

        boolean defCraft = config.getBoolean("defaults.control-craft", true);
        boolean defCrafter = config.getBoolean("defaults.control-crafter", true);
        boolean defSmithing = config.getBoolean("defaults.control-smithing", true);
        boolean defSmelting = config.getBoolean("defaults.control-smelting", true);
        boolean defCreative = config.getBoolean("defaults.control-creative", true);
        boolean defTrading = config.getBoolean("defaults.control-trading", true);
        boolean defLoot = config.getBoolean("defaults.control-loot", true);
        boolean defMobDrops = config.getBoolean("defaults.control-mob-drops", true);
        boolean defTagStackable = config.getBoolean("defaults.tag-stackable", false);

        Map<Material, ItemLimitRule> loadedRules = new EnumMap<>(Material.class);
        ConfigurationSection itemsSection = config.getConfigurationSection("items");
        if (itemsSection != null) {
            for (String key : itemsSection.getKeys(false)) {
                ConfigurationSection section = itemsSection.getConfigurationSection(key);
                if (section == null || !section.getBoolean("enabled", true)) {
                    continue;
                }

                String rawMaterial = section.getString("material", key);
                Material material = MaterialResolver.resolve(rawMaterial);
                long limit = section.getLong("limit", -1L);

                if (material == null || !material.isItem() || material.isAir() || limit < 0) {
                    logger.warning("[Config] Пропущено некорректное правило '" + key
                            + "' (material=" + rawMaterial + ", limit=" + limit + ").");
                    continue;
                }
                if (loadedRules.containsKey(material)) {
                    logger.warning("[Config] Дублирующееся правило для материала " + material
                            + " ('" + key + "') пропущено.");
                    continue;
                }

                boolean uniqueDefault = material.getMaxStackSize() == 1;
                boolean uniqueLedger = section.getBoolean("unique-ledger", uniqueDefault);
                String displayName = section.getString("display-name", material.name());

                ItemLimitRule rule = new ItemLimitRule(
                        key,
                        material,
                        displayName,
                        limit,
                        true,
                        uniqueLedger,
                        section.getBoolean("tag-stackable", defTagStackable),
                        section.getBoolean("control-craft", defCraft),
                        section.getBoolean("control-crafter", defCrafter),
                        section.getBoolean("control-smithing", defSmithing),
                        section.getBoolean("control-smelting", defSmelting),
                        section.getBoolean("control-creative", defCreative),
                        section.getBoolean("control-trading", defTrading),
                        section.getBoolean("control-loot", defLoot),
                        section.getBoolean("control-mob-drops", defMobDrops)
                );
                loadedRules.put(material, rule);
            }
        }

        return new LimiterSettings(
                enforceOnAdmins,
                strictLimit,
                cycleInterval,
                chunksPerTick,
                antiDupe,
                autoTrim,
                staleExpireDays,
                denySoundEnabled,
                denySound,
                actionbarEnabled,
                loadedRules
        );
    }
}
