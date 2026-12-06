package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code GET /api/v1/auth/me}.
 *
 * @param playerId osu! numeric user ID of the signed-in player
 */
@Schema(description = "Authenticated osu! player identity")
public record AuthMeResponse(
        @Schema(description = "osu! numeric user ID", example = "124493")
        @JsonProperty("player_id") long playerId
) {}
