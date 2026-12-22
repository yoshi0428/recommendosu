package com.recommendosu.backend.bot;

import com.recommendosu.backend.persistence.SqliteStore;

import com.recommendosu.shared.dto.BotPlayerResponse;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/**
 * Persistence for Discord user ID to osu! account links ({@code discord_links} table).
 */
@Repository
public class DiscordLinkRepository {
    private final SqliteStore store;

    /**
     * Creates the Discord link repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public DiscordLinkRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Fetches the osu! account linked to {@code discordUserId}.
     *
     * @param discordUserId Discord snowflake ID
     * @return linked player record, or {@link Optional#empty()} if not linked
     * @throws SqliteStore.StoreException on SQL failure
     */
    public Optional<BotPlayerResponse> getDiscordLink(long discordUserId) {
        return store.queryOne(
                "SELECT player_id, username FROM discord_links WHERE discord_user_id = ?",
                rs -> new BotPlayerResponse(rs.getLong(1), rs.getString(2)),
                discordUserId);
    }

    /**
     * Creates or replaces the osu! account link for {@code discordUserId}.
     *
     * @param discordUserId Discord snowflake ID
     * @param playerId osu! numeric user ID
     * @param username canonical osu! username
     * @return saved {@link BotPlayerResponse}
     * @throws SqliteStore.StoreException on SQL failure
     */
    public BotPlayerResponse setDiscordLink(long discordUserId, long playerId, String username) {
        store.execute("""
                INSERT INTO discord_links (discord_user_id, player_id, username, linked_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (discord_user_id) DO UPDATE SET
                    player_id = excluded.player_id, username = excluded.username, linked_at = excluded.linked_at
                """, discordUserId, playerId, username, Instant.now().toString());
        return new BotPlayerResponse(playerId, username);
    }

    /**
     * Deletes any osu! account link for {@code discordUserId}.
     *
     * @param discordUserId Discord snowflake ID
     * @return {@code true} if a link existed and was removed
     * @throws SqliteStore.StoreException on SQL failure
     */
    public boolean deleteDiscordLink(long discordUserId) {
        return store.execute("DELETE FROM discord_links WHERE discord_user_id = ?", discordUserId) > 0;
    }
}
