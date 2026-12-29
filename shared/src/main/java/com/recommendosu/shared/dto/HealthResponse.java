package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Liveness response payload for {@code GET /health}. */
public record HealthResponse(
        @JsonProperty("status") String status,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("catalog_synced_at") String catalogSyncedAt
) {
    public HealthResponse(String status) {
        this(status, null);
    }
}
