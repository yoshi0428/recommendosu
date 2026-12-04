package com.recommendosu.backend.store;

import com.recommendosu.shared.dto.FeedbackEvent;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Persistence for user recommendation feedback interactions and play-verification outcomes. */
@Repository
public class FeedbackRepository {
    private static final Duration LOOKBACK_BUFFER = Duration.ofDays(1);
    private final SqliteStore store;

    public FeedbackRepository(SqliteStore store) {
        this.store = store;
    }

    public void logFeedbackEvent(long playerId, String beatmapId, String mods, FeedbackEvent event, Instant now) {
        store.execute("""
                INSERT INTO feedback_events (
                    created_at, event_type, player_id, for_player_id, recommendation_id,
                    position, beatmap_id, variant_id, mods, final_score
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                SqliteStore.toEpochSeconds(now), event.eventType(), playerId, event.forPlayerId(),
                event.recommendationId(), event.position(), beatmapId, event.variantId(), mods, event.finalScore());
    }

    public List<Long> findDueFeedbackPlayers(Instant windowStart, Instant windowEnd) {
        return store.queryList(
                "SELECT DISTINCT player_id FROM feedback_events WHERE checked_at IS NULL AND created_at > ? AND created_at <= ?",
                rs -> rs.getLong(1),
                SqliteStore.toEpochSeconds(windowStart), SqliteStore.toEpochSeconds(windowEnd));
    }

    public void markFeedbackChecked(long playerId, Instant now, Instant windowStart, Instant windowEnd) {
        store.execute(
                "UPDATE feedback_events SET checked_at = ? WHERE player_id = ? AND checked_at IS NULL AND created_at > ? AND created_at <= ?",
                SqliteStore.toEpochSeconds(now), playerId,
                SqliteStore.toEpochSeconds(windowStart), SqliteStore.toEpochSeconds(windowEnd));
    }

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
            PreparedStatement findPlay, PreparedStatement updateEvent,
            long eventId, long playerId, String beatmapId, Instant createdAt, Duration playWindow) throws SQLException {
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
