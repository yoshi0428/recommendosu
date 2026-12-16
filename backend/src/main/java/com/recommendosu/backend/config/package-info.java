/**
 * <b>Configuration &amp; Wiring layer (Spring Boot bootstrap).</b>
 *
 * <p>Owns typed {@code application.yml} properties ({@link com.recommendosu.backend.config.RecommendOsuProperties}),
 * file-backed bean factories ({@link com.recommendosu.backend.config.BackendBeansConfig}),
 * Spring MVC/CORS/argument-resolver setup ({@link com.recommendosu.backend.config.WebMvcConfig}),
 * and OpenAPI/Swagger metadata ({@link com.recommendosu.backend.config.OpenApiConfig}).
 *
 * <p>Not part of runtime request handling logic&mdash;wires the other layers together at startup.
 */
package com.recommendosu.backend.config;
