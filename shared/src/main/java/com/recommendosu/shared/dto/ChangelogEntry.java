package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Single release note entry served by {@code GET /api/v1/changelog}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChangelogEntry(
        @JsonProperty("date") String date,
        @JsonProperty("title") String title,
        @JsonProperty("changes") List<String> changes
) {}
