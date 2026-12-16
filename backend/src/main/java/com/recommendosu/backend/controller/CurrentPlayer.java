package com.recommendosu.backend.controller;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Resolves the authenticated player from the {@code session_id} cookie. Supports {@code long},
 * {@link Long} (player ID), or {@link AuthenticatedPlayer} (player ID + session ID).
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CurrentPlayer {
}
