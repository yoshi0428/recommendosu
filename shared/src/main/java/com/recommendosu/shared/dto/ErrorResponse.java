package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Uniform JSON error response body emitted by {@code GlobalExceptionHandler}.
 *
 * @param detail human-readable error message
 */
@Schema(description = "Error response returned on 4xx/5xx failures")
public record ErrorResponse(
        @Schema(description = "Human-readable error description", example = "Not authenticated.")
        @JsonProperty("detail") String detail
) {}
