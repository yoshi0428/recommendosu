package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Logout confirmation payload. */
public record LogoutResponse(@JsonProperty("message") String message) {}
