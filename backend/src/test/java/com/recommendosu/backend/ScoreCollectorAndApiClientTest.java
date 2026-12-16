package com.recommendosu.backend;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.core.ScoreCollector;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.RateLimiter;
import com.recommendosu.backend.repository.ScoreRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.recommendosu.backend.TestCatalogBuilder.fakeApi;
import static com.recommendosu.backend.TestCatalogBuilder.json;
import static com.recommendosu.backend.TestCatalogBuilder.respondJson;
import static org.junit.jupiter.api.Assertions.*;

class ScoreCollectorAndApiClientTest {

    @TempDir Path tempDir;

    @Test
    void normalizeScoreMapsFieldsNoModsNestedUserNullPpAndRejectsIncomplete() {
        ScoreRepository.ScoreRecord rec = ScoreCollector.normalizeScore(
                json("""
                 {"id":500,"user_id":42,"beatmap":{"id":1001,"status":"ranked"},"score":950000,
                 "max_combo":600,"accuracy":0.991,"pp":350.5,"rank":"S","mods":["HD","DT"],"created_at":"2026-11-01T00:00:00Z"}
                 """),
                "top"
        );
        assertEquals("500", rec.scoreId());
        assertEquals(42L, rec.playerId());
        assertEquals("1001", rec.beatmapId());
        assertEquals("HD,DT", rec.mods());
        assertEquals(350.5, rec.pp(), 1e-9);
        assertEquals("top", rec.source());

        ScoreRepository.ScoreRecord rec2 = ScoreCollector.normalizeScore(
                json("{\"id\":501,\"user\":{\"id\":99},\"beatmap\":{\"id\":1002},\"mods\":[],\"pp\":null}"),
                "recent"
        );
        assertEquals(99L, rec2.playerId());
        assertEquals("", rec2.mods());
        assertNull(rec2.pp());

        JsonNode missingUser = json("{\"id\":1,\"beatmap\":{\"id\":10}}");
        JsonNode missingBeatmap = json("{\"id\":1,\"user_id\":10}");
        assertThrows(IllegalArgumentException.class, () -> ScoreCollector.normalizeScore(missingUser, "top"));
        assertThrows(IllegalArgumentException.class, () -> ScoreCollector.normalizeScore(missingBeatmap, "top"));
    }

    @Test
    void storePlayerScoresSkipsUnknownMapsMergesSourcesAndKeepsHistory() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(100, 5.0, 180.0);
            db.addBeatmap(200, 5.5, 190.0);
            ScoreCollector collector = new ScoreCollector(db.scores, db.loadTable());

            JsonNode top100 = json("{\"id\":1,\"user_id\":7,\"beatmap\":{\"id\":100,\"status\":\"ranked\"},\"pp\":250.0,\"rank\":\"S\",\"mods\":[\"HD\"],\"created_at\":\"2026-10-01T00:00:00Z\"}");
            JsonNode topUnknown = json("{\"id\":2,\"user_id\":7,\"beatmap\":{\"id\":999999,\"status\":\"unranked\"},\"pp\":0.0,\"rank\":\"A\",\"mods\":[],\"created_at\":\"2026-10-01T00:00:00Z\"}");
            JsonNode recent200 = json("{\"id\":3,\"user_id\":7,\"beatmap\":{\"id\":200,\"status\":\"ranked\"},\"pp\":210.0,\"rank\":\"A\",\"mods\":[],\"created_at\":\"2026-10-02T00:00:00Z\"}");

