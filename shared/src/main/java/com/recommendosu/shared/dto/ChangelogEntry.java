package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Single release note entry served by {@code GET /api/v1/changelog}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChangelogEntry(
        @JsonProperty("date") String date,
        @JsonProperty("title") String title,
        @JsonProperty("body") String body,
        @JsonProperty("summary") String summary
) {
    public ChangelogEntry(String date, String title, String body) {
        this(date, title, body, null);
    }
}
