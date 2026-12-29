package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Uniform JSON error response body emitted by {@code GlobalExceptionHandler}. */
public record ErrorResponse(@JsonProperty("detail") String detail) {}
