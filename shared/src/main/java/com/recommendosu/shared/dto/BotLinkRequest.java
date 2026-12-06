package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Request body for {@code PUT /api/v1/bot/links/{discordUserId}}.
 *
 * @param playerId osu! numeric user ID to bind to the Discord user
 * @param username canonical osu! username for display in Discord embeds
 */
@Schema(description = "Payload linking a Discord user to an osu! account")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotLinkRequest(
        @Schema(description = "osu! numeric user ID", example = "2")
        @JsonProperty("player_id") long playerId,
        @Schema(description = "Canonical osu! username", example = "peppy")
        @JsonProperty("username") String username
) {}
