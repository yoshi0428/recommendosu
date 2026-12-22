package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Initial response returned by {@code POST /api/v1/recommend} and {@code POST /api/v1/bot/recommend}.
 *
 * @param recommendationId identifier used to fetch subsequent pages or log feedback
 * @param playerId osu! numeric user ID for which recommendations were computed
 * @param totalCount total number of matching beatmap variants cached on the server
 * @param offset 0-based starting offset of the returned initial page (always {@code 0})
 * @param recommendations first page of ranked beatmap variants
 * @param playerProfile optional computed player ability/mod/skill profile
 */
@Schema(description = "Initial recommendation response containing the first page and cache handle")
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecommendationResponse(
        @Schema(description = "Recommendation run ID for pagination and feedback")
        @JsonProperty("recommendation_id") String recommendationId,
        @Schema(description = "Target osu! numeric user ID")
        @JsonProperty("player_id") long playerId,
        @Schema(description = "Total number of cached matching variants")
        @JsonProperty("total_count") int totalCount,
        @Schema(description = "0-based offset of the returned slice (0 on initial response)")
        @JsonProperty("offset") int offset,
        @Schema(description = "First page of ranked recommendations")
        @JsonProperty("recommendations") List<Recommendation> recommendations,
        @Schema(description = "Computed player ability, mod, and NM1-NM5 skill profile", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("player_profile") PlayerProfile playerProfile
) {
    /** Backwards-compatible constructor omitting {@code playerProfile}. */
    public RecommendationResponse(
            String recommendationId, long playerId, int totalCount, int offset, List<Recommendation> recommendations
    ) {
        this(recommendationId, playerId, totalCount, offset, recommendations, null);
    }
}
