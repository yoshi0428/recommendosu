package com.recommendosu.backend.preset;

import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import tools.jackson.core.JacksonException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Shared SQLite preset CRUD, case-insensitive name normalization, and settings sanitization
 * used by {@link PlayerPresetRepository} and {@link com.recommendosu.backend.bot.DiscordPresetRepository}.
 */
public abstract class AbstractPresetRepository {
    protected final SqliteStore store;
    private final String listSql;
    private final String getSql;
    private final String upsertSql;
    private final String deleteSql;

    protected AbstractPresetRepository(SqliteStore store, String tableName, String ownerColumn) {
        this.store = store;
        this.listSql = "SELECT name, settings_json, created_at, updated_at FROM " + tableName
                + " WHERE " + ownerColumn + " = ? ORDER BY created_at ASC, name_key ASC";
        this.getSql = "SELECT name, settings_json, created_at, updated_at FROM " + tableName
                + " WHERE " + ownerColumn + " = ? AND name_key = ?";
        this.upsertSql = "INSERT INTO " + tableName + " (" + ownerColumn
                + ", name_key, name, settings_json, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (" + ownerColumn + ", name_key) DO UPDATE SET "
                + "name = excluded.name, settings_json = excluded.settings_json, updated_at = excluded.updated_at";
        this.deleteSql = "DELETE FROM " + tableName + " WHERE " + ownerColumn + " = ? AND name_key = ?";
    }

    public List<BotPresetResponse> listPresets(long ownerId) {
        return store.queryList(listSql, AbstractPresetRepository::mapRow, ownerId);
    }

    public Optional<BotPresetResponse> getPreset(long ownerId, String name) {
        String key = normalizeKey(name);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return store.queryOne(getSql, AbstractPresetRepository::mapRow, ownerId, key);
    }

    public BotPresetResponse savePreset(long ownerId, String rawName, RecommendationSettings rawSettings) {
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
        store.execute(upsertSql, ownerId, key, name, json, now, now);
        return getPreset(ownerId, name)
                .orElseThrow(() -> new SqliteStore.StoreException("Saved preset could not be read back", null));
    }

    public boolean deletePreset(long ownerId, String name) {
        String key = normalizeKey(name);
        if (key.isEmpty()) {
            return false;
        }
        return store.execute(deleteSql, ownerId, key) > 0;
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
