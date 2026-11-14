package com.nox1s.limiter;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.logging.Logger;

public final class LimitConfig {
    private final Map<Material, LimitRule> rules;
    private final long scanIntervalTicks;

    private LimitConfig(Map<Material, LimitRule> rules, long scanIntervalTicks) {
        this.rules = Collections.unmodifiableMap(new EnumMap<>(rules));
        this.scanIntervalTicks = scanIntervalTicks;
    }

    public static LimitConfig load(FileConfiguration config, Logger logger) {
        Map<Material, LimitRule> rules = new EnumMap<>(Material.class);
        ConfigurationSection section = config.getConfigurationSection("items");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                ConfigurationSection item = section.getConfigurationSection(key);
                if (item == null || !item.getBoolean("enabled", true)) {
                    continue;
                }

                String materialName = item.getString("material", "");
                Material material = Material.matchMaterial(materialName);
                long limit = item.getLong("limit", -1L);

                if (material == null || !material.isItem() || limit < 0) {
                    logger.warning("Пропущено некорректное правило '" + key + "'. Проверь material и limit в config.yml.");
                    continue;
                }
                if (rules.containsKey(material)) {
                    logger.warning("Материал " + material + " указан более одного раза. Повторное правило пропущено.");
                    continue;
                }
                rules.put(material, new LimitRule(key, material, limit));
            }
        }

        long interval = Math.max(20L, config.getLong("scan-interval-ticks", 40L));
        return new LimitConfig(rules, interval);
    }

    public Map<Material, LimitRule> rules() {
        return rules;
    }

    public long scanIntervalTicks() {
        return scanIntervalTicks;
    }
}
