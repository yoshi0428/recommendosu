package com.recommendosu.backend.bot;

import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.shared.dto.BotPlayerResponse;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/** Persistence for Discord user ID to osu! account links ({@code discord_links} table). */
@Repository
public class DiscordLinkRepository {
    private final SqliteStore store;

    public DiscordLinkRepository(SqliteStore store) {
        this.store = store;
    }

    public Optional<BotPlayerResponse> getDiscordLink(long discordUserId) {
        return store.queryOne(
                "SELECT player_id, username FROM discord_links WHERE discord_user_id = ?",
                rs -> new BotPlayerResponse(rs.getLong(1), rs.getString(2)),
                discordUserId);
    }

    public BotPlayerResponse setDiscordLink(long discordUserId, long playerId, String username) {
        store.execute("""
                INSERT INTO discord_links (discord_user_id, player_id, username, linked_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (discord_user_id) DO UPDATE SET
                    player_id = excluded.player_id, username = excluded.username, linked_at = excluded.linked_at
                """, discordUserId, playerId, username, Instant.now().toString());
        return new BotPlayerResponse(playerId, username);
    }

    public boolean deleteDiscordLink(long discordUserId) {
        return store.execute("DELETE FROM discord_links WHERE discord_user_id = ?", discordUserId) > 0;
    }
}
