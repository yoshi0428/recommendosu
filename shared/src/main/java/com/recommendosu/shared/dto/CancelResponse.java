package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Cancellation status for an in-flight recommendation request. */
public record CancelResponse(
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("cancelled") boolean cancelled
) {}
