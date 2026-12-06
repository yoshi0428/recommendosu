package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code POST /api/v1/recommend/{recommendationId}/cancel}.
 *
 * @param recommendationId identifier of the recommendation run targeted for cancellation
 * @param cancelled {@code true} if an in-flight run matched the ID and was flagged for cancellation
 */
@Schema(description = "Cancellation status for an in-flight recommendation request")
public record CancelResponse(
        @Schema(description = "Recommendation run ID")
        @JsonProperty("recommendation_id") String recommendationId,
        @Schema(description = "True if an active request matched and was flagged for cancellation")
        @JsonProperty("cancelled") boolean cancelled
) {}
