package com.recommendosu.backend;

import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ContentSimilarityTest {

    @TempDir Path tempDir;

    @Test
    void identicalMapHasSimilarityOne() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 5.0, 180.0);
            db.addBeatmap(2, 5.0, 180.0);
            db.addBeatmap(3, 8.0, 240.0);
            db.addScore(100L, 1, "", "top", 250.0);

            Map<String, Double> sim = simMap(db, Set.of("1"), null);
            assertEquals(1.0, sim.get("2"), 1e-9);
            assertTrue(sim.get("3") < 1.0 && sim.get("3") > 0.0);
        }
    }

    @Test
    void eachCandidateKeepsItsBestSeed() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 3.0, 140.0);
            db.addBeatmap(2, 6.0, 200.0);
            db.addBeatmap(10, 6.0, 200.0);
            db.addScore(100L, 1, "", "top", 100.0);
            db.addScore(100L, 2, "", "top", 300.0);

            assertEquals(1.0, simMap(db, Set.of("1", "2"), null).get("10"), 1e-9);
        }
    }

    @Test
    void fullPoolScanKeepsEveryCandidate() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Set<String> played = db.playedBeatmaps.loadPlayedBeatmapIds(TestCatalogBuilder.PLAYER_ID, scores);
            assertEquals(Set.of("10", "11", "12", "13", "14"), simMap(db, played, null).keySet());
        }
    }

    @Test
    void featureWeightsChangeWhatCountsAsSimilar() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 5.0, 180.0);
            db.addBeatmap(10, 5.0, 260.0);
            db.addBeatmap(11, 7.0, 180.0);
            db.addScore(100L, 1, "", "top", 250.0);

            Map<String, Double> starHeavy = simMap(db, Set.of("1"), Map.of("star_rating", 10.0, "bpm", 0.0, "pp_aim", 0.0, "pp_speed", 0.0, "pp_acc", 0.0));
            Map<String, Double> bpmHeavy = simMap(db, Set.of("1"), Map.of("star_rating", 0.0, "bpm", 10.0, "pp_aim", 0.0, "pp_speed", 0.0, "pp_acc", 0.0));
            assertTrue(starHeavy.get("10") > starHeavy.get("11"));
            assertTrue(bpmHeavy.get("11") > bpmHeavy.get("10"));
        }
    }

    @Test
    void nonFiniteOrNullBpmDoesNotPoisonSimilarity() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 5.0, 180.0);
            db.addBeatmap("10", 5.1, null, 9.0, 8.0, 4.0, "ranked", 2020, TestCatalogBuilder.DEFAULT_MODS, new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, null, 120.0);
            db.addBeatmap(11, 5.2, 185.0);
            db.addScore(100L, 1, "", "top", 250.0);

            Map<String, Double> sim = simMap(db, Set.of("1"), null);
            assertTrue(Double.isFinite(sim.get("10")) && Double.isFinite(sim.get("11")));
        }
    }

    @Test
    void excludeAlreadyPlayedAndStatusFilterDoNotChangeRemainingSimilarities() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Set<String> played = db.playedBeatmaps.loadPlayedBeatmapIds(TestCatalogBuilder.PLAYER_ID, scores);

            Map<String, Double> allExcluded = TestCatalogBuilder.seedSimilarityMap(
                    table, scores, played, ContentSimilarity.SimilarityOptions.DEFAULT);
            Map<String, Double> allIncluded = TestCatalogBuilder.seedSimilarityMap(
                    table, scores, played, new ContentSimilarity.SimilarityOptions(null, false, null));
            Map<String, Double> rankedOnly = TestCatalogBuilder.seedSimilarityMap(
                    table, scores, played, new ContentSimilarity.SimilarityOptions(null, true, Set.of("ranked")));
            Map<String, Double> lovedOnly = TestCatalogBuilder.seedSimilarityMap(
                    table, scores, played, new ContentSimilarity.SimilarityOptions(null, true, Set.of("loved")));

            assertFalse(allExcluded.containsKey("1"));
            assertTrue(allIncluded.containsKey("1"));
            assertEquals(Set.of("11"), lovedOnly.keySet());
            assertFalse(rankedOnly.containsKey("11"));
            for (String bm : rankedOnly.keySet()) {
                assertEquals(allExcluded.get(bm), rankedOnly.get(bm), 1e-12);
                assertEquals(allIncluded.get(bm), rankedOnly.get(bm), 1e-12);
            }
        }
    }

    @Test
    void robustScalingIgnoresExtremeOutlier() {
        int n = 2000;
        double[][] cols = new double[ContentSimilarity.NUM_FEATURES][n];
        for (int i = 0; i < n; i++) {
            cols[0][i] = 5.0 + (i % 10) * 0.1;
            for (int f = 1; f < ContentSimilarity.NUM_FEATURES; f++) {
                cols[f][i] = 100.0;
            }
        }
        ContentSimilarity.ReferenceScaling clean = ContentSimilarity.robustFeatureScaling(cols);
        cols[0][n - 1] = 1_000_000.0;
        ContentSimilarity.ReferenceScaling withOutlier = ContentSimilarity.robustFeatureScaling(cols);
        assertEquals(clean.means()[0], withOutlier.means()[0], 1e-2);
        assertEquals(clean.stds()[0], withOutlier.stds()[0], 1e-2);
    }

    @Test
    void playerWithoutScoresGetsEmptyIndex() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            assertTrue(TestCatalogBuilder.seedSimilarityMap(
                    db.loadTable(), List.of(), Set.of(), ContentSimilarity.SimilarityOptions.DEFAULT).isEmpty());
        }
    }

    @Test
    void cancelledFlagAbortsSimilarityBuild() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            assertThrows(ContentSimilarity.CancellationException.class, () ->
                    ContentSimilarity.buildSeedSimilarity(
                            table, scores, Set.of("1"), ContentSimilarity.SimilarityOptions.DEFAULT, new AtomicBoolean(true)));
        }
    }

    @Test
    void seedAttributionTracksWinningPlayAndMaterializesIntoRecommendations() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 5.0, 180.0);
            db.addBeatmap(2, 7.0, 220.0);
            db.addBeatmap(10, 5.05, 181.0);
            db.addBeatmap(11, 6.95, 219.0);
            db.addScore(100L, 1, "DT", "top", 350.0);
            db.addScore(100L, 2, "HD", "recent", 200.0);

            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(100L);
            Set<String> played = Set.of("1", "2");

            ContentSimilarity.SeedSimilarityResult res = ContentSimilarity.buildSeedSimilarity(
                    table, scores, played, ContentSimilarity.SimilarityOptions.DEFAULT, null);
            ContentSimilarity.MatchedPlay match10 = res.attribution().forBeatmapCode(table.beatmapCodeOf("10"));
            ContentSimilarity.MatchedPlay match11 = res.attribution().forBeatmapCode(table.beatmapCodeOf("11"));
            assertNotNull(match10);
            assertNotNull(match11);
            assertEquals("1", match10.beatmapId());
            assertEquals("DT", match10.mods());
            assertEquals(ContentSimilarity.SOURCE_TOP_PLAY, match10.source());
            assertEquals("2", match11.beatmapId());
            assertEquals("HD", match11.mods());
            assertEquals(ContentSimilarity.SOURCE_RECENT_PLAY, match11.source());

            int row10 = table.nmRowByBeatmapCode[table.beatmapCodeOf("10")];
            VariantTable.VariantRows rows = new VariantTable.VariantRows(
                    table, new int[]{row10}, new float[]{0.94f}, new float[]{0.5f},
                    new float[]{0.5f}, new float[]{0.5f}, new float[]{0.8f}
            ).withAttribution(res.attribution());
            var rec = rows.select(new int[]{0}).slice(0, 1).getFirst();
            assertEquals(1, rec.matchedBeatmapId());
            assertNotNull(rec.matchedScoreId());
            assertEquals("DT", rec.matchedMods());
            assertEquals(ContentSimilarity.SOURCE_TOP_PLAY, rec.matchedSource());
            assertEquals(0.94, rec.similarityScore(), 1e-5);
        }
    }

    @Test
    void eligibleMaskPreservesExactSimilaritiesForKeptBeatmaps() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Set<String> played = db.playedBeatmaps.loadPlayedBeatmapIds(TestCatalogBuilder.PLAYER_ID, scores);

            ContentSimilarity.SeedSimilarityResult unmasked = ContentSimilarity.buildSeedSimilarity(
                    table, scores, played, ContentSimilarity.SimilarityOptions.DEFAULT, null);

            boolean[] mask = new boolean[table.beatmapCount];
            int bm10 = table.beatmapCodeOf("10");
            int bm12 = table.beatmapCodeOf("12");
            mask[bm10] = true;
            mask[bm12] = true;

            ContentSimilarity.SeedSimilarityResult masked = ContentSimilarity.buildSeedSimilarity(
                    table, scores, played, ContentSimilarity.SimilarityOptions.DEFAULT, mask, null);

            assertEquals(unmasked.similarities()[bm10], masked.similarities()[bm10], 1e-12);
            assertEquals(unmasked.similarities()[bm12], masked.similarities()[bm12], 1e-12);
            assertEquals(unmasked.attribution().forBeatmapCode(bm10), masked.attribution().forBeatmapCode(bm10));
            assertEquals(unmasked.attribution().forBeatmapCode(bm12), masked.attribution().forBeatmapCode(bm12));
            assertTrue(Double.isNaN(masked.similarities()[table.beatmapCodeOf("11")]));
            assertTrue(Double.isNaN(masked.similarities()[table.beatmapCodeOf("13")]));
        }
    }

    private static Map<String, Double> simMap(
            TestCatalogBuilder db, Set<String> played, Map<String, Double> weights) throws Exception {
        return TestCatalogBuilder.seedSimilarityMap(
                db.loadTable(), db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID), played,
                new ContentSimilarity.SimilarityOptions(weights, true, null));
    }
}
