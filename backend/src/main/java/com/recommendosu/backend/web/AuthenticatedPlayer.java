package com.recommendosu.backend.web;

/** Authenticated browser session identity resolved via {@link CurrentPlayer}. */
public record AuthenticatedPlayer(long playerId, String sessionId) {}
