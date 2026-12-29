package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Initial response returned by {@code POST /api/v1/recommend} and {@code POST /api/v1/bot/recommend}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecommendationResponse(
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("player_id") long playerId,
        @JsonProperty("total_count") int totalCount,
        @JsonProperty("offset") int offset,
        @JsonProperty("recommendations") List<Recommendation> recommendations,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("player_profile") PlayerProfile playerProfile
) {
    public RecommendationResponse(
            String recommendationId, long playerId, int totalCount, int offset, List<Recommendation> recommendations
    ) {
        this(recommendationId, playerId, totalCount, offset, recommendations, null);
    }
}
