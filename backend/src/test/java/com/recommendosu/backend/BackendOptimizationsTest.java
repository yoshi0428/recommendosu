package com.recommendosu.backend;

import com.recommendosu.backend.bot.BotController;
import com.recommendosu.backend.bot.DiscordLinkRepository;
import com.recommendosu.backend.bot.DiscordPresetRepository;
import com.recommendosu.backend.catalog.BeatmapSearchIndex;
import com.recommendosu.backend.catalog.IntIntMap;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.catalog.VariantTableScaler;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.player.ScoreCollector;
import com.recommendosu.backend.recommend.ClassifierInfluence;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.recommend.ResultCache;
import com.recommendosu.backend.recommend.VariantRanking;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationConfig;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Targeted unit tests for all 6 backend memory & performance optimizations:
 * {@link IntIntMap}, sparse {@code pp_flashlight}, {@code .jcache} v6 streaming,
 * contiguous/variable/interleaved row layouts, flat {@link BeatmapSearchIndex},
 * {@link ResultCache} byte-budget LRU + 4 B/row cached search, compact {@link ContentSimilarity.SeedAttribution},
 * {@link BotController} limit capping, and {@link RecommenderService} I/O outside the compute semaphore.
 */
class BackendOptimizationsTest {

    @TempDir Path tempDir;

    // ── #1: IntIntMap ──────────────────────────────────────────────────────────

