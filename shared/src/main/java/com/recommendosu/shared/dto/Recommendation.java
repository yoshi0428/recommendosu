package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public record Recommendation(
        @JsonProperty("beatmap_id") String beatmapId,
        @JsonProperty("beatmapset_id") String beatmapsetId,
        @JsonProperty("variant_id") long variantId,
        @JsonProperty("title") String title,
        @JsonProperty("artist") String artist,
        @JsonProperty("creator") String creator,
        @JsonProperty("version") String version,
        @JsonProperty("status") String status,
        @JsonProperty("mods") String mods,
        @JsonProperty("hp_drain") double hpDrain,
        @JsonProperty("circle_size") double circleSize,
        @JsonProperty("od") double od,
        @JsonProperty("ar") double ar,
        @JsonProperty("star_rating") double starRating,
        @JsonProperty("max_combo") Integer maxCombo,
        @JsonProperty("bpm") Double bpm,
        @JsonProperty("min_bpm") Double minBpm,
        @JsonProperty("max_bpm") Double maxBpm,
        @JsonProperty("length_seconds") double lengthSeconds,
        @JsonProperty("object_count") int objectCount,
        @JsonProperty("pp") Double pp,
        @JsonProperty("pp_aim") Double ppAim,
        @JsonProperty("pp_speed") Double ppSpeed,
        @JsonProperty("pp_acc") Double ppAcc,
        @JsonProperty("pp_flashlight") Double ppFlashlight,
        @JsonProperty("content_similarity") double contentSimilarity,
        @JsonProperty("mod_preference") double modPreference,
        @JsonProperty("difficulty_score") double difficultyScore,
        @JsonProperty("classifier_score") double classifierScore,
        @JsonProperty("final_score") double finalScore
) {}
