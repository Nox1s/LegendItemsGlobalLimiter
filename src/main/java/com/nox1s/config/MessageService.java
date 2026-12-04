package com.nox1s.config;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class MessageService {
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY_SERIALIZER =
            LegacyComponentSerializer.legacyAmpersand();

    private final JavaPlugin plugin;
    private FileConfiguration messagesConfig;

    public MessageService(JavaPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        if (!file.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        YamlConfiguration loaded = YamlConfiguration.loadConfiguration(file);
        try (InputStream defStream = plugin.getResource("messages.yml")) {
            if (defStream != null) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                        new InputStreamReader(defStream, StandardCharsets.UTF_8));
                loaded.setDefaults(defaults);
            }
        } catch (Exception ignored) {
        }
        this.messagesConfig = loaded;
    }

    public void send(CommandSender receiver, String key) {
        send(receiver, key, Map.of());
    }

    public void send(CommandSender receiver, String key, Map<String, String> placeholders) {
        String text = rawWithPrefix(key, placeholders);
        if (text.isBlank()) {
            return;
        }
        for (String line : text.split("\\\\n|\\n")) {
            receiver.sendMessage(parse(line));
        }
    }

    public void sendActionBar(Player player, String key, Map<String, String> placeholders) {
        String raw = applyPlaceholders(resolveRaw(key), placeholders);
        if (!raw.isBlank()) {
            player.sendActionBar(parse(raw));
        }
    }

    public void playSound(Player player, String soundKey) {
        if (soundKey == null || soundKey.isBlank()) {
            return;
        }
        try {
            String normalized = soundKey.trim().toLowerCase();
            if (!normalized.contains(":")) {
                normalized = "minecraft:" + normalized;
            }
            Sound sound = Sound.sound(Key.key(normalized), Sound.Source.MASTER, 0.8f, 0.9f);
            player.playSound(sound);
        } catch (Exception ignored) {
        }
    }

    private String rawWithPrefix(String key, Map<String, String> placeholders) {
        String body = resolveRaw(key);
        if (body.isBlank()) {
            return "";
        }
        String prefix = resolveRaw("prefix");
        return applyPlaceholders(prefix + body, placeholders);
    }

    private String resolveRaw(String key) {
        if (messagesConfig != null && messagesConfig.contains(key)) {
            return messagesConfig.getString(key, "");
        }
        String legacy = plugin.getConfig().getString("messages." + key);
        if (legacy != null) {
            return legacy;
        }
        return messagesConfig != null ? messagesConfig.getString(key, "") : "";
    }

    private static String applyPlaceholders(String template, Map<String, String> placeholders) {
        if (template == null || template.isEmpty() || placeholders == null || placeholders.isEmpty()) {
            return template == null ? "" : template;
        }
        String result = template;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            result = result.replace("%" + entry.getKey() + "%", entry.getValue() == null ? "" : entry.getValue());
        }
        return result;
    }

    public static Component parse(String input) {
        if (input == null || input.isEmpty()) {
            return Component.empty();
        }
        if (input.indexOf('&') >= 0 || input.indexOf('§') >= 0) {
            return LEGACY_SERIALIZER.deserialize(input.replace('§', '&'));
        }
        return MINI_MESSAGE.deserialize(input);
    }
}
