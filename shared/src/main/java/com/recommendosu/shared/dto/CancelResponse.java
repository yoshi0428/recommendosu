package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record CancelResponse(
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("cancelled") boolean cancelled
) {}
