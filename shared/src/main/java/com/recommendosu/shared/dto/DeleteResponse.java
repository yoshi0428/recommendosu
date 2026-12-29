package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Generic deletion response shared by link and preset DELETE endpoints. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeleteResponse(@JsonProperty("deleted") boolean deleted) {}
