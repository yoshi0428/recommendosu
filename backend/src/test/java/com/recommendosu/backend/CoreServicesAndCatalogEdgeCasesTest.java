package com.recommendosu.backend;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.player.PlayedMapsSyncWorker;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.player.ScoreCollector;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CoreServicesAndCatalogEdgeCasesTest {

    // ── VariantTable, VariantRows & VariantTableCache ──────────────────────────

    @Test
    void variantTableFeaturesClassifyNoPredictionRowsMethodsAndCliCache(@TempDir Path tmp) throws Exception {
        Path dbPath;
        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            dbPath = db.catalogPath;
            db.addBeatmap("100", 5.5, 180.0, 9.0, 8.5, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.4, 0.2, 0.2, 0.1, 0.1}, "Map A", 120.0);
            db.addBeatmap("200", 6.0, 190.0, 9.2, 8.8, 4.0, "ranked", 2021,
                    List.of("NM"), new double[]{0.1, 0.5, 0.2, 0.1, Double.NaN}, "Map B", 130.0);
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
             Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE beatmap_variants SET max_combo = NULL WHERE beatmap_id = '200'");
        }

        // Build cache via CLI main (--db flag and positional arg)
        VariantTable.main(new String[]{"--db", dbPath.toString()});
        assertTrue(Files.isRegularFile(VariantTable.cachePathFor(dbPath)));
        VariantTable.main(new String[]{dbPath.toString()});

        VariantTable table = VariantTable.loadCached(dbPath, true);
        assertEquals(2, table.rowCount);

        // Exercise every featureAsDouble branch
        for (String col : List.of("star_rating", "bpm", "length_seconds", "object_count",
                "ar", "od", "circle_size", "hp_drain", "max_combo", "year",
                "pp", "pp_aim", "pp_speed", "pp_acc", "pp_flashlight")) {
            assertFalse(Double.isNaN(table.featureAsDouble(0, col)), "Expected finite value for " + col);
        }
        assertTrue(Double.isNaN(table.featureAsDouble(1, "max_combo")));
        assertTrue(Double.isNaN(table.featureAsDouble(0, "unknown_column")));

        // classifyBeatmap throws NoPredictionException when NM prediction is incomplete
        assertThrows(VariantTable.NoPredictionException.class, () -> table.classifyBeatmap("200"));
        assertNull(table.classifyBeatmap("999999"));

        // materialize with MatchedPlay (numeric, non-numeric, blank beatmapId)
        Recommendation m1 = table.materialize(0, 0.9, 1.0, 0.8, 0.7, 0.85,
                new ContentSimilarity.MatchedPlay("100", "s1", "T", "A", "V", "NM", "top"));
        assertEquals(100, m1.matchedBeatmapId());
        Recommendation m2 = table.materialize(0, 0.9, 1.0, 0.8, 0.7, 0.85,
                new ContentSimilarity.MatchedPlay("not-a-num", "s1", "T", "A", "V", "NM", "top"));
        assertNull(m2.matchedBeatmapId());
        Recommendation m3 = table.materialize(0, 0.9, 1.0, 0.8, 0.7, 0.85,
                new ContentSimilarity.MatchedPlay("", "s1", "T", "A", "V", "NM", "top"));
        assertNull(m3.matchedBeatmapId());

        // VariantRows: slice bounds, select, equals, hashCode, toString
        VariantTable.VariantRows rA = new VariantTable.VariantRows(
                table, new int[]{0, 1},
                new float[]{0.9f, 0.8f}, new float[]{1.0f, 1.0f}, new float[]{0.8f, 0.7f},
                new float[]{0.6f, 0.5f}, new float[]{0.85f, 0.75f});
        VariantTable.VariantRows rB = new VariantTable.VariantRows(
                table, new int[]{0, 1},
                new float[]{0.9f, 0.8f}, new float[]{1.0f, 1.0f}, new float[]{0.8f, 0.7f},
                new float[]{0.6f, 0.5f}, new float[]{0.85f, 0.75f});
        assertEquals(rA, rB);
        assertEquals(rA.hashCode(), rB.hashCode());
        assertNotEquals(new Object(), rA);
        assertTrue(rA.toString().contains("size=2"));
        assertTrue(rA.slice(10, 5).isEmpty());
        assertTrue(rA.slice(0, 0).isEmpty());
        VariantTable.VariantRows sub = rA.select(new int[]{1});
        assertEquals(1, sub.size());
        assertNotEquals(rA, sub);
    }

    @Test
    void variantTableCacheRecoversFromTruncatedOversizedAndCorruptFiles(@TempDir Path tmp) throws Exception {
        Path dbPath;
        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            dbPath = db.catalogPath;
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Title", 120.0);
        }
        Path cachePath = VariantTable.cachePathFor(dbPath);

        // 1. Truncated cache (< HEADER_BYTES) -> falls back to SQLite and rewrites cache
        Files.write(cachePath, new byte[]{1, 2, 3});
        assertEquals(1, VariantTable.loadCached(dbPath, true).rowCount);

        // 2. Size mismatch (append extra trailing byte to valid cache) -> falls back to SQLite
        Files.write(cachePath, new byte[]{42}, StandardOpenOption.APPEND);
        assertEquals(1, VariantTable.loadCached(dbPath, true).rowCount);

        // 3. Corrupt metadata tail (same file size, garbage bytes at end) -> catches exception, rebuilds
        byte[] valid = Files.readAllBytes(cachePath);
        for (int i = Math.max(0, valid.length - 20); i < valid.length; i++) {
            valid[i] = (byte) 0xFF;
        }
        Files.write(cachePath, valid);
        assertEquals(1, VariantTable.loadCached(dbPath, true).rowCount);

        // 4. Unwritable cache path (directory exists at cache path) -> saveCache returns false
        Path subDir = Files.createDirectories(tmp.resolve("unwritable"));
        Path dirDb;
        try (TestCatalogBuilder db2 = new TestCatalogBuilder(subDir)) {
            dirDb = db2.catalogPath;
            db2.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Title", 120.0);
        }
        Path dirCache = Files.createDirectories(VariantTable.cachePathFor(dirDb));
        Files.writeString(dirCache.resolve("blocker"), "block");
        VariantTable loaded = VariantTable.loadFromSqlite(dirDb);
        assertFalse(loaded.saveCache(dirDb));
    }

    // ── RecommenderService ─────────────────────────────────────────────────────

    @Test
    void recommenderServiceCoversOnlineRefreshBranchesSyncAndValidation(@TempDir Path tmp) throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Title", 120.0);
            VariantTable catalog = db.loadTable();

            // Missing player_id throws IllegalArgumentException
            RecommenderService offline = RecommenderService.offline(catalog, db.scores, db.playedBeatmaps);
            RecommendationSettings emptySettings = new RecommendationSettings();
            assertThrows(IllegalArgumentException.class,
                    () -> offline.recommendPlayerFromStoredScores(emptySettings, null));

            // Online update requested on offline service throws IllegalStateException
            RecommendationSettings s = new RecommendationSettings();
            s.playerId = 42L;
            assertThrows(IllegalStateException.class,
                    () -> offline.recommendPlayer(s, null, null, true, null, false));

            // No stored scores -> returns empty VariantRows
            assertEquals(0, offline.recommendPlayerFromStoredScores(s, null).size());

            // Online wired service: own account vs other account vs recently refreshed + syncPlayHistory
            ScoreCollector mockCollector = mock(ScoreCollector.class);
            OsuOAuthService mockOAuth = mock(OsuOAuthService.class);
            OsuApiClientFactory mockFactory = mock(OsuApiClientFactory.class);
            PlayedMapsSyncWorker mockSync = mock(PlayedMapsSyncWorker.class);
            OsuApiClient userApi = mock(OsuApiClient.class);
            OsuApiClient appApi = mock(OsuApiClient.class);
            when(mockOAuth.getAccessToken("sess-1")).thenReturn("user-tok");
            when(mockFactory.forUserToken("user-tok")).thenReturn(userApi);
            when(mockFactory.forApplication()).thenReturn(appApi);

            RecommenderService online = new RecommenderService(
                    catalog, db.scores, db.playedBeatmaps, mockCollector, mockOAuth, mockFactory, mockSync);

            // Own account refresh + syncPlayHistory
            when(mockCollector.scoresRefreshedRecently(42L)).thenReturn(false);
            online.recommendPlayer(s, "sess-1", 42L, true, null, true);
            verify(mockSync).requestSync(42L);
            verify(mockCollector).updatePlayerScores(userApi, 42L);

            // Querying another player uses application client
            RecommendationSettings other = new RecommendationSettings();
            other.playerId = 99L;
            when(mockCollector.scoresRefreshedRecently(99L)).thenReturn(false);
            online.recommendPlayer(other, "sess-1", 42L, true, null, false);
            verify(mockCollector).updatePlayerScores(appApi, 99L);

            // Recently refreshed skips API call
            when(mockCollector.scoresRefreshedRecently(42L)).thenReturn(true);
            online.recommendPlayer(s, "sess-1", 42L, true, null, false);
            verify(mockCollector, times(1)).updatePlayerScores(userApi, 42L);

            // Interrupted before semaphore acquire throws CancellationException
            Thread.currentThread().interrupt();
            try {
                assertThrows(ContentSimilarity.CancellationException.class,
                        () -> online.recommendPlayer(s, "sess-1", 42L, false, null, false));
            } finally {
                Thread.interrupted();
            }
        }
    }

    // ── ScoreCollector & PlayedMapsSyncWorker ──────────────────────────────────

    @Test
    void scoreCollectorAndPlayedMapsSyncWorkerEdgeCases(@TempDir Path tmp) throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Title", 120.0);
            VariantTable catalog = db.loadTable();
            ScoreCollector collector = new ScoreCollector(db.scores, catalog);

            // normalizeScore validation errors & user.id fallback & non-array mods
            var emptyScoreNode = JsonSupport.MAPPER.readTree("{}");
            var idOnlyScoreNode = JsonSupport.MAPPER.readTree("{\"id\":1}");
            var missingBeatmapScoreNode = JsonSupport.MAPPER.readTree("{\"id\":1,\"user_id\":5}");
            assertThrows(IllegalArgumentException.class,
                    () -> ScoreCollector.normalizeScore(emptyScoreNode, "top"));
            assertThrows(IllegalArgumentException.class,
                    () -> ScoreCollector.normalizeScore(idOnlyScoreNode, "top"));
            assertThrows(IllegalArgumentException.class,
                    () -> ScoreCollector.normalizeScore(missingBeatmapScoreNode, "top"));
            ScoreRepository.ScoreRecord fromNestedUser = ScoreCollector.normalizeScore(
                    JsonSupport.MAPPER.readTree("{\"id\":1,\"user\":{\"id\":5},\"beatmap\":{\"id\":10},\"mods\":\"not-array\"}"),
                    "recent");
            assertEquals(5L, fromNestedUser.playerId());
            assertEquals("", fromNestedUser.mods());

            // fetchPaginated with non-array response returns empty
            OsuApiClient api = mock(OsuApiClient.class);
            when(api.get(eq("/users/5/scores/best"), anyMap())).thenReturn(JsonSupport.MAPPER.readTree("{\"unexpected\":true}"));
            assertTrue(ScoreCollector.fetchPaginated(api, "/users/5/scores/best", 100).isEmpty());

            // fetchPlayerScores translates 404 -> PlayerNotFoundException and rethrows other RuntimeExceptions
            when(api.get(eq("/users/404/scores/best"), anyMap())).thenThrow(new OsuApiClient.OsuApiNotFoundException("404"));
            when(api.get(eq("/users/404/scores/recent"), anyMap())).thenReturn(JsonSupport.MAPPER.readTree("[]"));
            assertThrows(ScoreCollector.PlayerNotFoundException.class, () -> collector.fetchPlayerScores(api, 404L, 100));

            when(api.get(eq("/users/500/scores/best"), anyMap())).thenThrow(new OsuApiClient.OsuApiException(500, "err"));
            when(api.get(eq("/users/500/scores/recent"), anyMap())).thenReturn(JsonSupport.MAPPER.readTree("[]"));
            assertThrows(OsuApiClient.OsuApiException.class, () -> collector.fetchPlayerScores(api, 500L, 100));

            // PlayedMapsSyncWorker: non-array response, missing beatmap/count, lifecycle & error handling
            when(api.get(eq("/users/1/beatmapsets/most_played"), anyMap())).thenReturn(JsonSupport.MAPPER.readTree("{}"));
            assertTrue(PlayedMapsSyncWorker.fetchPlayedBeatmaps(api, 1L).isEmpty());

            when(api.get(eq("/users/2/beatmapsets/most_played"), anyMap()))
                    .thenReturn(JsonSupport.MAPPER.readTree("[{\"beatmap_id\":100}]"));
            assertEquals(Map.of("100", 0), PlayedMapsSyncWorker.fetchPlayedBeatmaps(api, 2L));

            // Worker background loop handles 404 and RuntimeException without dying
            PlayedBeatmapRepository playedRepo = db.playedBeatmaps;
            CountDownLatch handledErrors = new CountDownLatch(2);
            OsuApiClient loopApi = mock(OsuApiClient.class);
            when(loopApi.get(eq("/users/404/beatmapsets/most_played"), anyMap())).thenAnswer(_ -> {
                handledErrors.countDown();
                throw new OsuApiClient.OsuApiNotFoundException("404");
            });
            when(loopApi.get(eq("/users/500/beatmapsets/most_played"), anyMap())).thenAnswer(_ -> {
                handledErrors.countDown();
                throw new RuntimeException("transient");
            });

            RecommendOsuProperties autoProps = new RecommendOsuProperties(
                    "catalog/recommender.db", "app.db", "catalog/changelog.json",
                    "cid", "csec", "", false, "", "true", "false", "true", false);
            OsuApiClientFactory factory = mock(OsuApiClientFactory.class);
            when(factory.forBackground()).thenReturn(loopApi);
            PlayedMapsSyncWorker worker = new PlayedMapsSyncWorker(autoProps, playedRepo, factory);
            worker.stop(); // no-op when already stopped
            var initMethod = PlayedMapsSyncWorker.class.getDeclaredMethod("init");
            initMethod.setAccessible(true);
            initMethod.invoke(worker);
            worker.start(); // idempotent when already running
            worker.requestSync(404L);
            worker.requestSync(500L);
            assertTrue(handledErrors.await(5, TimeUnit.SECONDS));
            worker.stop();
        }
    }
}
