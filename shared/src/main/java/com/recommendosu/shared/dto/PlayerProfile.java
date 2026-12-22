package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * Inferred player ability, mod affinity, and NM1-NM5 skill profile computed from top and recent plays.
 */
@Schema(description = "Computed player difficulty comfort zone, mod affinities, and NM1-NM5 skill breakdown")
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlayerProfile(
        @Schema(description = "Target osu! numeric user ID")
        @JsonProperty("player_id") long playerId,
        @Schema(description = "Number of stored scores used for profiling")
        @JsonProperty("score_count") int scoreCount,
        @Schema(description = "Weighted mean star rating", nullable = true)
        @JsonProperty("star_rating_mean") Double starRatingMean,
        @Schema(description = "Weighted star rating standard deviation", nullable = true)
        @JsonProperty("star_rating_std") Double starRatingStd,
        @Schema(description = "Weighted mean approach rate", nullable = true)
        @JsonProperty("ar_mean") Double arMean,
        @Schema(description = "Weighted approach rate standard deviation", nullable = true)
        @JsonProperty("ar_std") Double arStd,
        @Schema(description = "Weighted mean overall difficulty", nullable = true)
        @JsonProperty("od_mean") Double odMean,
        @Schema(description = "Weighted overall difficulty standard deviation", nullable = true)
        @JsonProperty("od_std") Double odStd,
        @Schema(description = "Weighted mean BPM", nullable = true)
        @JsonProperty("bpm_mean") Double bpmMean,
        @Schema(description = "Weighted BPM standard deviation", nullable = true)
        @JsonProperty("bpm_std") Double bpmStd,
        @Schema(description = "Weighted mean PP", nullable = true)
        @JsonProperty("pp_mean") Double ppMean,
        @Schema(description = "Weighted PP standard deviation", nullable = true)
        @JsonProperty("pp_std") Double ppStd,
        @Schema(description = "Top mod combination affinities sorted descending")
        @JsonProperty("mod_preferences") Map<String, Double> modPreferences,
        @Schema(description = "Normalized NM1-NM5 skill shares summing to 1.0")
        @JsonProperty("skill_preferences") Map<String, Double> skillPreferences
) {}
