package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Authenticated osu! player identity returned by {@code GET /api/v1/auth/me}. */
public record AuthMeResponse(
        @JsonProperty("player_id") long playerId,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("catalog_synced_at") String catalogSyncedAt
) {
    public AuthMeResponse(long playerId) {
        this(playerId, null);
    }
}
