package com.recommendosu.backend.bot;

import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.backend.preset.AbstractPresetRepository;
import org.springframework.stereotype.Repository;

/**
 * Persistence for per-Discord-user saved filter presets ({@code discord_presets} table).
 */
@Repository
public class DiscordPresetRepository extends AbstractPresetRepository {
    public DiscordPresetRepository(SqliteStore store) {
        super(store, "discord_presets", "discord_user_id");
    }
}
