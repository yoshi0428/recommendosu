package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Request payload saving a named filter preset. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PresetRequest(
        @JsonProperty("name") String name,
        @JsonProperty("settings") RecommendationSettings settings
) {
    public static final int MAX_NAME_LENGTH = 24;

    public static String normalizeName(String rawName) {
        String trimmed = rawName == null ? "" : rawName.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Preset name must not be empty.");
        }
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("Preset name must be at most " + MAX_NAME_LENGTH + " characters.");
        }
        return trimmed;
    }
}
