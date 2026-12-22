package com.recommendosu.backend.player;

import com.recommendosu.backend.persistence.SqliteStore;

import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** Persistence for normalized player osu! scores ({@code scores} table in {@code app.db}). */
@Repository
public class ScoreRepository {
    private static final String UPSERT_SCORES_SQL = """
            INSERT INTO scores (
                score_id, player_id, beatmap_id, status, score, max_combo,
                accuracy, pp, rank, mods, created_at, source
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(score_id) DO UPDATE SET
                status = excluded.status, score = excluded.score, max_combo = excluded.max_combo,
                accuracy = excluded.accuracy, pp = excluded.pp, rank = excluded.rank,
                mods = excluded.mods, created_at = excluded.created_at,
                source = CASE
                    WHEN scores.source = excluded.source THEN scores.source
                    WHEN scores.source IS NULL OR scores.source = '' THEN excluded.source
                    WHEN excluded.source IS NULL OR excluded.source = '' THEN scores.source
                    ELSE 'top,recent'
                END""";

    private final SqliteStore store;

    /**
     * Creates the score repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public ScoreRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Lightweight score projection used by the recommendation pipeline.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @param mods comma-separated or raw mod string stored from osu! API
     * @param source origin tag ({@code top}, {@code recent}, or {@code top,recent})
     * @param pp performance points awarded, or {@code null} (e.g. loved/failed plays)
     * @param createdAt UTC ISO-8601 play timestamp
     * @param rank grade string ({@code SS}, {@code S}, {@code A}, ..., {@code F})
     * @param scoreId unique osu! score ID (nullable in synthetic test fixtures)
     */
    public record PlayerScore(
            String beatmapId, String mods, String source, Double pp, String createdAt, String rank, String scoreId
    ) {
        /** Backwards-compatible constructor omitting {@code scoreId}. */
        public PlayerScore(String beatmapId, String mods, String source, Double pp, String createdAt, String rank) {
            this(beatmapId, mods, source, pp, createdAt, rank, null);
        }

        /** @return {@code true} if the score is a failed play ({@code rank == "F"}) */
        public boolean isFail() {
            return "F".equals(rank);
        }
    }

    /**
     * Full normalized score record persisted in {@code scores}.
     *
     * @param scoreId unique osu! score ID
     * @param playerId osu! numeric user ID
     * @param beatmapId numeric osu! beatmap ID
     * @param status beatmap status reported by osu!
     * @param score total score points (nullable)
     * @param maxCombo achieved max combo (nullable)
     * @param accuracy accuracy fraction in {@code [0, 1]} (nullable)
     * @param pp awarded performance points (nullable)
     * @param rank play grade (nullable)
     * @param mods comma-separated mod acronyms (empty string for NoMod)
     * @param createdAt UTC ISO-8601 timestamp (nullable)
     * @param source {@code "top"} or {@code "recent"}
     */
    public record ScoreRecord(
            String scoreId, long playerId, String beatmapId, String status,
            Long score, Integer maxCombo, Double accuracy, Double pp,
            String rank, String mods, String createdAt, String source
    ) {}

    /**
     * Loads all stored scores for {@code playerId} on a read-only connection.
     *
     * @param playerId osu! numeric user ID
     * @return list of stored player scores (empty if none exist)
     * @throws SqliteStore.StoreException on SQL failure
     */
    public List<PlayerScore> loadPlayerScores(long playerId) {
        return store.queryListReadOnly(
                "SELECT beatmap_id, mods, source, pp, created_at, rank, score_id FROM scores WHERE player_id = ?",
                ScoreRepository::mapPlayerScore,
                playerId);
    }

    private static PlayerScore mapPlayerScore(ResultSet rs) throws SQLException {
        String beatmapId = rs.getString(1);
        String mods = rs.getString(2);
        String source = rs.getString(3);
        double rawPp = rs.getDouble(4);
        Double pp = rs.wasNull() ? null : rawPp;
        return new PlayerScore(beatmapId, mods, source, pp, rs.getString(5), rs.getString(6), rs.getString(7));
    }

    /**
     * Batch-upserts normalized scores in a single transaction, merging {@code source} to
     * {@code "top,recent"} when the same score appears in both endpoints.
     *
     * @param records normalized scores to insert or update
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void upsertScores(List<ScoreRecord> records) {
        if (records.isEmpty()) {
            return;
        }
        store.inTransaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(UPSERT_SCORES_SQL)) {
                for (ScoreRecord r : records) {
                    SqliteStore.bindArgs(ps, r.scoreId(), r.playerId(), r.beatmapId(), r.status(),
                            r.score(), r.maxCombo(), r.accuracy(), r.pp(), r.rank(), r.mods(), r.createdAt(), r.source());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        });
    }
}