    @Test
    void intIntMapSupportsPutOverwriteRehashCollisionsAndValidation() {
        IntIntMap map = new IntIntMap(4);
        assertEquals(0, map.size());
        assertEquals(-1, map.getOrDefault(10, -1));
        assertEquals(-1, map.getOrDefault(-5, -1));
        assertFalse(map.containsKey(10));

        assertThrows(IllegalArgumentException.class, () -> map.put(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> map.put(1, -1));

        // Insert enough entries to trigger multiple rehashes and linear-probing collisions.
        int count = 500;
        for (int i = 0; i < count; i++) {
            int key = i * 37 + 1;
            map.put(key, i);
        }
        assertEquals(count, map.size());
        for (int i = 0; i < count; i++) {
            int key = i * 37 + 1;
            assertTrue(map.containsKey(key));
            assertEquals(i, map.getOrDefault(key, -1));
        }

        // Overwrite existing key does not grow size.
        map.put(1, 9999);
        assertEquals(count, map.size());
        assertEquals(9999, map.getOrDefault(1, -1));
        assertEquals(-1, map.getOrDefault(999_999_999, -1));
    }

    // ── #1 & #6: Sparse ppFlashlight, .jcache v6, uniform/variable layouts ────

    @Test
    void sparsePpFlashlightAndUniformLayoutRoundTripThroughJcacheV5AndScaler() throws Exception {
        Path dbPath = tempDir.resolve("fl_sparse.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = c.createStatement()) {
            createCatalogSchema(st);
            // Include ASCII, 2-byte UTF-8 (é), 3-byte UTF-8 (★/日本語), and 4-byte UTF-8 surrogate pair (🔥)
            st.executeUpdate("INSERT INTO beatmaps VALUES ('100', '10', 'Café ★ 日本語 🔥', 'Shared Artist', 'Shared Mapper', 'Insane', 20230501)");
            st.executeUpdate("INSERT INTO beatmaps VALUES ('200', '20', 'Second Map', 'Shared Artist', 'Shared Mapper', 'Insane', 20240615)");

            // Uniform 4 variants per beatmap: NM/HD have NULL pp_flashlight, FL/HDFL vary per beatmap
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (1, '100', '10', 'NM', 2023, 'ranked', 5, 4, 8, 9, 5.0, 600, 180, 120, 400, 200, 90, 70, 40, NULL)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (2, '100', '10', 'HD', 2023, 'ranked', 5, 4, 8, 9, 5.2, 600, 180, 120, 400, 220, 100, 75, 45, NULL)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (3, '100', '10', 'FL', 2023, 'ranked', 5, 4, 8, 9, 5.8, 600, 180, 120, 400, 350, 120, 80, 50, 145.5)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (4, '100', '10', 'HDFL', 2023, 'ranked', 5, 4, 8, 9, 6.0, 600, 180, 120, 400, 390, 130, 85, 55, 195.25)");

            st.executeUpdate("INSERT INTO beatmap_variants VALUES (5, '200', '20', 'NM', 2024, 'ranked', 5, 4, 8, 9, 6.0, 800, 200, 140, 500, 300, 140, 100, 60, NULL)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (6, '200', '20', 'HD', 2024, 'ranked', 5, 4, 8, 9, 6.2, 800, 200, 140, 500, 320, 150, 105, 65, NULL)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (7, '200', '20', 'FL', 2024, 'ranked', 5, 4, 8, 9, 6.8, 800, 200, 140, 500, 480, 160, 110, 70, 280.75)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (8, '200', '20', 'HDFL', 2024, 'ranked', 5, 4, 8, 9, 7.0, 800, 200, 140, 500, 520, 170, 115, 75, 340.5)");
        }

        VariantTable cold = VariantTable.loadCached(dbPath, true);
        assertFalse(cold.loadedFromCache);
        assertEquals(4, cold.uniformStride);
        assertEquals(0, cold.beatmapCodeOf(100));
        assertEquals(1, cold.beatmapCodeOf(200));
        assertEquals(-1, cold.beatmapCodeOf(999));

        VariantTable warm = VariantTable.loadCached(dbPath, true);
        assertTrue(warm.loadedFromCache);
        assertEquals(4, warm.uniformStride);
        assertEquals("Café ★ 日本語 🔥", warm.title(0));
        assertEquals("Shared Artist", warm.artist(0));
        assertEquals("Shared Artist", warm.artist(1));
        assertTrue(Float.isNaN(warm.ppFlashlightAt(0)));
        assertTrue(Float.isNaN(warm.ppFlashlightAt(1)));
        assertEquals(145.5f, warm.ppFlashlightAt(2), 1e-5f);
        assertEquals(195.25f, warm.ppFlashlightAt(3), 1e-5f);
        assertEquals(280.75f, warm.ppFlashlightAt(6), 1e-5f);
        assertEquals(340.5f, warm.ppFlashlightAt(7), 1e-5f);

        // Scale sparse FL table and verify values propagate cleanly
        VariantTable scaled = VariantTableScaler.scale(warm, 2, null);
        assertEquals(warm.rowCount * 2, scaled.rowCount);
        assertEquals(4, scaled.uniformStride);
        assertTrue(Float.isNaN(scaled.ppFlashlightAt(8)));
        assertEquals(145.5f, scaled.ppFlashlightAt(10), 1e-5f);
        assertEquals(340.5f, scaled.ppFlashlightAt(15), 1e-5f);
    }

    @Test
    void variableStrideContiguousAndEmptySetIdsRoundTripThroughJcacheV5() throws Exception {
        Path dbPath = tempDir.resolve("var_stride.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = c.createStatement()) {
            createCatalogSchema(st);
            st.executeUpdate("INSERT INTO beatmaps VALUES ('100', '10', 'Freedom Dive', 'xi', 'Nakagawa-Kanon', 'Four Dimensions', 20220101)");
            st.executeUpdate("INSERT INTO beatmaps VALUES ('200', '', 'Ascension to Heaven', 'xi', 'Shiirn', 'Final Moment', 20220101)");
            // Beatmap 0 has 2 variants, Beatmap 1 has 1 variant -> contiguous with bmRowOffsets (uniformStride == 0)
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (1, '100', '10', 'NM', 2022, 'ranked', 5, 4, 8, 9, 5.0, 500, 180, 120, 400, 200, 90, 70, 40, 0)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (2, '100', '10', 'HD', 2022, 'ranked', 5, 4, 8, 9, 5.2, 500, 180, 120, 400, 220, 95, 75, 45, 0)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (3, '200', '', 'NM', 2022, 'ranked', 5, 4, 8, 9, 5.5, 500, 180, 120, 400, 250, 110, 80, 50, 0)");
        }

        VariantTable cold = VariantTable.loadCached(dbPath, true);
        assertEquals(0, cold.uniformStride);
        assertEquals(0, cold.bmRowStart(0));
        assertEquals(2, cold.bmRowEnd(0));
        assertEquals(2, cold.bmRowStart(1));
        assertEquals(3, cold.bmRowEnd(1));
        assertEquals(0, cold.beatmapCodeOf("100"));
        assertEquals("100", cold.beatmapId(0));
        assertEquals("10", cold.beatmapsetId(0));
        assertEquals("", cold.beatmapsetId(1));

        VariantTable warm = VariantTable.loadCached(dbPath, true);
        assertTrue(warm.loadedFromCache);
        assertEquals(0, warm.uniformStride);
        assertEquals(0, warm.beatmapCodeOf("100"));
        assertEquals(1, warm.beatmapCodeOf("200"));
        assertEquals("", warm.beatmapsetId(1));
        assertEquals(1, warm.findVariantRow(0, "HD"));
        assertEquals(2, warm.findVariantRow(1, "HD")); // falls back to NM
        // Verify cached BeatmapSearchIndex round-trip produces identical fuzzy match masks
        for (String q : List.of("xi", "fre", "freedm", "freedomdive", "ascensoin", "dimen", "nomatchxyz")) {
            assertArrayEquals(cold.searchIndex().matchMask(q), warm.searchIndex().matchMask(q), "Mismatch for: " + q);
        }
    }

    @Test
    void interleavedInsertsLoadContiguouslyAndNormalizedSchemaWorks() throws Exception {
        Path dbPath = tempDir.resolve("interleaved.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = c.createStatement()) {
            createCatalogSchema(st);
            st.executeUpdate("INSERT INTO beatmaps VALUES ('1', '10', 'Seed Map', 'Art', 'Map', 'Diff', 20210101)");
            st.executeUpdate("INSERT INTO beatmaps VALUES ('2', '20', 'Candidate Map', 'Art', 'Map', 'Diff', 20210101)");
            // Interleaved insertion order -> loader ORDER BY guarantees strictly contiguous beatmaps
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (1, '1', '10', 'NM', 2021, 'ranked', 5, 4, 8, 9, 5.0, 500, 180, 120, 400, 200, 90, 70, 40, 0)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (2, '2', '20', 'NM', 2021, 'ranked', 5, 4, 8, 9, 5.1, 500, 182, 120, 400, 210, 95, 72, 42, 0)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (3, '1', '10', 'HD', 2021, 'ranked', 5, 4, 8, 9, 5.2, 500, 180, 120, 400, 220, 100, 75, 45, 0)");
            st.executeUpdate("INSERT INTO beatmap_variants VALUES (4, '2', '20', 'HD', 2021, 'ranked', 5, 4, 8, 9, 5.3, 500, 182, 120, 400, 230, 105, 77, 47, 0)");
        }

        VariantTable table = VariantTable.loadCached(dbPath, true);
        assertEquals(2, table.uniformStride);
        assertEquals(1, table.findVariantRow(0, "HD"));
        assertEquals(3, table.findVariantRow(1, "HD"));
        assertEquals(0, table.findVariantRow(0, "DT")); // absent mod falls back to NM

        VariantTable warm = VariantTable.loadCached(dbPath, true);
        assertTrue(warm.loadedFromCache);
        assertEquals(2, warm.uniformStride);

        try (TestCatalogBuilder appDb = new TestCatalogBuilder(tempDir.resolve("app_interleaved"))) {
            appDb.addScore(100L, 1, "HD", "top", 250.0);
            RecommenderService svc = RecommenderService.offline(warm, appDb.scores, appDb.playedBeatmaps);
            RecommendationSettings s = new RecommendationSettings();
            s.playerId = 100L;
            s.minStars = 0.0;
            VariantTable.VariantRows rows = svc.recommendPlayerFromStoredScores(s, null);
            assertEquals(2, rows.size());
            assertTrue(rows.slice(0, 5).stream().allMatch(r -> "2".equals(r.beatmapId())));

            RecommendationSettings seedSettings = new RecommendationSettings();
            seedSettings.seedBeatmapId = "1";
            seedSettings.seedMods = "HD";
            VariantTable.VariantRows seedRows = svc.recommendPlayerFromStoredScores(seedSettings, null);
            assertEquals(1, seedRows.size());
            assertEquals("2", seedRows.slice(0, 1).getFirst().beatmapId());
        }

        // Normalized schema (9-column beatmap_variants + base stats on beatmaps), with and without last_updated_date
        for (boolean withDate : new boolean[]{true, false}) {
            Path normDb = tempDir.resolve("normalized_" + withDate + ".db");
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + normDb);
                 Statement st = c.createStatement()) {
                String dateCol = withDate ? ", last_updated_date INTEGER NOT NULL DEFAULT 0" : "";
                st.executeUpdate("CREATE TABLE beatmaps (beatmap_id TEXT PRIMARY KEY, beatmapset_id TEXT, title TEXT NOT NULL, artist TEXT NOT NULL, creator TEXT NOT NULL, version TEXT NOT NULL, status TEXT NOT NULL, year INTEGER NOT NULL DEFAULT 0, max_combo INTEGER, object_count INTEGER NOT NULL, hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL, bpm REAL, length_seconds REAL NOT NULL" + dateCol + ")");
                st.executeUpdate("CREATE TABLE beatmap_variants (variant_id INTEGER PRIMARY KEY AUTOINCREMENT, beatmap_id TEXT NOT NULL, mods TEXT NOT NULL, star_rating REAL NOT NULL, pp REAL, pp_aim REAL, pp_speed REAL, pp_acc REAL, pp_flashlight REAL, UNIQUE (beatmap_id, mods))");
                st.executeUpdate("CREATE TABLE variant_predictions (variant_id INTEGER PRIMARY KEY, nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL)");

                String dateVal = withDate ? ", 20240510" : "";
                st.executeUpdate("INSERT INTO beatmaps VALUES ('10', '100', 'Norm Song', 'Norm Art', 'Mapper', 'Insane', 'ranked', 2024, 650, 420, 5.0, 4.0, 8.0, 9.0, 190.0, 130.0" + dateVal + ")");
                st.executeUpdate("INSERT INTO beatmaps VALUES ('999', '999', 'Unused', 'Art', 'Map', 'Diff', 'ranked', 2024, NULL, 100, 5.0, 4.0, 8.0, 9.0, 180.0, 60.0" + dateVal + ")");
                st.executeUpdate("INSERT INTO beatmap_variants VALUES (1, '10', 'NM', 5.4, 240.0, 110.0, 80.0, 50.0, NULL)");
                st.executeUpdate("INSERT INTO beatmap_variants VALUES (2, '10', 'DT', 7.2, 510.0, 230.0, 180.0, 100.0, NULL)");
                st.executeUpdate("INSERT INTO beatmap_variants VALUES (3, '20', 'NM', 4.0, 120.0, 60.0, 40.0, 20.0, NULL)"); // orphan without beatmaps row
            }
            VariantTable normCold = VariantTable.loadCached(normDb, true);
            assertEquals(3, normCold.rowCount);
            assertEquals(2, normCold.beatmapCount);
            int bm10 = normCold.beatmapCodeOf("10");
            assertEquals("Norm Song", normCold.title(bm10));
            assertEquals(650, normCold.maxCombo[bm10]);
            assertEquals(withDate ? 20240510 : 0, normCold.lastUpdatedDate[bm10]);
            assertEquals(285.0f, normCold.bpmAt(normCold.findVariantRow(bm10, "DT")), 1e-4f);
            VariantTable normWarm = VariantTable.loadCached(normDb, true);
            assertTrue(normWarm.loadedFromCache);
            assertEquals(normCold.title(bm10), normWarm.title(bm10));
        }
    }

    // ── #2: ResultCache LRU Byte Budget & 4 B/Row CachedSearch ────────────────

    @Test
    void resultCacheEnforcesGlobalByteBudgetLruAndCompactSearchSlicing() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap("1", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Freedom Dive", 120.0);
            db.addBeatmap("2", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Freedom Fighter", 120.0);
            db.addBeatmap("3", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), null, "Raise My Sword", 120.0);
            VariantTable table = db.loadTable();

            float[] sc = {0.9f, 0.8f, 0.7f};
            VariantTable.VariantRows vr = new VariantTable.VariantRows(table, new int[]{0, 1, 2}, sc, sc, sc, sc, sc);
            long singleEntryBytes = vr.estimatedBytes(); // 3 * 24 + 128 = 200 bytes

            AtomicLong clock = new AtomicLong(1_000_000_000L);
            // Budget allows exactly 2 entries (400 bytes), evicting LRU when a 3rd arrives
            ResultCache cache = ResultCache.withClockAndMaxBytes(ResultCache.RESULT_TTL_NANOS, singleEntryBytes * 2 + 30, clock::get);

            cache.store("r1", "u1", vr);
            cache.store("r2", "u2", vr);
            assertEquals(2, cache.size());
            assertEquals(singleEntryBytes * 2, cache.estimatedBytes());

            // Access r1 to make r2 the least recently used
            assertNotNull(cache.getPage("r1", "u1", null, 0, 10));

            // Store r3 -> r2 (LRU) must be evicted while r1 and r3 remain
            cache.store("r3", "u3", vr);
            assertEquals(2, cache.size());
            assertNull(cache.getPage("r2", "u2", null, 0, 10));
            assertNotNull(cache.getPage("r1", "u1", null, 0, 10));
            assertNotNull(cache.getPage("r3", "u3", null, 0, 10));

            // Compact CachedSearch slicing + pagination + byte accounting triggers eviction of older entry when tight
            ResultCache.PageResult searchPage1 = cache.getPage("r3", "u3", "freedom", 0, 1);
            assertNotNull(searchPage1);
            assertEquals(2, searchPage1.totalCount());
            assertEquals(List.of(0), searchPage1.positions());
            assertEquals("1", searchPage1.recommendations().getFirst().beatmapId());

            // 2nd page hits cached positions array without recomputing search
            ResultCache.PageResult searchPage2 = cache.getPage("r3", "u3", "freedom", 1, 1);
            assertNotNull(searchPage2);
            assertEquals(List.of(1), searchPage2.positions());
            assertEquals("2", searchPage2.recommendations().getFirst().beatmapId());

            // Past-end slice returns empty recommendations & positions
            ResultCache.PageResult pastEnd = cache.getPage("r3", "u3", "freedom", 5, 10);
            assertNotNull(pastEnd);
            assertTrue(pastEnd.recommendations().isEmpty());
            assertTrue(pastEnd.positions().isEmpty());

            // Re-storing same recommendationId updates byte count without leaking
            cache.store("r3", "u3", vr);
            assertEquals(singleEntryBytes, cache.estimatedBytes());
            assertTrue(vr.sliceAtPositions(null, 0, 5).isEmpty());
            assertTrue(vr.sliceAtPositions(new int[]{0}, 0, 0).isEmpty());
        }
    }

    // ── #2: Compact SeedAttribution (single-seed null, short[], int[] fallback) ─

    @Test
    void seedAttributionSupportsZeroByteSingleSeedAndShortArray() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            ContentSimilarity.SeedAttribution single = ContentSimilarity.buildSingleSeedAttribution(table, 0, "HDDT");
            assertEquals(table.beatmapId(0), single.forBeatmapCode(0).beatmapId());
            assertEquals(table.beatmapId(0), single.forBeatmapCode(table.beatmapCount - 1).beatmapId());
            assertNull(single.forBeatmapCode(-1));
            assertNull(single.forBeatmapCode(table.beatmapCount));
            assertTrue(single.estimatedBytes() < 300L, "Single-seed attribution must not allocate per-beatmap array");
            assertEquals(1, single.seeds().length);

            ContentSimilarity.MatchedPlay seed = new ContentSimilarity.MatchedPlay("99", null, "T", "A", "V", "NM", "TOP_PLAY");
            ContentSimilarity.SeedAttribution compact = new ContentSimilarity.SeedAttribution(new short[]{0, -1}, new ContentSimilarity.MatchedPlay[]{seed});
            assertEquals(seed, compact.forBeatmapCode(0));
            assertNull(compact.forBeatmapCode(1));
            assertTrue(compact.estimatedBytes() >= 4L);
        }
    }

    // ── #2: BotController Result Limit Cap ─────────────────────────────────────

    @Test
    void botControllerCapsLargeResultLimitAndPreservesSmallerExplicitLimit() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable catalog = db.loadTable();
            RecommenderService recService = mock(RecommenderService.class);
            when(recService.recommendForBot(any(), anyBoolean(), anyBoolean()))
                    .thenReturn(VariantTable.VariantRows.empty(catalog));

            RecommendOsuProperties props = new RecommendOsuProperties(
                    db.catalogPath.toString(), tempDir.resolve("app.db").toString(), "",
                    "", "", "", false, "key", "false", "false", "false", false);
            BotController ctrl = new BotController(
                    catalog, mock(DiscordLinkRepository.class), mock(DiscordPresetRepository.class),
                    null, mock(OsuApiClientFactory.class), recService, new ResultCache(), props);

            RecommendationSettings defaultLimit = new RecommendationSettings();
            defaultLimit.playerId = 100L;
            ctrl.recommend(defaultLimit, "555", false);

            RecommendationSettings smallLimit = new RecommendationSettings();
            smallLimit.playerId = 100L;
            smallLimit.limit = 50;
            ctrl.recommend(smallLimit, "555", false);

            ArgumentCaptor<RecommendationSettings> captor = ArgumentCaptor.forClass(RecommendationSettings.class);
            verify(recService, times(2)).recommendForBot(captor.capture(), eq(false), eq(false));
            assertEquals(BotController.MAX_BOT_RESULT_LIMIT, captor.getAllValues().get(0).limit);
            assertEquals(50, captor.getAllValues().get(1).limit);
        }
    }

    // ── #6: Osu! API I/O Runs Outside Compute Semaphore ────────────────────────

    @Test
    void recommenderServiceRunsScoreRefreshOutsideComputeSemaphore() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable catalog = db.loadTable();

            CountDownLatch refreshEntered = new CountDownLatch(1);
            CountDownLatch releaseRefresh = new CountDownLatch(1);

            ScoreCollector mockCollector = mock(ScoreCollector.class);
            OsuOAuthService mockOAuth = mock(OsuOAuthService.class);
            OsuApiClientFactory mockFactory = mock(OsuApiClientFactory.class);
            OsuApiClient mockApi = mock(OsuApiClient.class);
            when(mockFactory.forApplication()).thenReturn(mockApi);
            when(mockCollector.scoresRefreshedRecently(999L)).thenReturn(false);
            doAnswer(_ -> {
                refreshEntered.countDown();
                assertTrue(releaseRefresh.await(5, TimeUnit.SECONDS));
                return null;
            }).when(mockCollector).updatePlayerScores(mockApi, 999L);

            // Only 1 compute permit! If thread 1 held the semaphore during refreshScoresIfStale, thread 2 would deadlock.
            RecommenderService service = new RecommenderService(
                    catalog, db.scores, db.playedBeatmaps, null,
                    mockCollector, mockOAuth, mockFactory, null, 1);

            try (ExecutorService exec = Executors.newFixedThreadPool(2)) {
                RecommendationSettings slowReq = new RecommendationSettings();
                slowReq.playerId = 999L;
                Future<VariantTable.VariantRows> slowFuture = exec.submit(
                        () -> service.recommendPlayer(slowReq, null, null, true, null, false));

                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS), "Slow thread should enter osu! API refresh");

                // While thread 1 is blocked in osu! API I/O, thread 2 must acquire the sole compute permit immediately!
                RecommendationSettings fastReq = new RecommendationSettings();
                fastReq.playerId = TestCatalogBuilder.PLAYER_ID;
                fastReq.minStars = 0.0;
                Future<VariantTable.VariantRows> fastFuture = exec.submit(
                        () -> service.recommendPlayer(fastReq, null, null, false, null, false));

                VariantTable.VariantRows fastRows = fastFuture.get(5, TimeUnit.SECONDS);
                assertTrue(fastRows.size() > 0);

                releaseRefresh.countDown();
                assertNotNull(slowFuture.get(5, TimeUnit.SECONDS));
            }
        }
    }

    // ── #2 & #3: Secondary Tie-Breaking & Inline Classifier Equivalence ────────

    @Test
    void variantRankingSecondaryTieBreakingCoversAllSortKeyKindsAndClassifierEquivalence() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), new double[]{0.1, 0.8, 0.05, 0.03, 0.02}, "Map 10", 120.0);
            db.addBeatmap("11", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, List.of("NM"), new double[]{0.8, 0.1, 0.05, 0.03, 0.02}, "Map 11", 120.0);
            VariantTable table = db.loadTable();

            Map<String, Double> catPrefs = Map.of("NM1", 0.9, "NM2", 0.1, "NM3", 0.0, "NM4", 0.0, "NM5", 0.0);
            ClassifierInfluence.PreparedPreferences prepared = ClassifierInfluence.PreparedPreferences.prepare(catPrefs);
            assertTrue(prepared.isActive());

            // Force primary tie on star_rating (both 5.0), break by classifier_score -> beatmap 11 wins!
            double[] sim = {0.8, 0.8};
            RecommendationSettings s = new RecommendationSettings();
            s.recommendationConfig = new RecommendationConfig(
                    Map.of("content", 0.5, "mod_preference", 0.05, "difficulty", 0.25, "classifier", 0.20),
                    List.of("star_rating", "classifier_score", "difficulty_score", "content_similarity", "mod_preference", "final_score"));
            List<Recommendation> recs = VariantRanking.rankVariants(table, sim, Map.of("NM", 1.0), Map.of(), catPrefs, s, null).slice(0, 2);
            assertEquals(List.of("11", "10"), recs.stream().map(Recommendation::beatmapId).toList());
            assertEquals(prepared.scoreBeatmap(table, table.beatmapCodeOf("11")), recs.getFirst().classifierScore(), 1e-6);
        }
    }

    @Test
    void lazyVariantRowsAndLargeTiedRunSecondarySortMatchEagerResults() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            int count = 40; // > 32 to cover boxed fallback in sortTiedOrder and lazy VariantRows
            for (int i = 0; i < count; i++) {
                db.addBeatmap(String.valueOf(i + 1), 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                        List.of("NM", "HD"), null, "Tied Map " + i, 120.0);
            }
            VariantTable table = db.loadTable();

            // Single-variant seed mode produces tiny scorer estimatedBytes -> triggers lazy VariantRows path
            RecommendationSettings s = new RecommendationSettings();
            s.seedBeatmapId = "1";
            s.seedMods = "NM";
            s.minStars = 0.0;
            s.recommendationConfig = new RecommendationConfig(
                    Map.of("content", 0.5, "mod_preference", 0.05, "difficulty", 0.25, "classifier", 0.20),
                    List.of("star_rating", "content_similarity", "mod_preference"));
            ContentSimilarity.SingleVariantScorer scorer = new ContentSimilarity.SingleVariantScorer(table, 0, Set.of("1"), null);
            VariantTable.VariantRows lazy = VariantRanking.rankVariantsForSeed(
                    table, scorer, Map.of("NM", 1.0, "HD", 0.5), Map.of(), Map.of(), s, null);

            assertEquals((count - 1) * 2, lazy.size());
            assertTrue(lazy.estimatedBytes() < lazy.size() * 24L);
            List<Recommendation> page = lazy.slice(0, 5);
            assertEquals(5, page.size());
            assertEquals(page.get(1), lazy.sliceAtPositions(new int[]{1}, 0, 1).getFirst());

            ContentSimilarity.SeedAttribution attr = ContentSimilarity.buildSingleSeedAttribution(table, 0, "NM");
            VariantTable.VariantRows withAttr = lazy.withAttribution(attr);
            assertEquals("1", String.valueOf(withAttr.slice(0, 1).getFirst().matchedBeatmapId()));
            assertEquals(count - 1, withAttr.deduplicateByBeatmap().size());
            assertEquals(2, withAttr.select(new int[]{0, 2}).size());
        }
    }

    private static void createCatalogSchema(Statement st) throws Exception {
        st.executeUpdate("CREATE TABLE beatmaps (beatmap_id TEXT PRIMARY KEY, beatmapset_id TEXT, title TEXT NOT NULL, artist TEXT NOT NULL, creator TEXT NOT NULL, version TEXT NOT NULL, last_updated_date INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate("CREATE TABLE beatmap_variants (variant_id INTEGER PRIMARY KEY AUTOINCREMENT, beatmap_id TEXT NOT NULL, beatmapset_id TEXT, mods TEXT NOT NULL, year INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL, star_rating REAL NOT NULL, max_combo INTEGER, bpm REAL, length_seconds REAL NOT NULL, object_count INTEGER NOT NULL, pp REAL, pp_aim REAL, pp_speed REAL, pp_acc REAL, pp_flashlight REAL, UNIQUE (beatmap_id, mods))");
        st.executeUpdate("CREATE TABLE variant_predictions (variant_id INTEGER PRIMARY KEY, nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL)");
    }
}
