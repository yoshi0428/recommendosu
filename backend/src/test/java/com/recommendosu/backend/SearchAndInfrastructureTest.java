package com.recommendosu.backend;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.cache.ResultCache;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.core.BeatmapSearchIndex;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.store.SessionTokenRepository;
import com.recommendosu.backend.store.SqliteStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SearchAndInfrastructureTest {

    @TempDir Path tempDir;

    @Test
    void damerauWithinHandlesExactEditsTranspositionsAndBounds() {
        assertTrue(BeatmapSearchIndex.damerauWithin("freedom", "freedom", 0));
        assertFalse(BeatmapSearchIndex.damerauWithin("freedom", "freedm", 0));
        assertTrue(BeatmapSearchIndex.damerauWithin("freedom", "freedm", 1));   // deletion
        assertTrue(BeatmapSearchIndex.damerauWithin("freedom", "freedmo", 1));  // transposition
        assertTrue(BeatmapSearchIndex.damerauWithin("freedom", "freexom", 1));  // substitution
        assertFalse(BeatmapSearchIndex.damerauWithin("freedom", "xyzdom", 1));
        assertTrue(BeatmapSearchIndex.damerauWithin("freedom", "fexdom", 2));
        assertFalse(BeatmapSearchIndex.damerauWithin("abc", "abcdef", 2));
    }

    @Test
    void searchIndexDiacriticsPrefixFuzzySpacelessMultiTokenAndResultCacheSearch() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap("1", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Freedom Dive", 120.0);
            db.addBeatmap("2", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Étude Op. 10", 120.0);
            db.addBeatmap("3", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Raise My Sword", 120.0);
            VariantTable table = db.loadTable();

            BeatmapSearchIndex idx = table.searchIndex();
            assertTrue(idx.matchMask("etude")[table.beatmapCode("2")]);
            assertFalse(idx.matchMask("etude")[table.beatmapCode("1")]);
            assertTrue(idx.matchMask("freedm")[table.beatmapCode("1")]);
            assertTrue(idx.matchMask("freedomdive")[table.beatmapCode("1")]);
            assertTrue(idx.matchMask("ra")[table.beatmapCode("3")]);
            boolean[] multi = idx.matchMask("raise sword");
            assertTrue(multi[table.beatmapCode("3")] && !multi[table.beatmapCode("1")]);

            float[] scores = {0.9f, 0.8f, 0.7f};
            var vr = new VariantTable.VariantRows(table, new int[]{0, 1, 2}, scores, scores, scores, scores, scores);
            ResultCache cache = new ResultCache();
            cache.store("rec1", "player1", vr);

            for (int call = 0; call < 2; call++) { // 2nd call hits cached search
                ResultCache.PageResult page = cache.getPage("rec1", "player1", "sword", 0, 10);
                assertNotNull(page);
                assertEquals(1, page.totalCount());
                assertEquals(List.of(2), page.positions());
            }
        }
    }

    @Test
    void resultCachePagingOwnershipReplacementEmptyAndTtlExpiry() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            AtomicLong nowNanos = new AtomicLong(1_000_000_000L);
            ResultCache cache = new ResultCache(10_000_000_000L, nowNanos::get);
            float[] s = {0.9f, 0.8f, 0.7f, 0.6f, 0.5f};
            cache.store("r1", "100", new VariantTable.VariantRows(table, new int[]{0, 1, 2, 3, 4}, s, s, s, s, s));

            ResultCache.PageResult p1 = cache.getPage("r1", "100", null, 0, 2);
            assertEquals(5, p1.totalCount());
            assertEquals(2, p1.recommendations().size());
            ResultCache.PageResult pastEnd = cache.getPage("r1", "100", null, 10, 5);
            assertEquals(5, pastEnd.totalCount());
            assertTrue(pastEnd.recommendations().isEmpty());
            assertNull(cache.getPage("r1", "200", null, 0, 5));

            cache.store("r2", "100", VariantTable.VariantRows.empty(table));
            assertNull(cache.getPage("r1", "100", null, 0, 5));
            assertEquals(0, cache.getPage("r2", "100", null, 0, 5).totalCount());

            nowNanos.addAndGet(11_000_000_000L);
            cache.evictExpiredScheduled();
            assertNull(cache.getPage("r2", "100", null, 0, 5));

            // Global LRU row cap evicts oldest owners while keeping recently accessed ones.
            ResultCache bounded = new ResultCache(10_000_000_000L, nowNanos::get, 6);
            var threeRows = new VariantTable.VariantRows(table, new int[]{0, 1, 2},
                    new float[]{0.9f, 0.8f, 0.7f}, new float[]{0f, 0f, 0f}, new float[]{0f, 0f, 0f}, new float[]{0f, 0f, 0f}, new float[]{0.9f, 0.8f, 0.7f});
            bounded.store("u1", "owner1", threeRows);
            bounded.store("u2", "owner2", threeRows);
            assertNotNull(bounded.getPage("u1", "owner1", null, 0, 1)); // touches u1 so u2 becomes LRU
            bounded.store("u3", "owner3", threeRows); // 6 + 3 > 6 -> evicts u2
            assertNotNull(bounded.getPage("u1", "owner1", null, 0, 1));
            assertNull(bounded.getPage("u2", "owner2", null, 0, 1));
            assertNotNull(bounded.getPage("u3", "owner3", null, 0, 1));
        }
    }

    @Test
    void cancellationLifecycle() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            RecommenderService service = RecommenderService.offline(db.loadTable(), db.scores, db.playedBeatmaps);
            assertFalse(service.cancel("nonexistent"));
            AtomicBoolean token = service.registerCancellation("req-1");
            assertFalse(token.get());
            assertTrue(service.cancel("req-1"));
            assertTrue(token.get());
            service.removeCancellation("req-1");
            assertFalse(service.cancel("req-1"));
        }
    }

    @Test
    void oauthStateSessionsAndTokenCascadeDelete() {
        SqliteStore store = new SqliteStore(tempDir.resolve("app.db"));
        store.initialize();
        SessionTokenRepository repo = new SessionTokenRepository(store);

        repo.storeState("st-1");
        assertTrue(repo.consumeState("st-1"));
        assertFalse(repo.consumeState("st-1"));
        assertFalse(repo.consumeState("never-stored"));

        repo.storeState("st-expired");
        store.execute("UPDATE oauth_states SET created_at = 0 WHERE state = ?", "st-expired");
        assertFalse(repo.consumeState("st-expired"));

        String s1 = repo.createSession(42L), s2 = repo.createSession(42L);
        assertNotEquals(s1, s2);
        assertEquals(42L, repo.getSessionPlayerId(s1).orElseThrow());

        repo.storeTokens(s1, 42L, "acc-1", "ref-1", Duration.ofHours(1));
        repo.storeTokens(s1, 42L, "acc-2", "ref-2", Duration.ofHours(1));
        assertEquals("acc-2", repo.getTokens(s1).orElseThrow().accessToken());

        store.execute("UPDATE sessions SET expires_at = 0 WHERE session_id = ?", s1);
        assertTrue(repo.getSessionPlayerId(s1).isEmpty());
        assertTrue(repo.getTokens(s1).isEmpty());
    }

    @Test
    void oauthRefreshConcurrentRotationRevocationOutageAndAppTokenCache() throws Exception {
        SqliteStore store = new SqliteStore(tempDir.resolve("oauth_app.db"));
        store.initialize();
        SessionTokenRepository repo = new SessionTokenRepository(store);

        AtomicInteger tokenStatus = new AtomicInteger(200), tokenCalls = new AtomicInteger(0);
        String[] responseBody = {"{\"access_token\":\"fresh-acc\",\"refresh_token\":\"fresh-ref\",\"expires_in\":3600}"};

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/token", ex -> {
            tokenCalls.incrementAndGet();
            TestCatalogBuilder.respondJson(ex, tokenStatus.get(), responseBody[0]);
        });
        server.start();
        try {
            String tokenUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/oauth/token";
            var cfg = new RecommendOsuProperties(
                    tempDir.resolve("r.db").toString(), store.path().toString(), tempDir.resolve("c.json").toString(),
                    "cid", "csec", "http://localhost/cb", false, "key", "false", "false", "true", false);
            OsuOAuthService oauth = new OsuOAuthService(cfg, repo, tokenUrl);

            String sid = repo.createSession(10L);
            repo.storeTokens(sid, 10L, "still-valid", "ref-1", Duration.ofHours(1));
            assertEquals("still-valid", oauth.getAccessToken(sid));
            assertEquals(0, tokenCalls.get());

            repo.storeTokens(sid, 10L, "expiring", "ref-1", Duration.ofSeconds(10));
            assertEquals("fresh-acc", oauth.getAccessToken(sid));
            assertEquals(1, tokenCalls.get());
            assertEquals("fresh-ref", repo.getTokens(sid).orElseThrow().refreshToken());

            repo.storeTokens(sid, 10L, "expiring2", "ref-2", Duration.ofSeconds(10));
            tokenStatus.set(500);
            responseBody[0] = "{\"error\":\"server_error\"}";
            assertThrows(OsuApiClient.OsuApiException.class, () -> oauth.getAccessToken(sid));
            assertTrue(repo.getSessionPlayerId(sid).isPresent());

            tokenStatus.set(401);
            assertThrows(OsuOAuthService.OsuAuthorizationRevokedException.class, () -> oauth.getAccessToken(sid));
            assertTrue(repo.getSessionPlayerId(sid).isEmpty());

            String noTokSession = repo.createSession(11L);
            assertThrows(IllegalArgumentException.class, () -> oauth.getAccessToken(noTokSession));

            tokenStatus.set(200);
            responseBody[0] = "{\"access_token\":\"app-tok-1\",\"expires_in\":3600}";
            int callsBefore = tokenCalls.get();
            assertEquals("app-tok-1", oauth.getApplicationAccessToken());
            assertEquals("app-tok-1", oauth.getApplicationAccessToken());
            assertEquals(callsBefore + 1, tokenCalls.get());

            responseBody[0] = "{\"access_token\":\"app-tok-2\",\"expires_in\":3600}";
            oauth.invalidateApplicationAccessToken();
            assertEquals("app-tok-2", oauth.getApplicationAccessToken());
            assertEquals(callsBefore + 2, tokenCalls.get());
        } finally {
            server.stop(0);
        }
    }
}
