package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Single ranked beatmap variant returned in recommendation responses and pages. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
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
        @JsonProperty("final_score") double finalScore,
        @JsonProperty("matched_beatmap_id") Integer matchedBeatmapId,
        @JsonProperty("matched_score_id") String matchedScoreId,
        @JsonProperty("matched_beatmap_title") String matchedBeatmapTitle,
        @JsonProperty("matched_beatmap_artist") String matchedBeatmapArtist,
        @JsonProperty("matched_difficulty_name") String matchedDifficultyName,
        @JsonProperty("matched_mods") String matchedMods,
        @JsonProperty("similarity_score") Double similarityScore,
        @JsonProperty("matched_source") String matchedSource
) {
    /** Backwards-compatible constructor omitting matched-play attribution fields. */
    public Recommendation(
            String beatmapId, String beatmapsetId, long variantId,
            String title, String artist, String creator, String version,
            String status, String mods,
            double hpDrain, double circleSize, double od, double ar, double starRating,
            Integer maxCombo, Double bpm, Double minBpm, Double maxBpm,
            double lengthSeconds, int objectCount,
            Double pp, Double ppAim, Double ppSpeed, Double ppAcc, Double ppFlashlight,
            double contentSimilarity, double modPreference, double difficultyScore,
            double classifierScore, double finalScore
    ) {
        this(
                beatmapId, beatmapsetId, variantId, title, artist, creator, version, status, mods,
                hpDrain, circleSize, od, ar, starRating, maxCombo, bpm, minBpm, maxBpm,
                lengthSeconds, objectCount, pp, ppAim, ppSpeed, ppAcc, ppFlashlight,
                contentSimilarity, modPreference, difficultyScore, classifierScore, finalScore,
                null, null, null, null, null, null, null, null
        );
    }
}
