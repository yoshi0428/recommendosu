package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Single ranked beatmap variant returned in recommendation responses and pages.
 *
 * @param beatmapId numeric osu! beatmap ID
 * @param beatmapsetId numeric osu! beatmapset ID
 * @param variantId unique catalog row ID for this {@code (beatmap, mods)} pair
 * @param title song title
 * @param artist song artist
 * @param creator beatmap creator username
 * @param version difficulty name
 * @param status catalog status ({@code ranked} or {@code loved})
 * @param mods canonical mod combination (e.g. {@code NM}, {@code HD}, {@code HDDT})
 * @param hpDrain mod-adjusted HP drain rate
 * @param circleSize mod-adjusted circle size (CS)
 * @param od mod-adjusted overall difficulty (OD)
 * @param ar mod-adjusted approach rate (AR)
 * @param starRating mod-adjusted star rating
 * @param maxCombo maximum achievable combo, or {@code null} when unavailable
 * @param bpm mod-adjusted base BPM, or {@code null} when unavailable
 * @param minBpm minimum BPM across timing points (currently {@code null} in materialized catalog rows)
 * @param maxBpm maximum BPM across timing points (currently {@code null} in materialized catalog rows)
 * @param lengthSeconds mod-adjusted drain/total length in seconds
 * @param objectCount total hit-object count
 * @param pp mod-adjusted SS total pp, or {@code null} when unavailable
 * @param ppAim mod-adjusted SS aim pp component, or {@code null}
 * @param ppSpeed mod-adjusted SS speed pp component, or {@code null}
 * @param ppAcc mod-adjusted SS accuracy pp component, or {@code null}
 * @param ppFlashlight mod-adjusted SS flashlight pp component, or {@code null}
 * @param contentSimilarity content similarity score in {@code [0, 1]}
 * @param modPreference normalized player affinity for this mod combination in {@code [0, 1]}
 * @param difficultyScore Gaussian fit to the player's difficulty profile in {@code [0, 1]}
 * @param classifierScore alignment with the player's NM1-NM5 skill preferences in {@code [0, 1]}
 * @param finalScore weighted composite ranking score
 */
@Schema(description = "Single ranked beatmap variant with mod-adjusted attributes and score breakdown")
@JsonIgnoreProperties(ignoreUnknown = true)
public record Recommendation(
        @Schema(description = "Numeric osu! beatmap ID", example = "129891")
        @JsonProperty("beatmap_id") String beatmapId,
        @Schema(description = "Numeric osu! beatmapset ID", example = "39804")
        @JsonProperty("beatmapset_id") String beatmapsetId,
        @Schema(description = "Catalog variant ID uniquely identifying this (beatmap, mods) combination")
        @JsonProperty("variant_id") long variantId,
        @Schema(description = "Song title")
        @JsonProperty("title") String title,
        @Schema(description = "Song artist")
        @JsonProperty("artist") String artist,
        @Schema(description = "Beatmap creator username")
        @JsonProperty("creator") String creator,
        @Schema(description = "Difficulty name")
        @JsonProperty("version") String version,
        @Schema(description = "Beatmap status", allowableValues = {"ranked", "loved"})
        @JsonProperty("status") String status,
        @Schema(description = "Canonical mod combination", example = "HDDT")
        @JsonProperty("mods") String mods,
        @Schema(description = "Mod-adjusted HP drain")
        @JsonProperty("hp_drain") double hpDrain,
        @Schema(description = "Mod-adjusted circle size (CS)")
        @JsonProperty("circle_size") double circleSize,
        @Schema(description = "Mod-adjusted overall difficulty (OD)")
        @JsonProperty("od") double od,
        @Schema(description = "Mod-adjusted approach rate (AR)")
        @JsonProperty("ar") double ar,
        @Schema(description = "Mod-adjusted star rating")
        @JsonProperty("star_rating") double starRating,
        @Schema(description = "Maximum achievable combo", nullable = true)
        @JsonProperty("max_combo") Integer maxCombo,
        @Schema(description = "Mod-adjusted base BPM", nullable = true)
        @JsonProperty("bpm") Double bpm,
        @Schema(description = "Minimum BPM across timing points", nullable = true)
        @JsonProperty("min_bpm") Double minBpm,
        @Schema(description = "Maximum BPM across timing points", nullable = true)
        @JsonProperty("max_bpm") Double maxBpm,
        @Schema(description = "Mod-adjusted length in seconds")
        @JsonProperty("length_seconds") double lengthSeconds,
        @Schema(description = "Total hit-object count")
        @JsonProperty("object_count") int objectCount,
        @Schema(description = "Mod-adjusted SS total pp", nullable = true)
        @JsonProperty("pp") Double pp,
        @Schema(description = "Mod-adjusted SS aim pp", nullable = true)
        @JsonProperty("pp_aim") Double ppAim,
        @Schema(description = "Mod-adjusted SS speed pp", nullable = true)
        @JsonProperty("pp_speed") Double ppSpeed,
        @Schema(description = "Mod-adjusted SS accuracy pp", nullable = true)
        @JsonProperty("pp_acc") Double ppAcc,
        @Schema(description = "Mod-adjusted SS flashlight pp", nullable = true)
        @JsonProperty("pp_flashlight") Double ppFlashlight,
        @Schema(description = "Content similarity score in [0, 1]")
        @JsonProperty("content_similarity") double contentSimilarity,
        @Schema(description = "Player mod affinity score in [0, 1]")
        @JsonProperty("mod_preference") double modPreference,
        @Schema(description = "Player difficulty profile match score in [0, 1]")
        @JsonProperty("difficulty_score") double difficultyScore,
        @Schema(description = "NM1-NM5 tournament classifier alignment score in [0, 1]")
        @JsonProperty("classifier_score") double classifierScore,
        @Schema(description = "Weighted composite score used for primary ranking")
        @JsonProperty("final_score") double finalScore,
        @Schema(description = "Numeric osu! beatmap ID of the highest-similarity matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_beatmap_id") Integer matchedBeatmapId,
        @Schema(description = "Unique osu! score ID of the highest-similarity matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_score_id") String matchedScoreId,
        @Schema(description = "Song title of the matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_beatmap_title") String matchedBeatmapTitle,
        @Schema(description = "Song artist of the matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_beatmap_artist") String matchedBeatmapArtist,
        @Schema(description = "Difficulty name of the matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_difficulty_name") String matchedDifficultyName,
        @Schema(description = "Canonical mod combination of the matched seed play", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("matched_mods") String matchedMods,
        @Schema(description = "Content similarity score to the matched seed play in [0, 1]", nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("similarity_score") Double similarityScore,
        @Schema(description = "Source of the matched seed play", allowableValues = {"TOP_PLAY", "RECENT_PLAY"}, nullable = true)
        @JsonInclude(JsonInclude.Include.NON_NULL)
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
