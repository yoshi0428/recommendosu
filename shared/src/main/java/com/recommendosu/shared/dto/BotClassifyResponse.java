package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/** Beatmap metadata and precomputed NM1-NM5 classifier probabilities. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotClassifyResponse(
        @JsonProperty("beatmap_id") String beatmapId,
        @JsonProperty("beatmapset_id") String beatmapsetId,
        @JsonProperty("title") String title,
        @JsonProperty("artist") String artist,
        @JsonProperty("creator") String creator,
        @JsonProperty("version") String version,
        @JsonProperty("status") String status,
        @JsonProperty("star_rating") double starRating,
        @JsonProperty("predictions") Map<String, Double> predictions
) {}
