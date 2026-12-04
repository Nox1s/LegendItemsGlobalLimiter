package com.nox1s.storage;

import com.nox1s.config.MaterialResolver;
import com.nox1s.model.AcquisitionSource;
import com.nox1s.model.ItemOrigin;
import com.nox1s.model.MaterialQuotaView;
import com.nox1s.model.PlayerHoldingSnapshot;
import com.nox1s.model.TrackedItemRecord;
import org.bukkit.Material;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class LedgerStorage implements AutoCloseable {
    private final String jdbcUrl;
    private final Logger logger;
    private final ExecutorService dbExecutor;
    private Connection connection;
    private volatile boolean closed;

    public record LoadedDatabaseState(
            List<TrackedItemRecord> activeInstances,
            Map<UUID, PlayerHoldingSnapshot> playerHoldings
    ) {
    }

    public LedgerStorage(File databaseFile, Logger logger) {
        this.logger = logger;
        File parent = databaseFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        this.jdbcUrl = "jdbc:sqlite:" + databaseFile.getAbsolutePath();
        this.dbExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "LegendItemsGlobalLimiter-SQLite");
            thread.setDaemon(true);
            return thread;
        });
    }

    public LoadedDatabaseState initializeAndLoad() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Connection conn = ensureConnection();
                createSchema(conn);
                List<TrackedItemRecord> instances = readActiveInstances(conn);
                Map<UUID, PlayerHoldingSnapshot> holdings = readPlayerHoldings(conn);
                return new LoadedDatabaseState(instances, holdings);
            } catch (SQLException ex) {
                logger.log(Level.SEVERE, "[SQLite] Failed to initialize database", ex);
                return new LoadedDatabaseState(List.of(), Map.of());
            }
        }, dbExecutor).join();
    }

    public void upsertInstancesAsync(Collection<TrackedItemRecord> records) {
        if (closed || records == null || records.isEmpty()) {
            return;
        }
        List<TrackedItemRecord> copy = List.copyOf(records);
        dbExecutor.execute(() -> {
            String sql = """
                    INSERT INTO tracked_instances (
                        instance_id, material, origin, source, creator_uuid,
                        creator_name, created_at, last_seen_at, last_holder, retired
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(instance_id) DO UPDATE SET
                        origin = excluded.origin,
                        last_seen_at = excluded.last_seen_at,
                        last_holder = excluded.last_holder,
                        retired = 0
                    """;
            try {
                Connection conn = ensureConnection();
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (TrackedItemRecord r : copy) {
                        ps.setString(1, r.instanceId().toString());
                        ps.setString(2, r.material().name());
                        ps.setString(3, r.origin().name());
                        ps.setString(4, r.source().name());
                        ps.setString(5, r.creatorUuid() == null ? null : r.creatorUuid().toString());
                        ps.setString(6, r.creatorName());
                        ps.setLong(7, r.createdAt());
                        ps.setLong(8, r.lastSeenAt());
                        ps.setString(9, r.lastHolder());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            } catch (SQLException ex) {
                logger.log(Level.SEVERE, "[SQLite] Failed to upsert tracked instances", ex);
            }
        });
    }

    public void retireInstancesAsync(Set<UUID> instanceIds) {
        if (closed || instanceIds == null || instanceIds.isEmpty()) {
            return;
        }
        List<UUID> copy = List.copyOf(instanceIds);
        dbExecutor.execute(() -> {
            String sql = "UPDATE tracked_instances SET retired = 1, last_seen_at = ? WHERE instance_id = ?";
            long now = System.currentTimeMillis();
            try {
                Connection conn = ensureConnection();
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (UUID id : copy) {
                        ps.setLong(1, now);
                        ps.setString(2, id.toString());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            } catch (SQLException ex) {
                logger.log(Level.SEVERE, "[SQLite] Failed to retire instances", ex);
            }
        });
    }

    public void savePlayerHoldingsAsync(PlayerHoldingSnapshot snapshot) {
        if (closed || snapshot == null) {
            return;
        }
        dbExecutor.execute(() -> {
            String deleteSql = "DELETE FROM offline_holdings WHERE player_uuid = ?";
            String insertSql = """
                    INSERT INTO offline_holdings (player_uuid, player_name, material, amount, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    """;
            try {
                Connection conn = ensureConnection();
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
                        del.setString(1, snapshot.playerUuid().toString());
                        del.executeUpdate();
                    }
                    if (!snapshot.stackableCounts().isEmpty()) {
                        try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                            for (Map.Entry<Material, Long> entry : snapshot.stackableCounts().entrySet()) {
                                if (entry.getValue() <= 0) {
                                    continue;
                                }
                                ins.setString(1, snapshot.playerUuid().toString());
                                ins.setString(2, snapshot.playerName());
                                ins.setString(3, entry.getKey().name());
                                ins.setLong(4, entry.getValue());
                                ins.setLong(5, snapshot.updatedAt());
                                ins.addBatch();
                            }
                            ins.executeBatch();
                        }
                    }
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            } catch (SQLException ex) {
                logger.log(Level.SEVERE, "[SQLite] Failed to save player holdings", ex);
            }
        });
    }

    public void saveQuotaSnapshotsAsync(Collection<MaterialQuotaView> views) {
        if (closed || views == null || views.isEmpty()) {
            return;
        }
        List<MaterialQuotaView> copy = List.copyOf(views);
        dbExecutor.execute(() -> {
            String sql = """
                    INSERT INTO item_counts (material, item_count, limit_value, updated_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(material) DO UPDATE SET
                        item_count = excluded.item_count,
                        limit_value = excluded.limit_value,
                        updated_at = excluded.updated_at
                    """;
            long now = System.currentTimeMillis();
            try {
                Connection conn = ensureConnection();
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (MaterialQuotaView view : copy) {
                        ps.setString(1, view.rule().material().name());
                        ps.setLong(2, Math.max(0L, view.effectiveTotal()));
                        ps.setLong(3, view.rule().limit());
                        ps.setLong(4, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            } catch (SQLException ex) {
                logger.log(Level.SEVERE, "[SQLite] Failed to save quota snapshots", ex);
            }
        });
    }

    private Connection ensureConnection() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            return connection;
        }
        connection = DriverManager.getConnection(jdbcUrl);
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA synchronous = NORMAL");
            st.execute("PRAGMA busy_timeout = 5000");
        }
        return connection;
    }

    private void createSchema(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS tracked_instances (
                        instance_id TEXT PRIMARY KEY,
                        material TEXT NOT NULL,
                        origin TEXT NOT NULL,
                        source TEXT NOT NULL,
                        creator_uuid TEXT,
                        creator_name TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        last_seen_at INTEGER NOT NULL,
                        last_holder TEXT NOT NULL,
                        retired INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_tracked_material_active ON tracked_instances(material, retired)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS offline_holdings (
                        player_uuid TEXT NOT NULL,
                        player_name TEXT NOT NULL,
                        material TEXT NOT NULL,
                        amount INTEGER NOT NULL CHECK(amount >= 0),
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (player_uuid, material)
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS item_counts (
                        material TEXT PRIMARY KEY,
                        item_count INTEGER NOT NULL CHECK(item_count >= 0),
                        limit_value INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL
                    )
                    """);
            try {
                st.execute("ALTER TABLE item_counts ADD COLUMN limit_value INTEGER NOT NULL DEFAULT 0");
            } catch (SQLException ignored) {
            }
        }
    }

    private List<TrackedItemRecord> readActiveInstances(Connection conn) throws SQLException {
        List<TrackedItemRecord> result = new ArrayList<>();
        String sql = """
                SELECT instance_id, material, origin, source, creator_uuid,
                       creator_name, created_at, last_seen_at, last_holder
                FROM tracked_instances
                WHERE retired = 0
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                try {
                    UUID id = UUID.fromString(rs.getString("instance_id"));
                    Material mat = MaterialResolver.resolve(rs.getString("material"));
                    if (mat == null) {
                        continue;
                    }
                    String creatorRaw = rs.getString("creator_uuid");
                    UUID creatorUuid = (creatorRaw == null || creatorRaw.isBlank()) ? null : UUID.fromString(creatorRaw);
                    result.add(new TrackedItemRecord(
                            id,
                            mat,
                            ItemOrigin.fromString(rs.getString("origin")),
                            AcquisitionSource.fromString(rs.getString("source")),
                            creatorUuid,
                            rs.getString("creator_name"),
                            rs.getLong("created_at"),
                            rs.getLong("last_seen_at"),
                            rs.getString("last_holder")
                    ));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return result;
    }

    private Map<UUID, PlayerHoldingSnapshot> readPlayerHoldings(Connection conn) throws SQLException {
        Map<UUID, Map<Material, Long>> groupedCounts = new HashMap<>();
        Map<UUID, String> names = new HashMap<>();
        Map<UUID, Long> timestamps = new HashMap<>();

        String sql = "SELECT player_uuid, player_name, material, amount, updated_at FROM offline_holdings";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                try {
                    UUID playerUuid = UUID.fromString(rs.getString("player_uuid"));
                    Material mat = MaterialResolver.resolve(rs.getString("material"));
                    long amount = rs.getLong("amount");
                    if (mat == null || amount <= 0) {
                        continue;
                    }
                    groupedCounts.computeIfAbsent(playerUuid, k -> new EnumMap<>(Material.class)).put(mat, amount);
                    names.put(playerUuid, rs.getString("player_name"));
                    timestamps.merge(playerUuid, rs.getLong("updated_at"), Math::max);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        Map<UUID, PlayerHoldingSnapshot> snapshots = new HashMap<>();
        for (Map.Entry<UUID, Map<Material, Long>> entry : groupedCounts.entrySet()) {
            UUID uuid = entry.getKey();
            snapshots.put(uuid, new PlayerHoldingSnapshot(
                    uuid,
                    names.getOrDefault(uuid, "unknown"),
                    entry.getValue(),
                    timestamps.getOrDefault(uuid, System.currentTimeMillis())
            ));
        }
        return snapshots;
    }

    @Override
    public void close() {
        closed = true;
        dbExecutor.execute(() -> {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                }
            }
        });
        dbExecutor.shutdown();
        try {
            if (!dbExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                dbExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            dbExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
