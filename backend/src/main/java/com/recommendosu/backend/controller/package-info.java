/**
 * <b>Controller layer (HTTP / REST API).</b>
 *
 * <p>Owns inbound HTTP endpoints ({@code /health}, {@code /api/v1/*}), session/player argument
 * extraction ({@link com.recommendosu.backend.controller.CurrentPlayer}), and HTTP error mapping
 * ({@link com.recommendosu.backend.controller.GlobalExceptionHandler}).
 *
 * <p><b>Dependencies:</b> delegates business logic to {@code core} and supporting services
 * ({@code auth}, {@code cache}, {@code changelog}, {@code osu}); never contains scoring math or SQL.
 */
package com.recommendosu.backend.controller;
