package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record AuthMeResponse(@JsonProperty("player_id") long playerId) {}
