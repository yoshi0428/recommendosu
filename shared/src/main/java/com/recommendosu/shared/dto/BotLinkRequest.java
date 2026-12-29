package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Payload linking a Discord user to an osu! account. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BotLinkRequest(
        @JsonProperty("player_id") long playerId,
        @JsonProperty("username") String username
) {}
