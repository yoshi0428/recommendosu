package com.recommendosu.backend;

import com.recommendosu.backend.feedback.FeedbackService;
import com.recommendosu.backend.player.PlayedMapsSyncWorker;
import com.recommendosu.backend.player.ScoreCollector;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.RateLimiter;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.shared.dto.FeedbackEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.recommendosu.backend.TestCatalogBuilder.fakeApi;
import static com.recommendosu.backend.TestCatalogBuilder.json;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackAndPlayedMapsTest {

    @TempDir Path tempDir;

    @Test
    void feedbackLogPlayWindowFailedPlayAndCheckPlays() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            OsuApiClient api = fakeApi(true, (_, params) -> {
                if (!"0".equals(params.getOrDefault("offset", "0"))) {
                    return json("[]");
                }
                String created = Instant.now().minus(1, ChronoUnit.HOURS).toString();
                return json("""
                        [{"id":9001,"user_id":100,"beatmap":{"id":10,"status":"ranked"},"score":12345,
                          "max_combo":100,"accuracy":0.85,"pp":null,"rank":"F","mods":["HD"],"created_at":"%s"}]"""
                        .formatted(created));
            });

            FeedbackService fb = new FeedbackService(db.feedback, table, new ScoreCollector(db.scores, table), () -> api);
            long variant10Nm = table.variantIds[table.nmRowByBeatmapCode[table.beatmapCodeById.get("10")]];

            FeedbackEvent missingVariant = new FeedbackEvent("open", "rec1", 999999L, 0, 100L, 0.8);
            FeedbackEvent bogusEvent = new FeedbackEvent("bogus", "rec1", variant10Nm, 0, 100L, 0.8);
            assertThrows(NoSuchElementException.class, () -> fb.logEvent(100L, missingVariant));
            assertThrows(IllegalArgumentException.class, () -> fb.logEvent(100L, bogusEvent));

            fb.logEvent(100L, new FeedbackEvent("open", "rec1", variant10Nm, 0, 100L, 0.85));
            Instant now = Instant.now();
            db.store.execute("UPDATE feedback_events SET created_at = ?", SqliteStore.toEpochSeconds(now.minus(21, ChronoUnit.HOURS)));
            fb.checkPlays(now);

            record Row(String beatmapId, Object playedAt, String rank, String mods, Object checkedAt) {}
            Row row = db.store.queryOneReadOnly(
                    "SELECT beatmap_id, played_at, played_rank, played_mods, checked_at FROM feedback_events",
                    rs -> new Row(rs.getString(1), rs.getObject(2), rs.getString(3), rs.getString(4), rs.getObject(5)))
                    .orElseThrow();
            assertEquals("10", row.beatmapId());
            assertNotNull(row.playedAt());
            assertEquals("F", row.rank());
            assertEquals("HD", row.mods());
            assertNotNull(row.checkedAt());
        }
    }

    @Test
    void feedbackFailedFetchDoesNotStopCheckPlays() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            OsuApiClient failingApi = fakeApi(true, (_, _) -> { throw new OsuApiClient.OsuApiException(502, "boom"); });
            FeedbackService fb = new FeedbackService(db.feedback, table, new ScoreCollector(db.scores, table), () -> failingApi);
            long variant10Nm = table.variantIds[table.nmRowByBeatmapCode[table.beatmapCodeById.get("10")]];
            fb.logEvent(100L, new FeedbackEvent("preview", "rec1", variant10Nm, 0, 100L, 0.8));

            Instant now = Instant.now();
            db.store.execute("UPDATE feedback_events SET created_at = ?", SqliteStore.toEpochSeconds(now.minus(21, ChronoUnit.HOURS)));
            assertDoesNotThrow(() -> fb.checkPlays(now));
        }
    }

    @Test
    void feedbackAcceptsDismissAndUndoEvents() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            FeedbackService fb = new FeedbackService(db.feedback, table, new ScoreCollector(db.scores, table), () -> null);
            long variant10Nm = table.variantIds[table.nmRowByBeatmapCode[table.beatmapCodeById.get("10")]];

            fb.logEvent(100L, new FeedbackEvent("dismiss", "rec1", variant10Nm, 0, 100L, 0.85));
            assertEquals(1, fb.countDismissed(100L));
            assertTrue(db.feedback.loadDismissedBeatmapIds(100L).contains("10"));

            // Persistent dismissal hides all mod variants of beatmap 10 on subsequent runs.
            var service = com.recommendosu.backend.recommend.RecommenderService.offline(table, db.scores, db.playedBeatmaps, db.feedback);
            var settings = new com.recommendosu.shared.dto.RecommendationSettings();
            settings.playerId = 100L;
            settings.excludeAlreadyPlayed = false;
            var rows = service.recommendPlayerFromStoredScores(settings, null);
            assertTrue(rows.slice(0, 100).stream().noneMatch(r -> "10".equals(r.beatmapId())));

            // Setting exclude_dismissed=false includes beatmap 10 again.
            settings.excludeDismissed = false;
            var allRows = service.recommendPlayerFromStoredScores(settings, null);
            assertTrue(allRows.slice(0, 100).stream().anyMatch(r -> "10".equals(r.beatmapId())));

            // Undo removes dismissal.
            fb.logEvent(100L, new FeedbackEvent("undo_dismiss", "rec1", variant10Nm, 0, 100L, 0.85));
            assertEquals(0, fb.countDismissed(100L));

            // Clear removes all dismissals.
            fb.logEvent(100L, new FeedbackEvent("dismiss", "rec1", variant10Nm, 0, 100L, 0.85));
            assertEquals(1, fb.countDismissed(100L));
            fb.clearDismissed(100L);
            assertEquals(0, fb.countDismissed(100L));

            int count = db.store.queryOneReadOnly("SELECT COUNT(*) FROM feedback_events", rs -> rs.getInt(1)).orElseThrow();
            assertEquals(3, count);
        }
    }

    @Test
    void playedMapsPaginationFiltersNonStandardReplacesRowsAndSkipsFresh() {
        SqliteStore store = new SqliteStore(tempDir.resolve("played.db"));
        store.initialize();
        PlayedBeatmapRepository playedRepo = new PlayedBeatmapRepository(store);

        AtomicInteger calls = new AtomicInteger(0);
        OsuApiClient api = fakeApi(true, (_, params) -> {
            calls.incrementAndGet();
            if (Integer.parseInt(params.getOrDefault("offset", "0")) == 0) {
                String items = IntStream.range(0, 100)
                        .mapToObj(i -> "{\"beatmap_id\":" + (1000 + i) + ",\"count\":" + (i + 1) + ",\"beatmap\":{\"mode\":\"" + (i == 99 ? "taiko" : "osu") + "\"}}")
                        .collect(Collectors.joining(",", "[", "]"));
                return json(items);
            }
            return json("[{\"beatmap_id\":2000,\"count\":5,\"beatmap\":{\"mode\":\"osu\"}}]");
        });

        PlayedMapsSyncWorker worker = new PlayedMapsSyncWorker(playedRepo, () -> api);
        assertEquals(new PlayedMapsSyncWorker.SyncOutcome.Synced(100), worker.syncPlayer(api, 42L));
        assertEquals(2, calls.get());
        assertEquals(new PlayedMapsSyncWorker.SyncOutcome.Skipped(), worker.syncPlayer(api, 42L));
        assertEquals(2, calls.get());

        Set<String> played = playedRepo.loadPlayedBeatmapIds(42L, List.of(new ScoreRepository.PlayerScore("9999", "", "top", 200.0, "2026-10-01T00:00:00Z", "S")));
        assertTrue(played.contains("1000") && played.contains("2000") && played.contains("9999"));
        assertFalse(played.contains("1099"));

        playedRepo.replacePlayedBeatmaps(42L, Map.of("old-map", 1), Instant.now().minus(2, ChronoUnit.DAYS));
        assertEquals(new PlayedMapsSyncWorker.SyncOutcome.Synced(100), worker.syncPlayer(api, 42L));
        Set<String> afterReplace = playedRepo.loadPlayedBeatmapIds(42L, List.of());
        assertFalse(afterReplace.contains("old-map"));
        assertTrue(afterReplace.contains("2000"));
    }

    @Test
    void playedMapsWorkerDeduplicatesSurvivesErrorsAndIgnoresBeforeStart() throws Exception {
        SqliteStore store = new SqliteStore(tempDir.resolve("worker.db"));
        store.initialize();
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(0);
        OsuApiClient api = fakeApi(true, (endpoint, _) -> {
            calls.incrementAndGet();
            if (endpoint.contains("/1/")) {
                throw new OsuApiClient.OsuApiNotFoundException("missing");
            }
            done.countDown();
            return json("[{\"beatmap_id\":500,\"count\":3,\"beatmap\":{\"mode\":\"osu\"}}]");
        });

        PlayedMapsSyncWorker worker = new PlayedMapsSyncWorker(new PlayedBeatmapRepository(store), () -> api);
        worker.requestSync(2L);
        assertEquals(0, calls.get());
        worker.start();
        try {
            worker.requestSync(1L);
            worker.requestSync(2L);
            worker.requestSync(2L);
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            worker.stop();
        }
    }

    @Test
    void rateLimiterBackgroundWaitsForFullBucketAndIdleForeground() {
        double[] now = {1000.0};
        List<Double> sleeps = new ArrayList<>();
        RateLimiter limiter = new RateLimiter(4, 1.0, 2.0, () -> now[0], s -> { sleeps.add(s); now[0] += s; });

        limiter.acquire();
        assertTrue(sleeps.isEmpty());
        limiter.acquireBackground();
        assertFalse(sleeps.isEmpty());
        assertTrue(now[0] >= 1002.0);
    }
}
