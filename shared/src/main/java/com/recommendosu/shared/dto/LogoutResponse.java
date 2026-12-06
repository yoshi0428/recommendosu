package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload for {@code POST /api/v1/auth/logout}.
 *
 * @param message confirmation message
 */
@Schema(description = "Logout confirmation payload")
public record LogoutResponse(
        @Schema(description = "Human-readable confirmation message", example = "Logged out successfully.")
        @JsonProperty("message") String message
) {}
