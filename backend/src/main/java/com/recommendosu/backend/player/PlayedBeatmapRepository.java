package com.recommendosu.backend.player;

import com.recommendosu.backend.persistence.SqliteStore;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Persistence for synced player play-history beatmap IDs ({@code played_beatmaps} and {@code played_beatmaps_sync}). */
@Repository
public class PlayedBeatmapRepository {
    private final SqliteStore store;

    public PlayedBeatmapRepository(SqliteStore store) {
        this.store = store;
    }

    public Set<String> loadPlayedBeatmapIds(long playerId, List<ScoreRepository.PlayerScore> playerScores) {
        Set<String> played = new HashSet<>();
        if (playerScores != null) {
            for (ScoreRepository.PlayerScore score : playerScores) {
                if (score.beatmapId() != null) {
                    played.add(score.beatmapId());
                }
            }
        }
        try {
            played.addAll(store.queryListReadOnly(
                    "SELECT beatmap_id FROM played_beatmaps WHERE player_id = ?",
                    rs -> rs.getString(1),
                    playerId));
        } catch (SqliteStore.StoreException _) {
            // Table might be missing on legacy read-only DBs.
        }
        return played;
    }

    public Optional<Instant> getPlayedBeatmapsSyncedAt(long playerId) {
        try {
            return store.queryOneReadOnly(
                    "SELECT synced_at FROM played_beatmaps_sync WHERE player_id = ?",
                    rs -> Instant.parse(rs.getString(1)),
                    playerId);
        } catch (SqliteStore.StoreException _) {
            return Optional.empty();
        }
    }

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
}
