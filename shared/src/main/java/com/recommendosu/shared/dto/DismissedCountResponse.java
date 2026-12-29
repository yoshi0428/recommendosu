package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Count of beatmaps currently dismissed by the authenticated player. */
public record DismissedCountResponse(@JsonProperty("count") int count) {}
