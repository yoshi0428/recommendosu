package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ChangelogEntry(
        @JsonProperty("date") String date,
        @JsonProperty("title") String title,
        @JsonProperty("changes") List<String> changes
) {}
