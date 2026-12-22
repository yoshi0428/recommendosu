package com.recommendosu.backend.preset;

import com.recommendosu.backend.persistence.SqliteStore;
import org.springframework.stereotype.Repository;

/**
 * Persistence for per-osu!-player saved filter presets ({@code player_presets} table),
 * shared across web sessions and linked Discord accounts.
 */
@Repository
public class PlayerPresetRepository extends AbstractPresetRepository {
    public PlayerPresetRepository(SqliteStore store) {
        super(store, "player_presets", "player_id");
    }

    /**
     * Lazily copies any legacy {@code discord_presets} rows into {@code player_presets}
     * without overwriting existing player presets of the same case-insensitive name.
     */
    public void migrateFromDiscordPresets(long discordUserId, long playerId) {
        store.execute("""
                INSERT OR IGNORE INTO player_presets (player_id, name_key, name, settings_json, created_at, updated_at)
                SELECT ?, name_key, name, settings_json, created_at, updated_at
                FROM discord_presets WHERE discord_user_id = ?
                """, playerId, discordUserId);
    }
}
