package com.recommendosu.backend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.auth.SessionTokenRepository;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.AuthMeResponse;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.DeleteResponse;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.CancelResponse;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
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

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = RecommendOsuApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BackendIntegrationTest {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @TempDir static Path sharedTempDir;
    static Path catalogDbPath, appDbPath, changelogPath;

    @LocalServerPort int port;
    @Autowired ScoreRepository scores;
    @Autowired SessionTokenRepository sessionTokens;
    @Autowired VariantTable catalog;

    @BeforeAll
    static void setupFixtures() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(sharedTempDir)) {
            db.addBeatmap("100", 6.4, 190.0, 9.2, 8.5, 4.0, "ranked", 2020, List.of("NM"), new double[]{0.1, 0.6, 0.1, 0.1, 0.1}, "Seed Song", 140.0);
            db.addBeatmap("101", 5.6, 180.0, 9.0, 8.3, 4.0, "ranked", 2020, List.of("NM"), null, "Seed Song 2", 135.0);
            db.addBeatmap("200", 6.1, 222.0, 9.3, 9.0, 4.0, "ranked", 2012, List.of("NM", "HD"), new double[]{0.05, 0.7, 0.1, 0.1, 0.05}, "Freedom Dive", 160.0);
            db.addBeatmap("300", 5.9, 185.0, 9.2, 8.5, 4.0, "ranked", 2019, List.of("NM", "EZ"), new double[]{0.2, 0.5, 0.1, 0.1, 0.1}, "Raise My Sword", 145.0);
            catalogDbPath = db.catalogPath;
        }
        appDbPath = sharedTempDir.resolve("app.db");
        changelogPath = sharedTempDir.resolve("changelog.json");
        Files.writeString(changelogPath, """
                [
                  {"date": "2026-10-01", "title": "Older", "changes": ["Old item"]},
                  {"date": "2026-11-15", "title": "Newer", "changes": ["New item"]}
                ]""");
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("recommendosu.db-path", () -> catalogDbPath.toString());
        registry.add("recommendosu.app-db-path", () -> appDbPath.toString());
        registry.add("recommendosu.changelog-path", () -> changelogPath.toString());
        registry.add("recommendosu.osu-client-id", () -> "test-client-id");
        registry.add("recommendosu.osu-client-secret", () -> "test-client-secret");
        registry.add("recommendosu.osu-redirect-uri", () -> "http://localhost/api/v1/auth/osu/callback");
        registry.add("recommendosu.bot-api-key", () -> "test-bot-key");
        registry.add("recommendosu.played-maps-sync", () -> "false");
        registry.add("recommendosu.feedback-check", () -> "false");
        registry.add("recommendosu.variant-table-cache", () -> "true");
        registry.add("recommendosu.update-scores-online", () -> "false");
    }

    @Test
    void healthChangelogAndAuthEndpointsWork() throws Exception {
        String sid = sessionTokens.createSession(777L);
        String cookie = "session_id=" + sid;

        assertTrue(Files.isRegularFile(VariantTable.cachePathFor(catalogDbPath)));
        assertTrue(catalog.rowCount > 0);

        // Health & Changelog (newest first)
        var health = send("GET", "/health", null);
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("\"ok\""));
        assertTrue(health.body().contains("catalog_synced_at"));

        var cl = send("GET", "/api/v1/changelog", null);
        assertEquals(200, cl.statusCode());
        assertTrue(cl.body().indexOf("Newer") < cl.body().indexOf("Older"));

        // Auth /me & logout invalidation
        assertEquals(401, send("GET", "/api/v1/auth/me", null).statusCode());
        var me = send("GET", "/api/v1/auth/me", null, "Cookie", cookie);
        assertEquals(200, me.statusCode());
        AuthMeResponse meDto = readJson(me, AuthMeResponse.class);
        assertEquals(777L, meDto.playerId());
        assertNotNull(meDto.catalogSyncedAt());

        assertEquals(200, send("POST", "/api/v1/auth/logout", "", "Cookie", cookie).statusCode());
        assertEquals(401, send("GET", "/api/v1/auth/me", null, "Cookie", cookie).statusCode());
    }

    @Test
    void webApiEndpointsParity() throws Exception {
        seedPlayer777("sc");
        String sid = sessionTokens.createSession(777L);
        String cookie = "session_id=" + sid;

        // Web /recommend + /page?q=... + /cancel
        assertEquals(400, send("POST", "/api/v1/recommend", "{}", "Cookie", cookie).statusCode());
        var recResp = send("POST", "/api/v1/recommend", "{\"excluded_mods\":[\"EZ\",\"HT\",\"FL\"]}", "Cookie", cookie, "X-Recommendation-Id", "req-abc");
        assertEquals(200, recResp.statusCode(), recResp.body());
        var parsedRec = readJson(recResp, RecommendationResponse.class);
        assertEquals("req-abc", parsedRec.recommendationId());
        assertEquals(777L, parsedRec.playerId());
        assertTrue(parsedRec.totalCount() >= 2);
        assertTrue(parsedRec.recommendations().stream().noneMatch(r -> r.beatmapId().equals("100")));

        var searchPage = send("GET", "/api/v1/recommend/req-abc/page?offset=0&limit=10&q=freedm", null, "Cookie", cookie);
        assertEquals(200, searchPage.statusCode(), searchPage.body());
        var parsedPage = readJson(searchPage, RecommendationPageResponse.class);
        assertTrue(parsedPage.totalCount() >= 1);
        assertNotNull(parsedPage.positions());
        assertEquals(parsedPage.recommendations().size(), parsedPage.positions().size());

        var cancelResp = send("POST", "/api/v1/recommend/req-abc/cancel", "", "Cookie", cookie);
        assertEquals(200, cancelResp.statusCode());
        assertFalse(readJson(cancelResp, CancelResponse.class).cancelled());

        // Feedback endpoint
        long firstVariantId = parsedRec.recommendations().getFirst().variantId();
        String fbJson = String.format(
                "{\"event_type\":\"open\",\"recommendation_id\":\"req-abc\",\"variant_id\":%d,\"position\":0,\"for_player_id\":777,\"final_score\":0.85}",
                firstVariantId
        );
        assertEquals(204, send("POST", "/api/v1/feedback", fbJson, "Cookie", cookie).statusCode());
    }

    @Test
    void scoreRedirectFallsBackToBeatmapAndRejectsInvalidIds() throws Exception {
        String cookie = "session_id=" + sessionTokens.createSession(777L);

        assertEquals(401, send("GET", "/api/v1/scores/12345/redirect?beatmap_id=200", null).statusCode());
        assertEquals(400, send("GET", "/api/v1/scores/not-a-num/redirect?beatmap_id=200", null, "Cookie", cookie).statusCode());
        var redirectResp = send("GET", "/api/v1/scores/12345/redirect?beatmap_id=200", null, "Cookie", cookie);
        assertEquals(302, redirectResp.statusCode());
        assertEquals("https://osu.ppy.sh/b/200", redirectResp.headers().firstValue("location").orElse(null));
    }

    @Test
    void botApiEndpointsParity() throws Exception {
        seedPlayer777("bot");

        // Bot auth, recommend, page, classify & links CRUD
        assertEquals(401, send("GET", "/api/v1/bot/classify/200", null, "X-Bot-Key", "wrong-key").statusCode());

        var botRec = send("POST", "/api/v1/bot/recommend", "{\"player_id\":777,\"excluded_mods\":[\"EZ\"]}", "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "123456789");
        assertEquals(200, botRec.statusCode(), botRec.body());
        var parsedBotRec = readJson(botRec, RecommendationResponse.class);
        assertEquals(777L, parsedBotRec.playerId());
        assertTrue(parsedBotRec.totalCount() >= 2);

        var botPage = send("GET", "/api/v1/bot/recommend/" + parsedBotRec.recommendationId() + "/page?offset=0&limit=10", null, "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "123456789");
        assertEquals(200, botPage.statusCode(), botPage.body());
        assertEquals(parsedBotRec.totalCount(), readJson(botPage, RecommendationPageResponse.class).totalCount());

        var classify = send("GET", "/api/v1/bot/classify/200", null, "X-Bot-Key", "test-bot-key");
        assertEquals(200, classify.statusCode());
        assertEquals(0.7, readJson(classify, BotClassifyResponse.class).predictions().get("NM2"), 1e-6);
        assertEquals(404, send("GET", "/api/v1/bot/classify/999999", null, "X-Bot-Key", "test-bot-key").statusCode());

        assertEquals(200, send("PUT", "/api/v1/bot/links/999", "{\"player_id\":777,\"username\":\"Tester\"}", "X-Bot-Key", "test-bot-key").statusCode());
        var getLink = send("GET", "/api/v1/bot/links/999", null, "X-Bot-Key", "test-bot-key");
        assertEquals(200, getLink.statusCode());
        assertEquals("Tester", readJson(getLink, BotPlayerResponse.class).username());
        var delLink = send("DELETE", "/api/v1/bot/links/999", null, "X-Bot-Key", "test-bot-key");
        assertEquals(200, delLink.statusCode());
        assertTrue(readJson(delLink, DeleteResponse.class).deleted());
        assertEquals(404, send("GET", "/api/v1/bot/links/999", null, "X-Bot-Key", "test-bot-key").statusCode());
    }

    @Test
    void apiAuthProtectionValidationLimitsIsolationAndOAuthCallbackErrors() throws Exception {
        seedPlayer777("iso");
        String c777 = "session_id=" + sessionTokens.createSession(777L);
        String c888 = "session_id=" + sessionTokens.createSession(888L);

        // Protected endpoints require login & reject invalid session cookie
        assertEquals(401, send("GET", "/api/v1/auth/me", null, "Cookie", "session_id=bogus").statusCode());
        assertEquals(401, send("POST", "/api/v1/recommend", "{}", "X-Recommendation-Id", "r1").statusCode());
        assertEquals(401, send("POST", "/api/v1/feedback", "{}").statusCode());

        // Login redirects to osu! with stored state; callback rejects bad params
        var loginRedirect = send("GET", "/api/v1/auth/osu", null);
        assertEquals(302, loginRedirect.statusCode());
        String loc = loginRedirect.headers().firstValue("Location").orElse("");
        assertTrue(loc.startsWith("https://osu.ppy.sh/oauth/authorize?") && loc.contains("state="));

        for (String qs : List.of("error=access_denied", "state=abc", "code=xyz", "code=xyz&state=unknown")) {
            assertEquals(400, send("GET", "/api/v1/auth/osu/callback?" + qs, null).statusCode());
        }

        // Settings validation, page limits, query limits, and cross-player isolation
        assertEquals(400, send("POST", "/api/v1/recommend", "{\"beatmap_statuses\":[\"unknown_status\"]}", "Cookie", c777, "X-Recommendation-Id", "bad-settings").statusCode());
        assertEquals(400, send("POST", "/api/v1/recommend", "{\"beatmap_statuses\":[]}", "Cookie", c777, "X-Recommendation-Id", "empty-statuses").statusCode());
        assertEquals(200, send("POST", "/api/v1/recommend", "{\"beatmap_statuses\":[\"ranked\",\"graveyard\"]}", "Cookie", c777, "X-Recommendation-Id", "multi-status").statusCode());
        assertEquals(200, send("POST", "/api/v1/recommend", "{\"beatmap_status\":\"loved\"}", "Cookie", c777, "X-Recommendation-Id", "legacy-status").statusCode());
        assertEquals(200, send("POST", "/api/v1/recommend", "{\"min_stars\":0}", "Cookie", c777, "X-Recommendation-Id", "iso-req").statusCode());
        assertEquals(422, send("GET", "/api/v1/recommend/iso-req/page?limit=5001", null, "Cookie", c777).statusCode());
        assertEquals(422, send("GET", "/api/v1/recommend/iso-req/page?q=" + "a".repeat(201), null, "Cookie", c777).statusCode());
        assertEquals(404, send("GET", "/api/v1/recommend/iso-req/page", null, "Cookie", c888).statusCode());
        assertEquals(404, send("GET", "/api/v1/recommend/no-such-id/page", null, "Cookie", c777).statusCode());

        // Bot validation, page limits, Discord-user isolation, and web-vs-bot isolation
        assertEquals(422, send("POST", "/api/v1/bot/recommend", "{\"player_id\":777}", "X-Bot-Key", "test-bot-key").statusCode());
        assertEquals(400, send("POST", "/api/v1/bot/recommend", "{}", "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "777").statusCode());

        var botRec = send("POST", "/api/v1/bot/recommend", "{\"player_id\":777,\"min_stars\":0}", "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "777");
        assertEquals(200, botRec.statusCode());
        String botRecId = readJson(botRec, RecommendationResponse.class).recommendationId();

        assertEquals(200, send("GET", "/api/v1/recommend/iso-req/page", null, "Cookie", c777).statusCode());
        assertEquals(422, send("GET", "/api/v1/bot/recommend/" + botRecId + "/page?limit=101", null, "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "777").statusCode());
        assertEquals(404, send("GET", "/api/v1/bot/recommend/" + botRecId + "/page", null, "X-Bot-Key", "test-bot-key", "X-Discord-User-Id", "888").statusCode());
    }

    @Test
    void swaggerUiAndOpenApiSpecExposeAllRoutesWithoutCurrentPlayerLeakage() throws Exception {
        var specResp = send("GET", "/openapi.json", null);
        assertEquals(200, specResp.statusCode(), specResp.body());

        var spec = JsonSupport.MAPPER.readTree(specResp.body());
        assertEquals("recommendosu API", spec.path("info").path("title").asString());
        assertTrue(spec.path("components").path("securitySchemes").has("sessionCookie"));
        assertTrue(spec.path("components").path("securitySchemes").has("botApiKey"));

        var paths = spec.path("paths");
        for (String expectedPath : List.of(
                "/health",
                "/api/v1/changelog",
                "/api/v1/auth/osu",
                "/api/v1/auth/osu/callback",
                "/api/v1/auth/me",
                "/api/v1/auth/logout",
                "/api/v1/recommend",
                "/api/v1/recommend/{recommendationId}/page",
                "/api/v1/recommend/{recommendationId}/cancel",
                "/api/v1/feedback",
                "/api/v1/bot/players/{username}",
                "/api/v1/bot/recommend",
                "/api/v1/bot/recommend/{recommendationId}/page",
                "/api/v1/bot/classify/{beatmapId}",
                "/api/v1/bot/links/{discordUserId}"
        )) {
            assertTrue(paths.has(expectedPath), "Missing OpenAPI path: " + expectedPath);
        }

        // @CurrentPlayer parameters must be hidden from OpenAPI parameter lists.
        assertFalse(paths.path("/api/v1/auth/me").path("get").has("parameters"));
        for (var param : paths.path("/api/v1/recommend").path("post").path("parameters")) {
            assertNotEquals("player", param.path("name").asString());
        }

        var docsRedirect = send("GET", "/docs", null);
        assertEquals(302, docsRedirect.statusCode());
        String location = docsRedirect.headers().firstValue("Location").orElse("");
        assertTrue(location.endsWith("/swagger-ui/index.html"), "Unexpected /docs redirect: " + location);

        var swaggerUi = send("GET", "/swagger-ui/index.html", null);
        assertEquals(200, swaggerUi.statusCode());
        assertTrue(swaggerUi.body().contains("swagger-ui"));
    }

    @Test
    void botPresetCrudPersistsCaseInsensitivelyStripsPlayerIdAndValidatesName() throws Exception {
        String key = "X-Bot-Key";
        String secret = "test-bot-key";

        // Empty initially
        HttpResponse<String> initial = send("GET", "/api/v1/bot/presets/55501", null, key, secret);
        assertEquals(200, initial.statusCode());
        assertEquals("[]", initial.body());

        // Missing preset -> 404
        assertEquals(404, send("GET", "/api/v1/bot/presets/55501/DT%20Farm", null, key, secret).statusCode());

        // Blank and overlong names -> 400
        assertEquals(400, send("PUT", "/api/v1/bot/presets/55501",
                "{\"name\":\"   \",\"settings\":{}}", key, secret).statusCode());
        assertEquals(400, send("PUT", "/api/v1/bot/presets/55501",
                "{\"name\":\"" + "A".repeat(25) + "\",\"settings\":{}}", key, secret).statusCode());

        // Save a preset (player_id must be stripped to null)
        HttpResponse<String> saved = send("PUT", "/api/v1/bot/presets/55501",
                "{\"name\":\"  DT Farm  \",\"settings\":{\"player_id\":999,\"beatmap_status\":\"ranked\",\"mods\":[\"DT\"],\"min_bpm\":220}}",
                key, secret);
        assertEquals(200, saved.statusCode());
        assertTrue(saved.body().contains("\"name\":\"DT Farm\""));
        assertTrue(saved.body().contains("\"player_id\":null"));
        assertTrue(saved.body().contains("\"min_bpm\":220.0"));

        // Case-insensitive lookup and update in place
        HttpResponse<String> fetched = send("GET", "/api/v1/bot/presets/55501/dt%20farm", null, key, secret);
        assertEquals(200, fetched.statusCode());
        assertTrue(fetched.body().contains("\"name\":\"DT Farm\""));

        HttpResponse<String> updated = send("PUT", "/api/v1/bot/presets/55501",
                "{\"name\":\"dt farm\",\"settings\":{\"beatmap_status\":\"loved\",\"min_bpm\":250}}",
                key, secret);
        assertEquals(200, updated.statusCode());
        assertTrue(updated.body().contains("\"min_bpm\":250.0"));

        // Still only 1 preset for this user; another user's list is isolated
        HttpResponse<String> list = send("GET", "/api/v1/bot/presets/55501", null, key, secret);
        assertEquals(200, list.statusCode());
        assertEquals(1, JsonSupport.MAPPER.readTree(list.body()).size());
        assertEquals("[]", send("GET", "/api/v1/bot/presets/55502", null, key, secret).body());

        // Delete case-insensitively
        HttpResponse<String> deleted = send("DELETE", "/api/v1/bot/presets/55501/DT%20FARM", null, key, secret);
        assertEquals(200, deleted.statusCode());
        assertTrue(deleted.body().contains("\"deleted\":true"));
        assertTrue(send("DELETE", "/api/v1/bot/presets/55501/DT%20FARM", null, key, secret).body().contains("\"deleted\":false"));
    }

    private void seedPlayer777(String prefix) {
        scores.upsertScores(List.of(
                new ScoreRepository.ScoreRecord(prefix + "1", 777L, "100", "ranked", 900_000L, 600, 0.985, 310.0, "S", "", "2026-12-01T00:00:00Z", "top"),
                new ScoreRepository.ScoreRecord(prefix + "2", 777L, "101", "ranked", 880_000L, 580, 0.980, 290.0, "S", "", "2026-12-02T00:00:00Z", "top"))
        );
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        if (body != null && !body.isEmpty()) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static <T> T readJson(HttpResponse<String> resp, Class<T> type) {
        return JsonSupport.MAPPER.readValue(resp.body(), type);
    }
}
