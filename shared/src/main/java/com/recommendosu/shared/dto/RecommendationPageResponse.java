package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Paginated slice of a cached recommendation run returned by {@code GET /api/v1/recommend/{id}/page}
 * and {@code GET /api/v1/bot/recommend/{id}/page}.
 *
 * @param recommendationId identifier of the cached recommendation run
 * @param totalCount total matching rows (filtered count when {@code q} is provided)
 * @param offset 0-based starting index of {@code recommendations} within the current view
 * @param recommendations sliced recommendation rows for this page
 * @param positions original 0-based rank in the unfiltered result set for each returned row when {@code q} is active, or {@code null}
 */
@Schema(description = "Paginated slice of a cached recommendation run")
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecommendationPageResponse(
        @Schema(description = "Recommendation run ID")
        @JsonProperty("recommendation_id") String recommendationId,
        @Schema(description = "Total rows in the current result view (filtered when q is set)")
        @JsonProperty("total_count") int totalCount,
        @Schema(description = "0-based starting offset of this page")
        @JsonProperty("offset") int offset,
        @Schema(description = "Recommendation rows for this page")
        @JsonProperty("recommendations") List<Recommendation> recommendations,
        @Schema(description = "Original 0-based unfiltered rank per row when search query q is active", nullable = true)
        @JsonProperty("positions") List<Integer> positions
) {}
