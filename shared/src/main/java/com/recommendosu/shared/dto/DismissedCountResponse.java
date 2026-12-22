package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response returned by {@code GET /api/v1/dismissed} reporting how many beatmaps the signed-in player has dismissed.
 *
 * @param count number of currently dismissed beatmaps
 */
@Schema(description = "Count of beatmaps currently dismissed by the authenticated player")
public record DismissedCountResponse(
        @Schema(description = "Number of dismissed beatmaps", minimum = "0")
        @JsonProperty("count") int count
) {}
