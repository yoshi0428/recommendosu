package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Single release note entry served by {@code GET /api/v1/changelog}.
 *
 * @param date ISO-8601 date string ({@code YYYY-MM-DD})
 * @param title short headline summarizing the update
 * @param changes bullet points describing individual changes
 */
@Schema(description = "Single changelog release entry")
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChangelogEntry(
        @Schema(description = "Release date in ISO-8601 format (YYYY-MM-DD)", example = "2026-11-15")
        @JsonProperty("date") String date,
        @Schema(description = "Release title", example = "Faster catalog loading")
        @JsonProperty("title") String title,
        @Schema(description = "List of bullet-point changes")
        @JsonProperty("changes") List<String> changes
) {}