            assertEquals(3, collector.storePlayerScores(List.of(top100, topUnknown), List.of(top100, recent200)));
            List<ScoreRepository.PlayerScore> loaded = db.scores.loadPlayerScores(7L);
            assertEquals(2, loaded.size());
            assertTrue(loaded.stream().anyMatch(s -> s.beatmapId().equals("100") && s.source().equals("top,recent")));
            assertTrue(loaded.stream().anyMatch(s -> s.beatmapId().equals("200") && s.source().equals("recent")));
        }
    }

    @Test
    void fetchPaginatedRequestsRemainderAndStopsOnShortPage() {
        List<Map<String, String>> seenParams = new ArrayList<>();
        OsuApiClient api = fakeApi(false, (_, params) -> {
            seenParams.add(params);
            int limit = Integer.parseInt(params.get("limit")), offset = Integer.parseInt(params.get("offset"));
            int count = offset == 0 ? limit : Math.min(limit, 25);
            return json(IntStream.range(0, count).mapToObj(i -> "{\"id\":" + (offset + i) + "}").collect(Collectors.joining(",", "[", "]")));
        });

        assertEquals(125, ScoreCollector.fetchPaginated(api, "/users/1/scores/best", 150).size());
        assertEquals(2, seenParams.size());
        assertEquals("100", seenParams.get(0).get("limit"));
        assertEquals("50", seenParams.get(1).get("limit"));
        assertEquals("100", seenParams.get(1).get("offset"));
    }

    @Test
    void osuApiClientRetries5xxHonorsRetryAfterHandles404And401() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        AtomicReference<String> authHeader = new AtomicReference<>();
        int[] statuses = {500, 429, 200};

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/retry", ex -> {
            int st = statuses[Math.min(calls.getAndIncrement(), statuses.length - 1)];
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            if (st == 429) {
                ex.getResponseHeaders().add("Retry-After", "3.5");
            }
            respondJson(ex, st, st == 200 ? "{\"ok\":true}" : "{\"error\":\"retry\"}");
        });
        server.createContext("/api/v2/notfound", ex -> respondJson(ex, 404, "{}"));
        server.createContext("/api/v2/unauth", ex -> respondJson(ex, 401, "{}"));
        server.createContext("/api/v2/always500", ex -> respondJson(ex, 500, "{}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v2";
            List<Double> sleeps = new ArrayList<>();
            OsuApiClient client = new OsuApiClient("my-token", false, new RateLimiter(100, 0.0, 0.0), base, sleeps::add);

            assertTrue(client.get("/retry", Map.of()).get("ok").asBoolean());
            assertEquals("Bearer my-token", authHeader.get());
            assertEquals(3, calls.get());
            assertEquals(2, sleeps.size());
            assertEquals(3.5, sleeps.get(1), 1e-9);

            assertThrows(OsuApiClient.OsuApiNotFoundException.class, () -> client.get("/notfound", Map.of()));
            assertThrows(IllegalStateException.class, () -> client.get("/unauth", Map.of()));
            assertThrows(OsuApiClient.OsuApiException.class, () -> client.get("/always500", Map.of()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rateLimiterAllowsBurstThenPacesUnder60ReqPerMinute() {
        double[] now = {100.0};
        List<Double> sleeps = new ArrayList<>();
        RateLimiter limiter = new RateLimiter(
                RateLimiter.REQUEST_BURST, 60.0 / (RateLimiter.REQUESTS_PER_MINUTE - RateLimiter.REQUEST_BURST),
                2.0,
                () -> now[0],
                s -> { sleeps.add(s); now[0] += s; }
        );

        for (int i = 0; i < 4; i++) {
            limiter.acquire();
        }
        assertTrue(sleeps.isEmpty());
        double start = now[0];
        for (int i = 0; i < 56; i++) {
            limiter.acquire();
        }
        assertTrue(now[0] - start >= 59.999);
    }

    @Test
    void scoreCollectorRemembersRecentRefreshAndDoesNotRememberNotFound() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(100, 5.0, 180.0);
            ScoreCollector collector = new ScoreCollector(db.scores, db.loadTable());
            OsuApiClient api = fakeApi(false, (endpoint, _) -> {
                if (endpoint.contains("/999/")) {
                    throw new OsuApiClient.OsuApiNotFoundException("404");
                }
                return json("[]");
            });

            assertFalse(collector.scoresRefreshedRecently(42L));
            collector.updatePlayerScores(api, 42L);
            assertTrue(collector.scoresRefreshedRecently(42L));
            assertThrows(ScoreCollector.PlayerNotFoundException.class, () -> collector.updatePlayerScores(api, 999L));
            assertFalse(collector.scoresRefreshedRecently(999L));
        }
    }
}
