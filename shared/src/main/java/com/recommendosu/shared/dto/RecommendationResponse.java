package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record RecommendationResponse(
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("player_id") long playerId,
        @JsonProperty("total_count") int totalCount,
        @JsonProperty("offset") int offset,
        @JsonProperty("recommendations") List<Recommendation> recommendations
) {}
