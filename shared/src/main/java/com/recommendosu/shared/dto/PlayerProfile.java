package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/** Inferred player ability, mod affinity, and NM1-NM5 skill profile computed from top and recent plays. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlayerProfile(
        @JsonProperty("player_id") long playerId,
        @JsonProperty("score_count") int scoreCount,
        @JsonProperty("star_rating_mean") Double starRatingMean,
        @JsonProperty("star_rating_std") Double starRatingStd,
        @JsonProperty("ar_mean") Double arMean,
        @JsonProperty("ar_std") Double arStd,
        @JsonProperty("od_mean") Double odMean,
        @JsonProperty("od_std") Double odStd,
        @JsonProperty("bpm_mean") Double bpmMean,
        @JsonProperty("bpm_std") Double bpmStd,
        @JsonProperty("pp_mean") Double ppMean,
        @JsonProperty("pp_std") Double ppStd,
        @JsonProperty("mod_preferences") Map<String, Double> modPreferences,
        @JsonProperty("skill_preferences") Map<String, Double> skillPreferences
) {}
