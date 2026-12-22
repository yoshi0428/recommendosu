package com.recommendosu.backend.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/** Shared SQLite connection, schema initialization, transaction, and JDBC helper for {@code app.db}. */
public final class SqliteStore {
    private static final int BUSY_TIMEOUT_MS = 60_000;
    private static final SecureRandom RNG = new SecureRandom();
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private static final List<String> SCHEMA_DDL = List.of(
            "CREATE TABLE IF NOT EXISTS sessions (session_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, created_at REAL NOT NULL, expires_at REAL NOT NULL)",
            "CREATE TABLE IF NOT EXISTS oauth_tokens (session_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, access_token TEXT NOT NULL, refresh_token TEXT NOT NULL, expires_at REAL NOT NULL, created_at REAL NOT NULL, updated_at REAL NOT NULL, FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS oauth_states (state TEXT PRIMARY KEY, created_at REAL NOT NULL)",
            "CREATE TABLE IF NOT EXISTS feedback_events (event_id INTEGER PRIMARY KEY, created_at REAL NOT NULL, event_type TEXT NOT NULL, player_id INTEGER NOT NULL, for_player_id INTEGER NOT NULL, recommendation_id TEXT NOT NULL, position INTEGER NOT NULL, beatmap_id TEXT NOT NULL, variant_id INTEGER NOT NULL, mods TEXT NOT NULL, final_score REAL, played_at REAL, played_mods TEXT, played_rank TEXT, checked_at REAL)",
            "CREATE INDEX IF NOT EXISTS idx_feedback_checked_created ON feedback_events(checked_at, created_at)",
            "CREATE INDEX IF NOT EXISTS idx_feedback_played_created ON feedback_events(played_at, created_at)",
            "CREATE TABLE IF NOT EXISTS scores (score_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, status TEXT, score INTEGER, max_combo INTEGER, accuracy REAL, pp REAL, rank TEXT, mods TEXT, created_at TEXT, source TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_scores_beatmap ON scores(beatmap_id)",
            "CREATE INDEX IF NOT EXISTS idx_scores_player_beatmap ON scores(player_id, beatmap_id)",
            "CREATE INDEX IF NOT EXISTS idx_scores_player_created ON scores(player_id, created_at)",
            // WITHOUT ROWID clusters rows directly on (player_id, beatmap_id) to halve disk size and speed up per-player scans.
            "CREATE TABLE IF NOT EXISTS played_beatmaps (player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, play_count INTEGER NOT NULL, PRIMARY KEY (player_id, beatmap_id)) WITHOUT ROWID",
            "CREATE TABLE IF NOT EXISTS played_beatmaps_sync (player_id INTEGER PRIMARY KEY, synced_at TEXT NOT NULL, beatmap_count INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS discord_links (discord_user_id INTEGER PRIMARY KEY, player_id INTEGER NOT NULL, username TEXT NOT NULL, linked_at TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS discord_presets (discord_user_id INTEGER NOT NULL, name_key TEXT NOT NULL, name TEXT NOT NULL, settings_json TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, PRIMARY KEY (discord_user_id, name_key)) WITHOUT ROWID",
            "CREATE TABLE IF NOT EXISTS player_presets (player_id INTEGER NOT NULL, name_key TEXT NOT NULL, name TEXT NOT NULL, settings_json TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, PRIMARY KEY (player_id, name_key)) WITHOUT ROWID",
            "CREATE TABLE IF NOT EXISTS dismissed_beatmaps (player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, dismissed_at TEXT NOT NULL, PRIMARY KEY (player_id, beatmap_id)) WITHOUT ROWID"
    );

    private final Path dbPath;

    /**
     * Creates a store targeting the given SQLite database file.
     *
     * @param dbPath path to {@code app.db}
     */
    public SqliteStore(Path dbPath) {
        this.dbPath = dbPath;
    }

    /** @return path to the backing SQLite file */
    public Path path() {
        return dbPath;
    }

    /**
     * Opens a new SQLite JDBC connection with foreign keys enabled and a 60-second busy timeout.
     *
     * @param readOnly {@code true} to open with {@code mode=ro}
     * @return open JDBC connection (caller must close)
     * @throws SQLException if the parent directory cannot be created or SQLite refuses the connection
     */
    public Connection connect(boolean readOnly) throws SQLException {
        if (!readOnly && dbPath.getParent() != null) {
            try {
                Files.createDirectories(dbPath.getParent());
            } catch (IOException e) {
                throw new SQLException("Failed to create parent directory for " + dbPath, e);
            }
        }
        String url = "jdbc:sqlite:" + (readOnly ? "file:" : "") + dbPath.toAbsolutePath()
                + (readOnly ? "?mode=ro&" : "?") + "busy_timeout=" + BUSY_TIMEOUT_MS;
        Connection conn = DriverManager.getConnection(url);
        try (Statement stmt = conn.createStatement()) {
            // SQLite disables foreign-key cascades per connection by default; sessions -> oauth_tokens relies on ON DELETE CASCADE.
            stmt.execute("PRAGMA foreign_keys=ON");
        }
        return conn;
    }

