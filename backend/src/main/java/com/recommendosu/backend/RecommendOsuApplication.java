package com.recommendosu.backend;

import com.recommendosu.backend.config.RecommendOsuProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring Boot 4.2 entrypoint for the recommendosu Java 25 backend.
 *
 * <p>Listens on {@code http://localhost:8000} by default (configured via {@code PORT} in
 * {@code application.yml}). This process serves only the JSON API ({@code /} returns 404;
 * the React frontend is served separately via Docker Compose / nginx).
 *
 * <p>Endpoints directly inspectable in a browser:
 * <ul>
 *   <li>{@code http://localhost:8000/docs} — interactive Swagger UI.</li>
 *   <li>{@code http://localhost:8000/openapi.json} — generated OpenAPI 3 specification.</li>
 *   <li>{@code http://localhost:8000/health} — health check ({@code {"status":"ok"}}).</li>
 *   <li>{@code http://localhost:8000/api/v1/changelog} — changelog entries parsed from {@code catalog/changelog.md}.</li>
 *   <li>{@code http://localhost:8000/api/v1/auth/osu} — starts osu! OAuth login (requires
 *       {@code OSU_CLIENT_ID}, {@code OSU_CLIENT_SECRET}, and {@code OSU_REDIRECT_URI}).</li>
 *   <li>{@code http://localhost:8000/api/v1/auth/me} — current logged-in player (or 401 without a session cookie).</li>
 * </ul>
 *
 * <p>Other routes are not directly browsable: {@code /api/v1/recommend}, {@code /api/v1/feedback},
 * and {@code /api/v1/auth/logout} are {@code POST} endpoints requiring a session cookie, and
 * {@code /api/v1/bot/*} endpoints require the {@code X-Bot-Key} header.
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(RecommendOsuProperties.class)
public class RecommendOsuApplication {
    /**
     * Launches the Spring Boot application.
     *
     * @param args command-line arguments forwarded to Spring Boot
     */
    public static void main(String[] args) {
        SpringApplication.run(RecommendOsuApplication.class, args);
    }
}
