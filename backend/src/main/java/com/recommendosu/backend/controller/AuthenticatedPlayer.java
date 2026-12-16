package com.recommendosu.backend.controller;

/** Authenticated browser session identity resolved via {@link CurrentPlayer}. */
public record AuthenticatedPlayer(long playerId, String sessionId) {}
