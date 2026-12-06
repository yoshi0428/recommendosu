package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code DELETE /api/v1/bot/links/{discordUserId}}.
 *
 * @param deleted {@code true} if an existing Discord-to-osu! link was removed
 */
@Schema(description = "Result of deleting a Discord-to-osu! account link")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotLinkDeleteResponse(
        @Schema(description = "Whether a stored link existed and was deleted")
        @JsonProperty("deleted") boolean deleted
) {}
