package com.recommendosu.backend;

import com.recommendosu.backend.recommend.AbilityMath;
import com.recommendosu.backend.recommend.ClassifierInfluence;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.recommend.ModPreferences;
import com.recommendosu.backend.recommend.VariantRanking;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mirrors {@code tests/test_scoring_math.py} and {@code tests/test_failed_scores.py}.
 */
class ScoringMathAndFailedScoresTest {

    @TempDir
    Path tempDir;

    @Test
    void recencyWeightHalvesEveryHalfLifeAndHandlesEdgeTimestamps() {
        Instant now = Instant.parse("2026-11-01T00:00:00Z");
        String thirtyDaysAgo = now.minus(30, ChronoUnit.DAYS).toString();
        String sixtyDaysAgo = now.minus(60, ChronoUnit.DAYS).toString();
        String tomorrow = now.plus(1, ChronoUnit.DAYS).toString();

        assertEquals(0.5, AbilityMath.getRecencyWeight(thirtyDaysAgo, 30.0, now), 1e-6);
        assertEquals(0.25, AbilityMath.getRecencyWeight(sixtyDaysAgo, 30.0, now), 1e-6);
        assertEquals(1.0, AbilityMath.getRecencyWeight(tomorrow, 30.0, now), 1e-9);
        assertEquals(1.0, AbilityMath.getRecencyWeight(null, 30.0, now), 1e-9);
        assertEquals(1.0, AbilityMath.getRecencyWeight("not-a-timestamp", 30.0, now), 1e-9);
    }

    @Test
    void recentScoresWeighMoreForCurrentAbility() {
        String recentIso = Instant.now().minus(1, ChronoUnit.DAYS).toString();
        String oldIso = Instant.now().minus(180, ChronoUnit.DAYS).toString();

        double wRecent = AbilityMath.getAbilityScoreWeight("recent", 200.0, recentIso, 30.0, 1.0, 2.0, 0.05);
        double wOldHighPp = AbilityMath.getAbilityScoreWeight("top", 500.0, oldIso, 30.0, 1.0, 2.0, 0.05);
        assertTrue(wRecent > wOldHighPp);
    }

    @Test
    void weightedMeanAndStdMatchExactMathAndFallbackOnZeroWeights() {
        AbilityMath.MeanStd ms = AbilityMath.weightedMeanAndStd(List.of(2.0, 4.0, 6.0), List.of(1.0, 2.0, 1.0));
        assertEquals(4.0, ms.mean(), 1e-9);
        assertEquals(Math.sqrt(2.0), ms.std(), 1e-9);

        AbilityMath.MeanStd zeroW = AbilityMath.weightedMeanAndStd(List.of(2.0, 6.0), List.of(0.0, 0.0));
        assertEquals(4.0, zeroW.mean(), 1e-9);
        assertEquals(2.0, zeroW.std(), 1e-9);
    }

    @Test
    void classifierScoreRewardsMatchingCategoryAndHandlesMissingData() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, TestCatalogBuilder.DEFAULT_MODS, new double[]{0.05, 0.80, 0.05, 0.05, 0.05}, null, 120.0);
            db.addBeatmap("11", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, TestCatalogBuilder.DEFAULT_MODS, new double[]{0.80, 0.05, 0.05, 0.05, 0.05}, null, 120.0);
            db.addBeatmap("12", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020, TestCatalogBuilder.DEFAULT_MODS, null, null, 120.0);
            VariantTable table = db.loadTable();

            var prepared = ClassifierInfluence.PreparedPreferences.prepare(
                    Map.of("NM1", 0.05, "NM2", 0.80, "NM3", 0.05, "NM4", 0.05, "NM5", 0.05));
            assertTrue(prepared.scoreBeatmap(table, table.beatmapCodeOf("10")) > prepared.scoreBeatmap(table, table.beatmapCodeOf("11")));
            assertEquals(0.0, prepared.scoreBeatmap(table, table.beatmapCodeOf("12")), 1e-9);
        }
    }

    @Test
    void failedPlaysChangeNoProfileButStillCountAsPlayed() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            db.addBeatmap("20", 8.5, 250.0, 10.0, 9.5, 4.0, "ranked", 2020, TestCatalogBuilder.DEFAULT_MODS, new double[]{0.0, 0.0, 0.0, 0.0, 1.0}, null, 120.0);
            VariantTable table = db.loadTable();

            List<ScoreRepository.PlayerScore> before = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Map<String, Double> modBefore = ModPreferences.getPreferredMods(TestCatalogBuilder.PLAYER_ID, before, 3.0, 1.0, 0.25);
            var weightParams = new VariantRanking.AbilityWeightParams(30.0, 1.0, 2.0, 0.05);
            Map<String, Double> diffBefore = VariantRanking.getPlayerDifficultyProfiles(table, before, weightParams, false, null);
            Map<String, Double> catBefore = ClassifierInfluence.getPlayerCategoryPreferences(table, before, 30.0, 1.0, 2.0, 0.05);

            // Add a failed play (rank = "F") on map 20 with EZ and NULL pp
            db.addScore(TestCatalogBuilder.PLAYER_ID, "20", "EZ", "recent", null, "2026-10-05T00:00:00Z", "F");
            List<ScoreRepository.PlayerScore> afterFail = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            ScoreRepository.PlayerScore loadedFail = afterFail.stream()
                    .filter(s -> "20".equals(s.beatmapId()))
                    .findFirst()
                    .orElseThrow();
            assertNull(loadedFail.pp(), "SQL NULL pp must deserialize as null, not 0.0");

            assertEquals(modBefore, ModPreferences.getPreferredMods(TestCatalogBuilder.PLAYER_ID, afterFail, 3.0, 1.0, 0.25));
            Map<String, Double> diffAfter = VariantRanking.getPlayerDifficultyProfiles(table, afterFail, weightParams, false, null);
            assertEquals(diffBefore.keySet(), diffAfter.keySet());
            for (String k : diffBefore.keySet()) {
                assertEquals(diffBefore.get(k), diffAfter.get(k), 1e-6);
            }
            Map<String, Double> catAfter = ClassifierInfluence.getPlayerCategoryPreferences(table, afterFail, 30.0, 1.0, 2.0, 0.05);
            assertEquals(catBefore.keySet(), catAfter.keySet());
            for (String k : catBefore.keySet()) {
                assertEquals(catBefore.get(k), catAfter.get(k), 1e-6);
            }

            // Failed map still counts as played and is excluded from candidates
            Set<String> playedIds = db.playedBeatmaps.loadPlayedBeatmapIds(TestCatalogBuilder.PLAYER_ID, afterFail);
            assertTrue(playedIds.contains("20"));
            Map<String, Double> sim = TestCatalogBuilder.seedSimilarityMap(
                    table, afterFail, playedIds, ContentSimilarity.SimilarityOptions.DEFAULT);
            assertFalse(sim.containsKey("20"));

            // A passed play on map 20 DOES change profiles
            db.addScore(TestCatalogBuilder.PLAYER_ID, "20", "HR", "top", 500.0, "2026-10-06T00:00:00Z", "S");
            List<ScoreRepository.PlayerScore> afterPass = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            assertNotEquals(modBefore, ModPreferences.getPreferredMods(TestCatalogBuilder.PLAYER_ID, afterPass, 3.0, 1.0, 0.25));
            assertNotEquals(diffBefore, VariantRanking.getPlayerDifficultyProfiles(table, afterPass, weightParams, false, null));
        }
    }
}
