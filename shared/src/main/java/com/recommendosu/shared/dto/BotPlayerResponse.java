package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Resolved osu! player identity returned by {@code /api/v1/bot/players/*} and {@code /api/v1/bot/links/*}.
 *
 * @param playerId osu! numeric user ID
 * @param username canonical osu! username
 */
@Schema(description = "Resolved osu! player identity")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotPlayerResponse(
        @Schema(description = "osu! numeric user ID", example = "2")
        @JsonProperty("player_id") long playerId,
        @Schema(description = "Canonical osu! username", example = "peppy")
        @JsonProperty("username") String username
) {}
