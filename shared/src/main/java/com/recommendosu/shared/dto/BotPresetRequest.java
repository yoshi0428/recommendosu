package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Request body for {@code PUT /api/v1/bot/presets/{discordUserId}}.
 *
 * @param name preset name (trimmed, 1..24 characters; matched case-insensitively on update)
 * @param settings recommendation filter settings stored in the preset ({@code player_id} is ignored)
 */
@Schema(description = "Payload saving a named filter preset for a Discord user")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotPresetRequest(
        @Schema(description = "Preset name (1..24 characters)", example = "DT Farm")
        @JsonProperty("name") String name,
        @Schema(description = "Filter settings saved under this preset")
        @JsonProperty("settings") RecommendationSettings settings
) {
    /** Maximum allowed length for a preset name (mirrors the web frontend). */
    public static final int MAX_NAME_LENGTH = 24;
}