    /**
     * Enables WAL journal mode and creates all runtime tables and indexes if they do not already exist.
     *
     * @throws StoreException if schema initialization fails
     */
    public void initialize() {
        withConnection(conn -> {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("PRAGMA journal_mode=WAL");
                for (String ddl : SCHEMA_DDL) {
                    stmt.addBatch(ddl);
                }
                stmt.executeBatch();
            }
        });
    }

    /**
     * Functional callback receiving an open SQLite {@link Connection} and returning a result.
     *
     * @param <T> result type
     */
    @FunctionalInterface
    public interface SqlCallback<T> { T apply(Connection conn) throws SQLException; }

    /** Functional callback receiving an open SQLite {@link Connection} with no return value. */
    @FunctionalInterface
    public interface SqlVoidCallback { void run(Connection conn) throws SQLException; }

    /**
     * Maps the current row of a JDBC {@link ResultSet} into a domain value.
     *
     * @param <T> mapped row type
     */
    @FunctionalInterface
    public interface RowMapper<T> { T map(ResultSet rs) throws SQLException; }

    /**
     * Executes an {@code INSERT}, {@code UPDATE}, or {@code DELETE} statement in its own connection.
     *
     * @param sql parameterized SQL statement
     * @param args positional parameters
     * @return number of affected rows
     * @throws StoreException on SQL failure
     */
    public int execute(String sql, Object... args) {
        return query(conn -> execute(conn, sql, args));
    }

    @SuppressWarnings("SqlSourceToSinkFlow")
    public static int execute(Connection conn, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindArgs(ps, args);
            return ps.executeUpdate();
        }
    }

    /**
     * Queries at most one row on a read-write connection.
     *
     * @param sql parameterized {@code SELECT} query
     * @param mapper row mapper invoked if a row is present
     * @param args positional parameters
     * @param <T> mapped value type
     * @return first mapped row, or {@link Optional#empty()}
     * @throws StoreException on SQL failure
     */
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        return queryOne(false, sql, mapper, args);
    }

    /**
     * Queries at most one row on a strictly read-only connection.
     *
     * @param sql parameterized {@code SELECT} query
     * @param mapper row mapper invoked if a row is present
     * @param args positional parameters
     * @param <T> mapped value type
     * @return first mapped row, or {@link Optional#empty()}
     * @throws StoreException on SQL failure
     */
    public <T> Optional<T> queryOneReadOnly(String sql, RowMapper<T> mapper, Object... args) {
        return queryOne(true, sql, mapper, args);
    }

    private <T> Optional<T> queryOne(boolean readOnly, String sql, RowMapper<T> mapper, Object... args) {
        return run(readOnly, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapper.map(rs)) : Optional.empty();
                }
            }
        });
    }

    /**
     * Queries all matching rows on a read-write connection.
     *
     * @param sql parameterized {@code SELECT} query
     * @param mapper row mapper invoked per row
     * @param args positional parameters
     * @param <T> mapped row type
     * @return list of mapped rows
     * @throws StoreException on SQL failure
     */
    public <T> List<T> queryList(String sql, RowMapper<T> mapper, Object... args) {
        return queryList(false, sql, mapper, args);
    }

    /**
     * Queries all matching rows on a strictly read-only connection.
     *
     * @param sql parameterized {@code SELECT} query
     * @param mapper row mapper invoked per row
     * @param args positional parameters
     * @param <T> mapped row type
     * @return list of mapped rows
     * @throws StoreException on SQL failure
     */
    public <T> List<T> queryListReadOnly(String sql, RowMapper<T> mapper, Object... args) {
        return queryList(true, sql, mapper, args);
    }

    private <T> List<T> queryList(boolean readOnly, String sql, RowMapper<T> mapper, Object... args) {
        return run(readOnly, conn -> {
            List<T> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bindArgs(ps, args);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(mapper.map(rs));
                    }
                }
            }
            return rows;
        });
    }

    /**
     * Runs {@code work} against a managed read-write connection.
     *
     * @param work JDBC callback
     * @param <T> return type
     * @return callback result
     * @throws StoreException on SQL failure
     */
    public <T> T query(SqlCallback<T> work) { return run(false, work); }

    /**
     * Runs {@code work} against a managed read-only connection.
     *
     * @param work JDBC callback
     * @param <T> return type
     * @return callback result
     * @throws StoreException on SQL failure
     */
    public <T> T queryReadOnly(SqlCallback<T> work) { return run(true, work); }

    /**
     * Runs a void callback against a managed read-write connection.
     *
     * @param work JDBC callback
     * @throws StoreException on SQL failure
     */
    public void withConnection(SqlVoidCallback work) {
        run(false, conn -> { work.run(conn); return null; });
    }

    /**
     * Executes {@code work} inside an explicit SQLite transaction, rolling back on any failure.
     *
     * @param work transactional JDBC callback
     * @param <T> return type
     * @return callback result after commit
     * @throws StoreException on SQL failure
     */
    public <T> T inTransaction(SqlCallback<T> work) {
        try (Connection conn = connect(false)) {
            conn.setAutoCommit(false);
            return executeTransaction(conn, work);
        } catch (SQLException e) {
            throw new StoreException("SQLite transaction failed", e);
        }
    }

    private static <T> T executeTransaction(Connection conn, SqlCallback<T> work) throws SQLException {
        try {
            T result = work.apply(conn);
            conn.commit();
            return result;
        } catch (Exception failure) {
            rollbackQuietly(conn, failure);
            throw failure;
        }
    }

    private static void rollbackQuietly(Connection conn, Exception failure) {
        try {
            conn.rollback();
        } catch (SQLException rollbackEx) {
            failure.addSuppressed(rollbackEx);
        }
    }

    /**
     * Executes a void callback inside an explicit SQLite transaction, rolling back on any failure.
     *
     * @param work transactional JDBC callback
     * @throws StoreException on SQL failure
     */
    public void inTransaction(SqlVoidCallback work) {
        inTransaction(conn -> { work.run(conn); return null; });
    }

    private <T> T run(boolean readOnly, SqlCallback<T> work) {
        try (Connection conn = connect(readOnly)) {
            return work.apply(conn);
        } catch (SQLException e) {
            throw new StoreException("SQLite operation failed", e);
        }
    }

    public static void bindArgs(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            int idx = i + 1;
            switch (args[i]) {
                case null -> ps.setNull(idx, Types.NULL);
                case String s -> ps.setString(idx, s);
                case Long l -> ps.setLong(idx, l);
                case Integer n -> ps.setInt(idx, n);
                case Double d -> {
                    // SQLite has no NaN/Infinity REAL encoding; bind non-finite doubles as NULL.
                    if (Double.isFinite(d)) {
                        ps.setDouble(idx, d);
                    } else {
                        ps.setNull(idx, Types.REAL);
                    }
                }
                default -> ps.setObject(idx, args[i]);
            }
        }
    }

    /**
     * Generates a cryptographically secure URL-safe base64 token without padding.
     *
     * @param numBytes number of random bytes before base64url encoding
     * @return random URL-safe token string
     */
    public static String randomUrlSafeToken(int numBytes) {
        byte[] bytes = new byte[numBytes];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Converts an {@link Instant} to floating-point Unix epoch seconds for SQLite {@code REAL} columns.
     *
     * @param instant timestamp to convert
     * @return Unix epoch seconds with fractional nanoseconds
     */
    public static double toEpochSeconds(Instant instant) {
        return instant.getEpochSecond() + instant.getNano() / 1e9;
    }

    /**
     * Converts floating-point Unix epoch seconds from SQLite {@code REAL} columns back to an {@link Instant}.
     *
     * @param epochSec Unix epoch seconds
     * @return millisecond-precision {@link Instant}
     */
    public static Instant fromEpochSeconds(double epochSec) {
        return Instant.ofEpochMilli(Math.round(epochSec * 1000.0));
    }

    /**
     * Formats an {@link Instant} as UTC ISO-8601 ({@code yyyy-MM-dd'T'HH:mm:ss'Z'}) matching osu! score timestamps.
     *
     * @param instant timestamp to format
     * @return formatted UTC string
     */
    public static String isoUtc(Instant instant) {
        return ISO_UTC.format(instant);
    }

    /** Unchecked wrapper around {@link SQLException} thrown by {@link SqliteStore} helpers. */
    public static final class StoreException extends RuntimeException {
        /**
         * Creates a store exception.
         *
         * @param message operation context
         * @param cause underlying SQL exception
         */
        public StoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
