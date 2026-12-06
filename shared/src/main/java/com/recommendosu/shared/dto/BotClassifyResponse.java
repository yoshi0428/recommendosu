package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * Beatmap metadata and NM1-NM5 tournament skill probabilities returned by {@code GET /api/v1/bot/classify/{beatmapId}}.
 *
 * @param beatmapId numeric osu! beatmap ID
 * @param beatmapsetId numeric osu! beatmapset ID, or {@code null} if unknown
 * @param title song title
 * @param artist song artist
 * @param creator beatmap mapper username
 * @param version difficulty name
 * @param status catalog status ({@code ranked} or {@code loved})
 * @param starRating NoMod star rating
 * @param predictions normalized NM1-NM5 probability distribution summing to {@code 1.0}
 */
@Schema(description = "Beatmap metadata and precomputed NM1-NM5 classifier probabilities")
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotClassifyResponse(
        @Schema(description = "Numeric osu! beatmap ID", example = "129891")
        @JsonProperty("beatmap_id") String beatmapId,
        @Schema(description = "Numeric osu! beatmapset ID", example = "39804", nullable = true)
        @JsonProperty("beatmapset_id") String beatmapsetId,
        @Schema(description = "Song title", example = "FREEDOM DiVE")
        @JsonProperty("title") String title,
        @Schema(description = "Song artist", example = "xi")
        @JsonProperty("artist") String artist,
        @Schema(description = "Beatmap creator username", example = "Nakagawa-Kanon")
        @JsonProperty("creator") String creator,
        @Schema(description = "Difficulty name", example = "FOUR DIMENSIONS")
        @JsonProperty("version") String version,
        @Schema(description = "Beatmap status", allowableValues = {"ranked", "loved"})
        @JsonProperty("status") String status,
        @Schema(description = "NoMod star rating", example = "7.25")
        @JsonProperty("star_rating") double starRating,
        @Schema(description = "Probability distribution across tournament slots NM1-NM5 (sum = 1.0)")
        @JsonProperty("predictions") Map<String, Double> predictions
) {}
