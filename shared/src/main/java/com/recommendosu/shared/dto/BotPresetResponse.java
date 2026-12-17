package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Saved Discord bot filter preset returned by {@code /api/v1/bot/presets/*}.
 *
 * @param name display name of the preset
 * @param settings saved recommendation filter settings ({@code player_id} is always {@code null})
 * @param createdAt ISO-8601 UTC timestamp when the preset was first saved
 * @param updatedAt ISO-8601 UTC timestamp when the preset was last updated
 */
@Schema(description = "A named filter preset saved for a Discord user")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotPresetResponse(
        @Schema(description = "Display name of the preset", example = "DT Farm")
        @JsonProperty("name") String name,
        @Schema(description = "Saved recommendation filter settings")
        @JsonProperty("settings") RecommendationSettings settings,
        @Schema(description = "Creation timestamp in ISO-8601 UTC")
        @JsonProperty("created_at") String createdAt,
        @Schema(description = "Last update timestamp in ISO-8601 UTC")
        @JsonProperty("updated_at") String updatedAt
) {}
