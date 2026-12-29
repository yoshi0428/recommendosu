package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Saved filter preset returned by web and Discord bot endpoints. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PresetResponse(
        @JsonProperty("name") String name,
        @JsonProperty("settings") RecommendationSettings settings,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("updated_at") String updatedAt
) {}
