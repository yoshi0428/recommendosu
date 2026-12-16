/**
 * RecommendOsu Spring Boot backend.
 *
 * <p>Organized as a standard layered REST architecture (no server-side views; the frontend
 * and Discord bot act as clients consuming JSON DTOs from {@code com.recommendosu.shared.dto}):
 *
 * <pre>{@code
 * frontend / bot  -->  controller  -->  core (+ auth, cache, changelog, osu)  -->  repository
 *                                                    ^
 *                                                 config (wires everything together)
 * }</pre>
 *
 * <ul>
 *   <li>{@link com.recommendosu.backend.controller} &mdash; HTTP/REST controllers, auth extraction, error handling</li>
 *   <li>{@link com.recommendosu.backend.core} &mdash; recommendation engine, scoring math, catalog, and domain services</li>
 *   <li>{@link com.recommendosu.backend.repository} &mdash; SQLite persistence ({@code app.db})</li>
 *   <li>{@link com.recommendosu.backend.config} &mdash; Spring beans, YAML properties, WebMvc, OpenAPI</li>
 *   <li>{@link com.recommendosu.backend.auth}, {@link com.recommendosu.backend.cache},
 *       {@link com.recommendosu.backend.changelog}, {@link com.recommendosu.backend.osu} &mdash; focused supporting services &amp; external client</li>
 * </ul>
 */
package com.recommendosu.backend;
