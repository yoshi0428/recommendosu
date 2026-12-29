package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Paginated slice of a cached recommendation run. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecommendationPageResponse(
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("total_count") int totalCount,
        @JsonProperty("offset") int offset,
        @JsonProperty("recommendations") List<Recommendation> recommendations,
        @JsonProperty("positions") List<Integer> positions
) {}
