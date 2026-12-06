package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Liveness response payload for {@code GET /health}.
 *
 * @param status health indicator (always {@code "ok"} when serving traffic)
 */
@Schema(description = "Service liveness status")
public record HealthResponse(
        @Schema(description = "Health status string", example = "ok")
        @JsonProperty("status") String status
) {}
