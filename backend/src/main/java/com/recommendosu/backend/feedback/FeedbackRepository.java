package com.recommendosu.backend.feedback;

import com.recommendosu.backend.persistence.SqliteStore;

import com.recommendosu.shared.dto.FeedbackEvent;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Persistence for user recommendation feedback interactions and play-verification outcomes. */
@Repository
public class FeedbackRepository {
    // Extra 1-day margin ensures events right at the playWindow boundary still get matched on the final check.
    private static final Duration LOOKBACK_BUFFER = Duration.ofDays(1);
    private final SqliteStore store;

    /**
     * Creates the feedback repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public FeedbackRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Inserts a new implicit feedback event row.
     *
     * @param playerId osu! user ID of the signed-in user performing the interaction
     * @param beatmapId catalog beatmap ID resolved from {@code event.variantId()}
     * @param mods canonical mod combination resolved from {@code event.variantId()}
     * @param event validated feedback event payload
     * @param now event creation timestamp
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void logFeedbackEvent(long playerId, String beatmapId, String mods, FeedbackEvent event, Instant now) {
        store.execute("""
                INSERT INTO feedback_events (
                    created_at, event_type, player_id, for_player_id, recommendation_id,
                    position, beatmap_id, variant_id, mods, final_score
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                SqliteStore.toEpochSeconds(now), event.eventType(), playerId, event.forPlayerId(),
                event.recommendationId(), event.position(), beatmapId, event.variantId(), mods, event.finalScore());
    }

    /**
     * Finds distinct players who have unchecked feedback events created inside {@code (windowStart, windowEnd]}.
     *
     * @param windowStart exclusive lower timestamp bound
     * @param windowEnd inclusive upper timestamp bound
     * @return list of osu! player IDs due for a recent-scores check
     * @throws SqliteStore.StoreException on SQL failure
     */
    public List<Long> findDueFeedbackPlayers(Instant windowStart, Instant windowEnd) {
        return store.queryList(
                "SELECT DISTINCT player_id FROM feedback_events WHERE checked_at IS NULL AND created_at > ? AND created_at <= ?",
                rs -> rs.getLong(1),
                SqliteStore.toEpochSeconds(windowStart), SqliteStore.toEpochSeconds(windowEnd));
    }

    /**
     * Marks all unchecked feedback events for {@code playerId} inside {@code (windowStart, windowEnd]} as checked.
     *
     * @param playerId osu! numeric user ID
     * @param now timestamp written to {@code checked_at}
     * @param windowStart exclusive lower creation-time bound
     * @param windowEnd inclusive upper creation-time bound
     * @throws SqliteStore.StoreException on SQL failure
     */
    public void markFeedbackChecked(long playerId, Instant now, Instant windowStart, Instant windowEnd) {
        store.execute(
                "UPDATE feedback_events SET checked_at = ? WHERE player_id = ? AND checked_at IS NULL AND created_at > ? AND created_at <= ?",
                SqliteStore.toEpochSeconds(now), playerId,
                SqliteStore.toEpochSeconds(windowStart), SqliteStore.toEpochSeconds(windowEnd));
    }

    /**
     * Persists a beatmap dismissal for {@code playerId} so all mod variants of {@code beatmapId}
     * are excluded from future recommendation runs.
     */
    public void dismissBeatmap(long playerId, String beatmapId, Instant now) {
        store.execute(
                "INSERT OR REPLACE INTO dismissed_beatmaps (player_id, beatmap_id, dismissed_at) VALUES (?, ?, ?)",
                playerId, beatmapId, SqliteStore.isoUtc(now));
    }

    /**
     * Removes a previously persisted beatmap dismissal for {@code playerId}.
     */
    public void undoDismissBeatmap(long playerId, String beatmapId) {
        store.execute(
                "DELETE FROM dismissed_beatmaps WHERE player_id = ? AND beatmap_id = ?",
                playerId, beatmapId);
    }

    /**
     * Loads all currently dismissed beatmap IDs for {@code playerId}.
     */
    public Set<String> loadDismissedBeatmapIds(long playerId) {
        return new HashSet<>(store.queryList(
                "SELECT beatmap_id FROM dismissed_beatmaps WHERE player_id = ?",
                rs -> rs.getString(1),
                playerId));
    }

    /**
     * Returns the number of beatmaps currently dismissed by {@code playerId}.
     */
    public int countDismissedBeatmaps(long playerId) {
        return store.queryOne(
                "SELECT COUNT(*) FROM dismissed_beatmaps WHERE player_id = ?",
                rs -> rs.getInt(1),
                playerId).orElse(0);
    }

    /**
     * Clears all dismissed beatmaps for {@code playerId}.
     */
    public int clearDismissedBeatmaps(long playerId) {
        return store.execute("DELETE FROM dismissed_beatmaps WHERE player_id = ?", playerId);
    }

    /**
     * Matches pending feedback events ({@code played_at IS NULL}) against the earliest play in {@code scores}
     * occurring within {@code playWindow} after the event, recording {@code played_at}, {@code played_mods}, and {@code played_rank}.
     *
     * @param now current timestamp defining the lookback cutoff
     * @param playWindow maximum elapsed time after an event for a score to count as a follow-through play
     * @return number of feedback rows updated with a matching play
     * @throws SqliteStore.StoreException on SQL failure
     */
    public int updateFeedbackPlays(Instant now, Duration playWindow) {
        Instant cutoff = now.minus(playWindow).minus(LOOKBACK_BUFFER);
        return store.inTransaction(conn -> {
            int updated = 0;
            try (PreparedStatement selectPending = conn.prepareStatement(
                    "SELECT event_id, player_id, beatmap_id, created_at FROM feedback_events WHERE played_at IS NULL AND created_at > ?");
                 PreparedStatement findPlay = conn.prepareStatement("""
                         SELECT CAST(strftime('%s', created_at) AS REAL), COALESCE(NULLIF(mods, ''), 'NM'), rank
                         FROM scores WHERE player_id = ? AND beatmap_id = ? AND created_at > ? AND created_at <= ?
                         ORDER BY created_at LIMIT 1""");
                 PreparedStatement updateEvent = conn.prepareStatement(
                         "UPDATE feedback_events SET played_at = ?, played_mods = ?, played_rank = ? WHERE event_id = ?")) {
                selectPending.setDouble(1, SqliteStore.toEpochSeconds(cutoff));
                try (ResultSet rs = selectPending.executeQuery()) {
                    while (rs.next()) {
                        Instant createdAt = SqliteStore.fromEpochSeconds(rs.getDouble(4));
                        if (matchAndRecordPlay(findPlay, updateEvent, rs.getLong(1), rs.getLong(2), rs.getString(3), createdAt, playWindow)) {
                            updated++;
                        }
                    }
                }
            }
            return updated;
        });
    }

    private static boolean matchAndRecordPlay(
            PreparedStatement findPlay, PreparedStatement updateEvent, long eventId, long playerId, String beatmapId, Instant createdAt, Duration playWindow
    ) throws SQLException {
        SqliteStore.bindArgs(findPlay, playerId, beatmapId,
                SqliteStore.isoUtc(createdAt), SqliteStore.isoUtc(createdAt.plus(playWindow)));
        try (ResultSet playRs = findPlay.executeQuery()) {
            if (!playRs.next()) {
                return false;
            }
            SqliteStore.bindArgs(updateEvent, playRs.getDouble(1), playRs.getString(2), playRs.getString(3), eventId);
            updateEvent.executeUpdate();
            return true;
        }
    }
}
