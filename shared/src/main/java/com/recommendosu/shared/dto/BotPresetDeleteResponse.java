package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code DELETE /api/v1/bot/presets/{discordUserId}/{name}}.
 *
 * @param deleted {@code true} if a matching preset existed and was removed
 */
@Schema(description = "Result of deleting a Discord user's saved filter preset")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotPresetDeleteResponse(
        @Schema(description = "Whether a stored preset existed and was deleted")
        @JsonProperty("deleted") boolean deleted
) {}
