package com.recommendosu.backend.player;

import com.recommendosu.backend.persistence.SqliteStore;

import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Persistence for player play-history beatmap IDs ({@code played_beatmaps} and {@code played_beatmaps_sync}).
 */
@Repository
public class PlayedBeatmapRepository {
    private final SqliteStore store;

    /**
     * Creates the played-beatmap repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public PlayedBeatmapRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Loads all played beatmap IDs for {@code playerId}, combining preloaded {@code playerScores}
     * with the synced {@code played_beatmaps} table.
     *
     * @param playerId osu! numeric user ID
     * @param playerScores preloaded scores for {@code playerId}
     * @return union of beatmap IDs from {@code playerScores} and {@code played_beatmaps}
     * @throws SqliteStore.StoreException on SQL failure
     */
    public Set<String> loadPlayedBeatmapIds(long playerId, List<ScoreRepository.PlayerScore> playerScores) {
        Set<String> played = new HashSet<>();
        if (playerScores != null) {
            for (ScoreRepository.PlayerScore score : playerScores) {
                if (score.beatmapId() != null) {
                    played.add(score.beatmapId());
                }
            }
        }
        return store.queryReadOnly(conn -> {
            try {
                addPlayedBeatmaps(conn, playerId, played);
            } catch (SQLException _) {
                // Table might be missing on legacy read-only DBs.
            }
            return played;
        });
    }

    /**
     * Returns the timestamp of the player's last full play-history sync, if any.
     *
     * @param playerId osu! numeric user ID
     * @return last sync timestamp, or {@link Optional#empty()} if never synced
     */
    public Optional<Instant> getPlayedBeatmapsSyncedAt(long playerId) {
        try {
            return store.queryOneReadOnly(
                    "SELECT synced_at FROM played_beatmaps_sync WHERE player_id = ?",
                    rs -> Instant.parse(rs.getString(1)),
                    playerId);
        } catch (SqliteStore.StoreException _) {
            // Treat missing table or unreadable sync metadata as never synced.
            return Optional.empty();
        }
    }

    /**
     * Atomically replaces all stored {@code played_beatmaps} rows for {@code playerId} and records {@code syncedAt}.
     *
     * @param playerId osu! numeric user ID
     * @param played map of osu! beatmap ID to play count
     * @param syncedAt completion timestamp stored in {@code played_beatmaps_sync}
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void replacePlayedBeatmaps(long playerId, Map<String, Integer> played, Instant syncedAt) {
        store.inTransaction(conn -> {
            SqliteStore.execute(conn, "DELETE FROM played_beatmaps WHERE player_id = ?", playerId);
            try (PreparedStatement insertStmt = conn.prepareStatement(
                    "INSERT INTO played_beatmaps (player_id, beatmap_id, play_count) VALUES (?, ?, ?)")) {
                for (Map.Entry<String, Integer> entry : played.entrySet()) {
                    SqliteStore.bindArgs(insertStmt, playerId, entry.getKey(), entry.getValue());
                    insertStmt.addBatch();
                }
                insertStmt.executeBatch();
            }
            SqliteStore.execute(conn, """
                    INSERT INTO played_beatmaps_sync (player_id, synced_at, beatmap_count) VALUES (?, ?, ?)
                    ON CONFLICT(player_id) DO UPDATE SET synced_at = excluded.synced_at, beatmap_count = excluded.beatmap_count
                    """, playerId, syncedAt.toString(), played.size());
        });
    }

    private static void addPlayedBeatmaps(Connection conn, long playerId, Set<String> out) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT beatmap_id FROM played_beatmaps WHERE player_id = ?")) {
            ps.setLong(1, playerId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
    }
}
