package com.recommendosu.backend.bot;

import com.recommendosu.backend.persistence.SqliteStore;

import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Persistence for per-Discord-user saved filter presets ({@code discord_presets} table).
 */
@Repository
public class DiscordPresetRepository {
    private final SqliteStore store;

    /**
     * Creates the Discord preset repository.
     *
     * @param store backing {@code app.db} SQLite store
     */
    public DiscordPresetRepository(SqliteStore store) {
        this.store = store;
    }

    /**
     * Lists all presets saved by {@code discordUserId}, ordered by creation time then name.
     *
     * @param discordUserId Discord snowflake ID
     * @return ordered list of saved presets (may be empty)
     * @throws SqliteStore.StoreException on SQL failure
     */
    public List<BotPresetResponse> listPresets(long discordUserId) {
        return store.queryList(
                "SELECT name, settings_json, created_at, updated_at FROM discord_presets WHERE discord_user_id = ? ORDER BY created_at ASC, name_key ASC",
                DiscordPresetRepository::mapRow,
                discordUserId);
    }

    /**
     * Looks up a single preset by case-insensitive name for {@code discordUserId}.
     *
     * @param discordUserId Discord snowflake ID
     * @param name preset name (trimmed and lowercased for lookup)
     * @return matching preset, or {@link Optional#empty()} if not found
     * @throws SqliteStore.StoreException on SQL failure
     */
    public Optional<BotPresetResponse> getPreset(long discordUserId, String name) {
        String key = normalizeKey(name);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return store.queryOne(
                "SELECT name, settings_json, created_at, updated_at FROM discord_presets WHERE discord_user_id = ? AND name_key = ?",
                DiscordPresetRepository::mapRow,
                discordUserId, key);
    }

    /**
     * Creates or updates a named filter preset for {@code discordUserId}.
     * Preset names are matched case-insensitively and {@code player_id} is always cleared.
     *
     * @param discordUserId Discord snowflake ID
     * @param rawName display name (1..24 characters after trimming)
     * @param rawSettings filter settings to store
     * @return saved {@link BotPresetResponse}
     * @throws IllegalArgumentException if the name is blank/too long or settings fail validation
     * @throws SqliteStore.StoreException on SQL or serialization failure
     */
    public BotPresetResponse savePreset(long discordUserId, String rawName, RecommendationSettings rawSettings) {
        String name = normalizeDisplayName(rawName);
        String key = name.toLowerCase(Locale.ROOT);
        RecommendationSettings sanitized = sanitizeSettings(rawSettings);
        String json;
        try {
            json = JsonSupport.MAPPER.writeValueAsString(sanitized);
        } catch (JacksonException e) {
            throw new SqliteStore.StoreException("Failed to serialize preset settings", e);
        }

        String now = Instant.now().toString();
        store.execute("""
                INSERT INTO discord_presets (discord_user_id, name_key, name, settings_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (discord_user_id, name_key) DO UPDATE SET
                    name = excluded.name,
                    settings_json = excluded.settings_json,
                    updated_at = excluded.updated_at
                """, discordUserId, key, name, json, now, now);

        return getPreset(discordUserId, name)
                .orElseThrow(() -> new SqliteStore.StoreException("Saved preset could not be read back", null));
    }

    /**
     * Deletes a preset by case-insensitive name for {@code discordUserId}.
     *
     * @param discordUserId Discord snowflake ID
     * @param name preset name to remove
     * @return {@code true} if a matching preset existed and was deleted
     * @throws SqliteStore.StoreException on SQL failure
     */
    public boolean deletePreset(long discordUserId, String name) {
        String key = normalizeKey(name);
        if (key.isEmpty()) {
            return false;
        }
        return store.execute(
                "DELETE FROM discord_presets WHERE discord_user_id = ? AND name_key = ?",
                discordUserId, key) > 0;
    }

    private static String normalizeDisplayName(String rawName) {
        String trimmed = rawName == null ? "" : rawName.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Preset name must not be empty.");
        }
        if (trimmed.length() > BotPresetRequest.MAX_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "Preset name must be at most " + BotPresetRequest.MAX_NAME_LENGTH + " characters.");
        }
        return trimmed;
    }

    private static String normalizeKey(String rawName) {
        return rawName == null ? "" : rawName.trim().toLowerCase(Locale.ROOT);
    }

    private static RecommendationSettings sanitizeSettings(RecommendationSettings raw) {
        RecommendationSettings settings = raw != null ? raw : new RecommendationSettings();
        // Round-trip through JSON to copy and ensure player_id is never persisted inside a preset.
        RecommendationSettings copy;
        try {
            String json = JsonSupport.MAPPER.writeValueAsString(settings);
            copy = JsonSupport.MAPPER.readValue(json, RecommendationSettings.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid preset settings.", e);
        }
        copy.playerId = null;
        copy.normalizeAndValidate();
        return copy;
    }

    private static BotPresetResponse mapRow(ResultSet rs) throws SQLException {
        String name = rs.getString(1);
        String json = rs.getString(2);
        String createdAt = rs.getString(3);
        String updatedAt = rs.getString(4);
        RecommendationSettings settings;
        try {
            settings = JsonSupport.MAPPER.readValue(json, RecommendationSettings.class);
        } catch (JacksonException _) {
            settings = new RecommendationSettings();
        }
        settings.playerId = null;
        return new BotPresetResponse(name, settings, createdAt, updatedAt);
    }
}
