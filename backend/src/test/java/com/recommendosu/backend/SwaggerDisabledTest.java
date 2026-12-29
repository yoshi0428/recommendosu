package com.recommendosu.backend;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(
        classes = RecommendOsuApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"SWAGGER_ENABLED=false"}
)
class SwaggerDisabledTest {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @TempDir static Path sharedTempDir;
    static Path catalogDbPath, appDbPath, changelogPath;

    @LocalServerPort int port;

    @BeforeAll
    static void setupFixtures() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(sharedTempDir)) {
            db.addBeatmap("100", 6.4, 190.0, 9.2, 8.5, 4.0, "ranked", 2020, List.of("NM"), new double[]{0.1, 0.6, 0.1, 0.1, 0.1}, "Seed Song", 140.0);
            catalogDbPath = db.catalogPath;
        }
        appDbPath = sharedTempDir.resolve("app.db");
        changelogPath = sharedTempDir.resolve("changelog.md");
        Files.writeString(changelogPath, "# Changelog\n");
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("recommendosu.db-path", () -> catalogDbPath.toString());
        registry.add("recommendosu.app-db-path", () -> appDbPath.toString());
        registry.add("recommendosu.changelog-path", () -> changelogPath.toString());
        registry.add("recommendosu.played-maps-sync", () -> "false");
        registry.add("recommendosu.feedback-check", () -> "false");
        registry.add("recommendosu.variant-table-cache", () -> "false");
        registry.add("recommendosu.update-scores-online", () -> "false");
    }

    @Test
    void swaggerAndOpenApiEndpointsReturn404WhenDisabled() throws Exception {
        assertEquals(200, get("/health").statusCode());
        assertEquals(404, get("/openapi.json").statusCode());
        assertEquals(404, get("/docs").statusCode());
        assertEquals(404, get("/swagger-ui/index.html").statusCode());
    }

    private HttpResponse<String> get(String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET()
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
