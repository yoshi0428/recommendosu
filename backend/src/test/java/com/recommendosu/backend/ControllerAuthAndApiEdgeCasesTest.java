package com.recommendosu.backend;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.cache.ResultCache;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.controller.ApiHttpException;
import com.recommendosu.backend.controller.AuthController;
import com.recommendosu.backend.controller.AuthenticatedPlayer;
import com.recommendosu.backend.controller.BotController;
import com.recommendosu.backend.controller.GlobalExceptionHandler;
import com.recommendosu.backend.controller.RecommendController;
import com.recommendosu.backend.core.ContentSimilarity;
import com.recommendosu.backend.core.FeedbackService;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.ScoreCollector;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.osu.RateLimiter;
import com.recommendosu.backend.repository.DiscordLinkRepository;
import com.recommendosu.backend.repository.DiscordPresetRepository;
import com.recommendosu.backend.repository.FeedbackRepository;
import com.recommendosu.backend.repository.SessionTokenRepository;
import com.recommendosu.backend.repository.SqliteStore;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.BotPlayerResponse;
import com.recommendosu.shared.dto.BotPresetResponse;
import com.recommendosu.shared.dto.ErrorResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ControllerAuthAndApiEdgeCasesTest {

    // ── GlobalExceptionHandler ─────────────────────────────────────────────────

    @Test
    void globalExceptionHandlerMapsEveryExceptionType() {
        GlobalExceptionHandler h = new GlobalExceptionHandler();

        ResponseEntity<ErrorResponse> r1 = h.handleApiHttp(new ApiHttpException(HttpStatus.FORBIDDEN, "no"));
        assertEquals(HttpStatus.FORBIDDEN, r1.getStatusCode());
        assertEquals("no", r1.getBody().detail());

        ResponseEntity<ErrorResponse> r2 = h.handleBadRequest(new IllegalArgumentException("bad"));
        assertEquals(HttpStatus.BAD_REQUEST, r2.getStatusCode());

        ResponseEntity<ErrorResponse> r3 = h.handleNotFound(new NoSuchElementException("missing"));
        assertEquals(HttpStatus.NOT_FOUND, r3.getStatusCode());

        ResponseEntity<ErrorResponse> r4 = h.handleRevoked(
                new OsuOAuthService.OsuAuthorizationRevokedException("revoked", null));
        assertEquals(HttpStatus.UNAUTHORIZED, r4.getStatusCode());

        ResponseEntity<ErrorResponse> r5 = h.handleUpstream(new OsuApiClient.OsuApiException(502, "raw"));
        assertEquals(HttpStatus.BAD_GATEWAY, r5.getStatusCode());
        assertEquals("Failed to communicate with osu!.", r5.getBody().detail());

        ResponseEntity<ErrorResponse> r6 = h.handleValidation(
                new MissingServletRequestParameterException("q", "String"));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, r6.getStatusCode());

        ResponseEntity<ErrorResponse> r7 = h.handleGeneric(new RuntimeException("boom"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, r7.getStatusCode());
        assertEquals("Internal server error.", r7.getBody().detail());
    }

    // ── RecommendController ────────────────────────────────────────────────────

    @Test
    void recommendControllerHandlesCancellationValidationAndScoreRedirects() {
        RecommenderService recService = mock(RecommenderService.class);
        FeedbackService feedbackService = mock(FeedbackService.class);
        ResultCache resultCache = new ResultCache();
        OsuApiClientFactory apiFactory = mock(OsuApiClientFactory.class);
        OsuApiClient appClient = mock(OsuApiClient.class);
        when(apiFactory.forApplication()).thenReturn(appClient);
        RecommendOsuProperties props = testProps("id", "secret", "http://cb", false);

        RecommendController ctrl = new RecommendController(recService, feedbackService, resultCache, apiFactory, props);
        AuthenticatedPlayer player = new AuthenticatedPlayer(42L, "sess-1");

        // Missing/blank X-Recommendation-Id
        assertThrows(ApiHttpException.class, () -> ctrl.recommend(player, null, null));
        assertThrows(ApiHttpException.class, () -> ctrl.recommend(player, null, "   "));

        // Cancelled mid-flight -> 204 with X-Recommendation-Cancelled: true
        when(recService.registerCancellation("rec-cancel")).thenReturn(new AtomicBoolean(false));
        when(recService.recommendPlayer(any(), eq("sess-1"), eq(42L), eq(false), any(), eq(true)))
                .thenThrow(new ContentSimilarity.CancellationException());
        ResponseEntity<RecommendationResponse> cancelled = ctrl.recommend(player, null, "rec-cancel");
        assertEquals(HttpStatus.NO_CONTENT, cancelled.getStatusCode());
        assertEquals("true", cancelled.getHeaders().getFirst("X-Recommendation-Cancelled"));
        verify(recService).removeCancellation("rec-cancel");

        // Page validation errors
        assertThrows(ApiHttpException.class, () -> ctrl.recommendPage("id", 42L, -1, 10, null));
        assertThrows(ApiHttpException.class, () -> ctrl.recommendPage("id", 42L, 0, 0, null));
        assertThrows(ApiHttpException.class, () -> ctrl.recommendPage("id", 42L, 0, RecommendController.MAX_PAGE_SIZE + 1, null));
        String longQuery = "a".repeat(201);
        assertThrows(ApiHttpException.class, () -> ctrl.recommendPage("id", 42L, 0, 10, longQuery));

        // redirectToScore: invalid IDs
        assertThrows(ApiHttpException.class, () -> ctrl.redirectToScore("abc", "123", 42L));
        assertThrows(ApiHttpException.class, () -> ctrl.redirectToScore("123", "xyz", 42L));

        // redirectToScore: available (cached on 2nd call)
        when(appClient.get("/scores/1001", Map.of())).thenReturn(JsonSupport.MAPPER.readTree("{\"id\":1001}"));
        ResponseEntity<Void> found1 = ctrl.redirectToScore("1001", "55", 42L);
        ResponseEntity<Void> found2 = ctrl.redirectToScore("1001", "55", 42L);
        assertEquals(HttpStatus.FOUND, found1.getStatusCode());
        assertEquals("https://osu.ppy.sh/scores/1001", found1.getHeaders().getLocation().toString());
        assertEquals("https://osu.ppy.sh/scores/1001", found2.getHeaders().getLocation().toString());
        verify(appClient, times(1)).get("/scores/1001", Map.of());

        // redirectToScore: 404 falls back to beatmap and caches false
        when(appClient.get("/scores/1002", Map.of())).thenThrow(new OsuApiClient.OsuApiNotFoundException("404"));
        ResponseEntity<Void> missing1 = ctrl.redirectToScore("1002", "55", 42L);
        ResponseEntity<Void> missing2 = ctrl.redirectToScore("1002", "55", 42L);
        assertEquals("https://osu.ppy.sh/b/55", missing1.getHeaders().getLocation().toString());
        assertEquals("https://osu.ppy.sh/b/55", missing2.getHeaders().getLocation().toString());
        verify(appClient, times(1)).get("/scores/1002", Map.of());

        // redirectToScore: transient error falls back without caching
        when(appClient.get("/scores/1003", Map.of())).thenThrow(new OsuApiClient.OsuApiException(502, "down"));
        ResponseEntity<Void> err1 = ctrl.redirectToScore("1003", "55", 42L);
        ResponseEntity<Void> err2 = ctrl.redirectToScore("1003", "55", 42L);
        assertEquals("https://osu.ppy.sh/b/55", err1.getHeaders().getLocation().toString());
        assertEquals("https://osu.ppy.sh/b/55", err2.getHeaders().getLocation().toString());
        verify(appClient, times(2)).get("/scores/1003", Map.of());
    }

    // ── BotController ──────────────────────────────────────────────────────────

    @Test
    void botControllerHandlesPlayerLookupClassifyNoPredictionAndValidation() {
        VariantTable catalog = mock(VariantTable.class);
        DiscordLinkRepository links = mock(DiscordLinkRepository.class);
        DiscordPresetRepository presets = mock(DiscordPresetRepository.class);
        OsuApiClientFactory apiFactory = mock(OsuApiClientFactory.class);
        OsuApiClient appClient = mock(OsuApiClient.class);
        when(apiFactory.forApplication()).thenReturn(appClient);
        RecommenderService recService = mock(RecommenderService.class);
        ResultCache resultCache = new ResultCache();
        RecommendOsuProperties props = testProps("id", "secret", "http://cb", false);

        BotController ctrl = new BotController(catalog, links, presets, apiFactory, recService, resultCache, props);

        // player lookup success & 404
        when(appClient.get("/users/peppy/osu", Map.of("key", "username")))
                .thenReturn(JsonSupport.MAPPER.readTree("{\"id\":2,\"username\":\"peppy\"}"));
        BotPlayerResponse peppy = ctrl.player("peppy");
        assertEquals(2L, peppy.playerId());
        assertEquals("peppy", peppy.username());

        when(appClient.get("/users/ghost/osu", Map.of("key", "username")))
                .thenThrow(new OsuApiClient.OsuApiNotFoundException("404"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiHttpException.class, () -> ctrl.player("ghost")).status());

        // recommend with null body / missing or invalid X-Discord-User-Id
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT,
                assertThrows(ApiHttpException.class, () -> ctrl.recommend(null, null, false)).status());
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT,
                assertThrows(ApiHttpException.class, () -> ctrl.recommend(null, "not-a-number", false)).status());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiHttpException.class, () -> ctrl.recommend(null, "12345", false)).status());

        // classify throwing NoPredictionException -> 404
        when(catalog.classifyBeatmap("999")).thenThrow(new VariantTable.NoPredictionException("No prediction"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ApiHttpException.class, () -> ctrl.classify("999")).status());

        // savePreset with null body -> 400
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ApiHttpException.class, () -> ctrl.savePreset(1L, null)).status());
    }

    // ── AuthController ─────────────────────────────────────────────────────────

    @Test
    void authControllerCallbackSuccessErrorBranchesAndLogout(@TempDir Path tmp) {
        SqliteStore store = new SqliteStore(tmp.resolve("app.db"));
        store.initialize();
        SessionTokenRepository sessionTokens = new SessionTokenRepository(store);
        OsuOAuthService oauthService = mock(OsuOAuthService.class);
        OsuApiClientFactory apiFactory = mock(OsuApiClientFactory.class);
        RecommendOsuProperties props = testProps("id", "secret", "http://cb", true);
        AuthController ctrl = new AuthController(props, sessionTokens, oauthService, apiFactory);

        // Error branches
        assertThrows(ApiHttpException.class, () -> ctrl.osuCallback("c", "s", "access_denied"));
        assertThrows(ApiHttpException.class, () -> ctrl.osuCallback(null, "s", null));
        assertThrows(ApiHttpException.class, () -> ctrl.osuCallback("c", "  ", null));
        assertThrows(ApiHttpException.class, () -> ctrl.osuCallback("c", "invalid-state", null));

        // Happy path callback
        sessionTokens.storeState("good-state");
        when(oauthService.exchangeCodeForToken("auth-code"))
                .thenReturn(new OsuOAuthService.TokenPayload("acc-tok", "ref-tok", Duration.ofHours(1)));
        when(apiFactory.getAuthenticatedUser("acc-tok"))
                .thenReturn(JsonSupport.MAPPER.readTree("{\"id\":777,\"username\":\"user777\"}"));

        ResponseEntity<Void> resp = ctrl.osuCallback("auth-code", "good-state", null);
        assertEquals(HttpStatus.FOUND, resp.getStatusCode());
        assertEquals("/", resp.getHeaders().getLocation().toString());
        String setCookie = resp.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("session_id="));
        assertTrue(setCookie.contains("Secure"));

        // Logout with null/blank cookie does not fail
        assertEquals(HttpStatus.OK, ctrl.logout(null).getStatusCode());
        assertEquals(HttpStatus.OK, ctrl.logout("   ").getStatusCode());
    }

    // ── OsuOAuthService ────────────────────────────────────────────────────────

    @Test
    void oauthServiceCoversExchangeConcurrentRotationErrorsAndMissingConfig(@TempDir Path tmp) throws Exception {
        SqliteStore store = new SqliteStore(tmp.resolve("app.db"));
        store.initialize();
        SessionTokenRepository repo = new SessionTokenRepository(store);

        AtomicReference<String> mode = new AtomicReference<>("ok");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/token", ex -> {
            switch (mode.get()) {
                case "ok" -> respond(ex, 200, "{\"access_token\":\"new-acc\",\"refresh_token\":\"new-ref\",\"expires_in\":3600}");
                case "minimal" -> respond(ex, 200, "{\"access_token\":\"min-acc\"}");
                case "missing_token" -> respond(ex, 200, "{\"expires_in\":3600}");
                case "500" -> respond(ex, 500, "server error");
                case "400_rotate" -> {
                    // Simulate another thread rotating the token before this 400 arrives
                    repo.updateTokens("sess-rot", "rotated-acc", "rotated-ref", Duration.ofHours(1));
                    respond(ex, 400, "{\"error\":\"invalid_grant\"}");
                }
                default -> respond(ex, 500, "err");
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/oauth/token";
            RecommendOsuProperties fullProps = testProps("cid", "csec", "http://localhost/cb", false);
            OsuOAuthService svc = new OsuOAuthService(fullProps, repo, url);

            // exchangeCodeForToken
            OsuOAuthService.TokenPayload exchanged = svc.exchangeCodeForToken("code123");
            assertEquals("new-acc", exchanged.accessToken());

            // minimal payload omits refresh_token and expires_in -> uses defaults
            mode.set("minimal");
            OsuOAuthService.TokenPayload minimal = svc.refreshAccessToken("old-ref");
            assertEquals("min-acc", minimal.accessToken());
            assertEquals("old-ref", minimal.refreshToken());
            assertEquals(Duration.ofSeconds(3600), minimal.expiresIn());

            // missing access_token -> 502 OsuApiException
            mode.set("missing_token");
            assertThrows(OsuApiClient.OsuApiException.class, () -> svc.exchangeCodeForToken("code"));

            // getAccessToken: 500 error rethrows without deleting session
            String s500 = repo.createSession(1L);
            repo.storeTokens(s500, 1L, "exp-acc", "exp-ref", Duration.ofSeconds(-10));
            mode.set("500");
            assertEquals(500, assertThrows(OsuApiClient.OsuApiException.class, () -> svc.getAccessToken(s500)).statusCode());
            assertTrue(repo.getSessionPlayerId(s500).isPresent());

            // getAccessToken: concurrent rotation on 400 returns rotated token
            store.execute("INSERT INTO sessions (session_id, player_id, created_at, expires_at) VALUES (?, ?, ?, ?)",
                    "sess-rot", 2L, 1.0, 9999999999.0);
            repo.storeTokens("sess-rot", 2L, "old-acc", "old-ref", Duration.ofSeconds(-10));
            mode.set("400_rotate");
            assertEquals("rotated-acc", svc.getAccessToken("sess-rot"));

            // Missing OAuth/client config
            OsuOAuthService unconfigured = new OsuOAuthService(testProps("", "", "", false), repo, url);
            assertThrows(IllegalStateException.class, unconfigured::getApplicationAccessToken);
            assertThrows(IllegalStateException.class, () -> unconfigured.buildAuthorizationUrl("st"));

            // Unreachable token endpoint -> IOException wrapped as 502 OsuApiException
            OsuOAuthService dead = new OsuOAuthService(fullProps, repo, "http://127.0.0.1:1/oauth/token");
            assertEquals(502, assertThrows(OsuApiClient.OsuApiException.class, () -> dead.exchangeCodeForToken("c")).statusCode());
        } finally {
            server.stop(0);
        }
    }

    // ── OsuApiClient, OsuApiClientFactory, RateLimiter ─────────────────────────

    @Test
    void osuApiClientCovers401Hook429BadHeader5xx403InvalidJsonAndFactory() throws Exception {
        AtomicInteger calls401 = new AtomicInteger();
        AtomicInteger calls429 = new AtomicInteger();
        AtomicInteger calls500 = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok-after-401", ex -> {
            if (calls401.incrementAndGet() == 1) respond(ex, 401, "{}");
            else respond(ex, 200, "{\"ok\":true}");
        });
        server.createContext("/bad-retry-after", ex -> {
            if (calls429.incrementAndGet() == 1) {
                ex.getResponseHeaders().add("Retry-After", "not-a-number");
                respond(ex, 429, "{}");
            } else {
                respond(ex, 200, "{\"ok\":true}");
            }
        });
        server.createContext("/always-500", ex -> {
            calls500.incrementAndGet();
            respond(ex, 500, "err");
        });
        server.createContext("/forbidden", ex -> respond(ex, 403, "nope"));
        server.createContext("/bad-json", ex -> respond(ex, 200, "{not-json"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            RateLimiter fast = new RateLimiter(100, 0.0, 0.0, () -> 100.0, _ -> {});

            // 401 with hook retries immediately and succeeds
            AtomicBoolean invalidated = new AtomicBoolean();
            OsuApiClient withHook = new OsuApiClient(() -> "tok", () -> invalidated.set(true),
                    OsuApiClient.Priority.FOREGROUND, fast, base, _ -> {});
            JsonNode ok = withHook.get("/ok-after-401", Map.of());
            assertTrue(ok.get("ok").asBoolean());
            assertTrue(invalidated.get());

            // 401 without hook throws IllegalStateException
            calls401.set(0);
            OsuApiClient noHook = new OsuApiClient("tok", false, fast, base, _ -> {});
            assertThrows(IllegalStateException.class, () -> noHook.get("/ok-after-401", Map.of()));

            // 429 with non-numeric Retry-After falls back to backoff
            assertTrue(noHook.get("/bad-retry-after", null).get("ok").asBoolean());

            // 500 exhausts retries
            assertEquals(500, assertThrows(OsuApiClient.OsuApiException.class, () -> noHook.get("/always-500", Map.of())).statusCode());
            assertEquals(OsuApiClient.MAX_RETRIES, calls500.get());

            // 403 fails immediately
            assertEquals(403, assertThrows(OsuApiClient.OsuApiException.class, () -> noHook.get("/forbidden", Map.of())).statusCode());

            // Invalid JSON on 200 throws 502
            assertEquals(502, assertThrows(OsuApiClient.OsuApiException.class, () -> noHook.get("/bad-json", Map.of())).statusCode());

            // IOException exhausts retries
            OsuApiClient dead = new OsuApiClient("tok", false, fast, "http://127.0.0.1:1", _ -> {});
            assertEquals(502, assertThrows(OsuApiClient.OsuApiException.class, () -> dead.get("/x", Map.of())).statusCode());

            // OsuApiClientFactory accessors
            OsuOAuthService oauth = mock(OsuOAuthService.class);
            OsuApiClientFactory factory = new OsuApiClientFactory(oauth);
            assertNotNull(factory.forUserToken("t"));
            assertNotNull(factory.forApplication());
            assertNotNull(factory.forBackground());
        } finally {
            server.stop(0);
        }

        // RateLimiter default clock/sleeper path + interruption handling
        RateLimiter realLimiter = new RateLimiter(1, 0.002, 0.001);
        realLimiter.acquire();
        realLimiter.acquire(); // sleeps ~2ms via real sleepSeconds
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, realLimiter::acquire);
        } finally {
            Thread.interrupted(); // clear interrupt flag
        }
    }

    // ── DiscordPresetRepository, FeedbackService, SqliteStore ──────────────────

    @Test
    void presetRepoFeedbackScheduledAndSqliteStoreEdgeCases(@TempDir Path tmp) {
        SqliteStore store = new SqliteStore(tmp.resolve("app.db"));
        store.initialize();
        DiscordPresetRepository presetRepo = new DiscordPresetRepository(store);

        // Blank/null lookups & validation
        assertEquals(Optional.empty(), presetRepo.getPreset(1L, null));
        assertEquals(Optional.empty(), presetRepo.getPreset(1L, "   "));
        assertFalse(presetRepo.deletePreset(1L, null));
        assertFalse(presetRepo.deletePreset(1L, " "));
        assertThrows(IllegalArgumentException.class, () -> presetRepo.savePreset(1L, " ", null));
        String longName = "x".repeat(25);
        assertThrows(IllegalArgumentException.class, () -> presetRepo.savePreset(1L, longName, null));

        // Null settings defaults cleanly
        BotPresetResponse saved = presetRepo.savePreset(1L, "DefaultPreset", null);
        assertEquals("DefaultPreset", saved.name());

        // Corrupt JSON in DB falls back to default RecommendationSettings
        store.execute("UPDATE discord_presets SET settings_json = ? WHERE discord_user_id = ?", "{broken", 1L);
        BotPresetResponse recovered = presetRepo.getPreset(1L, "defaultpreset").orElseThrow();
        assertEquals("all", recovered.settings().beatmapStatus);

        // SqliteStore: transaction rollback on error, non-finite double & default arg binding, invalid SQL -> StoreException
        assertThrows(SqliteStore.StoreException.class, () -> store.inTransaction((SqliteStore.SqlVoidCallback) conn -> {
            store.execute("INSERT INTO discord_links (discord_user_id, player_id, username, linked_at) VALUES (?, ?, ?, ?)",
                    5L, 50L, "u", "2026-01-01");
            throw new java.sql.SQLException("boom");
        }));
        assertThrows(SqliteStore.StoreException.class, () -> store.execute("SELECT * FROM nonexistent_table_xyz"));
        // Non-finite double bound as NULL + boolean/other object bound via default branch
        store.execute("INSERT INTO feedback_events (created_at, event_type, player_id, for_player_id, recommendation_id, position, beatmap_id, variant_id, mods, final_score) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                1.0, "open", 1L, 1L, "r1", 0, "100", 1L, "NM", Double.NaN);
        assertEquals(1, store.queryList("SELECT final_score FROM feedback_events WHERE final_score IS NULL AND ? = ?",
                rs -> rs.getObject(1), true, true).size());

        // FeedbackService: scheduledCheckPlays disabled vs enabled & error handling
        FeedbackRepository fbRepo = mock(FeedbackRepository.class);
        VariantTable catalog = mock(VariantTable.class);
        ScoreCollector collector = mock(ScoreCollector.class);
        OsuApiClientFactory apiFactory = mock(OsuApiClientFactory.class);

        RecommendOsuProperties disabledProps = new RecommendOsuProperties(
                "catalog/recommender.db", "app.db", "catalog/changelog.json",
                "", "", "", false, "", "false", "false", "true", false);
        FeedbackService disabledSvc = new FeedbackService(disabledProps, fbRepo, catalog, collector, apiFactory);
        assertDoesNotThrow(() -> invokeScheduledCheck(disabledSvc));
        verifyNoInteractions(fbRepo);

        RecommendOsuProperties enabledProps = new RecommendOsuProperties(
                "catalog/recommender.db", "app.db", "catalog/changelog.json",
                "cid", "csec", "", false, "", "false", "true", "true", false);
        FeedbackService enabledSvc = new FeedbackService(enabledProps, fbRepo, catalog, collector, apiFactory);
        when(fbRepo.findDueFeedbackPlayers(any(), any())).thenReturn(List.of());
        assertDoesNotThrow(() -> invokeScheduledCheck(enabledSvc));
        verify(fbRepo).updateFeedbackPlays(any(), any());

        when(fbRepo.findDueFeedbackPlayers(any(), any())).thenThrow(new RuntimeException("db error"));
        assertDoesNotThrow(() -> invokeScheduledCheck(enabledSvc));
    }

    private static void invokeScheduledCheck(FeedbackService svc) throws Exception {
        var m = FeedbackService.class.getDeclaredMethod("scheduledCheckPlays");
        m.setAccessible(true);
        m.invoke(svc);
    }

    private static RecommendOsuProperties testProps(String cid, String csec, String redirect, boolean secureCookie) {
        return new RecommendOsuProperties(
                "catalog/recommender.db", "app.db", "catalog/changelog.json",
                cid, csec, redirect, secureCookie, "bot-key", "false", "false", "true", false
        );
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
