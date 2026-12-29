package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Resolved osu! player identity. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotPlayerResponse(
        @JsonProperty("player_id") long playerId,
        @JsonProperty("username") String username
) {}
