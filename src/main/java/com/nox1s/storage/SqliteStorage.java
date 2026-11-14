package com.nox1s.storage;

import org.bukkit.Material;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class SqliteStorage implements AutoCloseable {
    private final JavaPlugin plugin;
    private final String jdbcUrl;
    private final ExecutorService executor;

    public SqliteStorage(JavaPlugin plugin) {
        this.plugin = plugin;
        File database = new File(plugin.getDataFolder(), "limits.db");
        this.jdbcUrl = "jdbc:sqlite:" + database.getAbsolutePath();
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "LegendItemsGlobalLimiter-SQLite");
            thread.setDaemon(true);
            return thread;
        });
        executor.execute(this::initialize);
    }

    private void initialize() {
        try (Connection connection = DriverManager.getConnection(jdbcUrl);
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS item_counts (
                        material TEXT PRIMARY KEY,
                        item_count INTEGER NOT NULL CHECK(item_count >= 0),
                        updated_at INTEGER NOT NULL
                    )
                    """);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.SEVERE, "Не удалось инициализировать SQLite.", exception);
        }
    }

    public void saveSnapshot(Map<Material, Long> counts) {
        executor.execute(() -> {
            String sql = """
                    INSERT INTO item_counts(material, item_count, updated_at)
                    VALUES(?, ?, ?)
                    ON CONFLICT(material) DO UPDATE SET
                        item_count = excluded.item_count,
                        updated_at = excluded.updated_at
                    """;
            try (Connection connection = DriverManager.getConnection(jdbcUrl);
                 PreparedStatement statement = connection.prepareStatement(sql)) {
                connection.setAutoCommit(false);
                long now = System.currentTimeMillis();
                for (Map.Entry<Material, Long> entry : counts.entrySet()) {
                    statement.setString(1, entry.getKey().name());
                    statement.setLong(2, Math.max(0L, entry.getValue()));
                    statement.setLong(3, now);
                    statement.addBatch();
                }
                statement.executeBatch();
                connection.commit();
            } catch (SQLException exception) {
                plugin.getLogger().log(Level.SEVERE, "Не удалось сохранить статистику лимитов.", exception);
            }
        });
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
