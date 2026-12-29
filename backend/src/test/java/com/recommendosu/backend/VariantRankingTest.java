package com.recommendosu.backend;

import com.recommendosu.backend.recommend.ClassifierInfluence;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.recommend.ModPreferences;
import com.recommendosu.backend.recommend.VariantRanking;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.preset.PlayerPresetRepository;
import com.recommendosu.shared.ScoringDefaults;
import com.recommendosu.shared.dto.PresetRequest;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationConfig;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class VariantRankingTest {

    @TempDir Path tempDir;

    @Test
    void defaultRecommendationWeightsSumToOne() {
        double sum = ScoringDefaults.RECOMMENDATION_WEIGHTS.values().stream().mapToDouble(Double::doubleValue).sum();
        assertEquals(1.0, sum, 1e-12);
    }

    @Test
    void difficultyScoreHighestAtPlayersMeanAndNeutralWithoutProfile() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(10, 5.5, 180.0);
            db.addBeatmap(11, 7.5, 220.0);
            VariantTable table = db.loadTable();
            double[] sim = fullSim(table, Set.of("10", "11"));
            RecommendationSettings s = nmSettings(cfg -> cfg.minStars = 0.0);

            Map<String, Double> profile = Map.of(
                    "star_rating_mean", 5.5, "star_rating_std", 0.4,
                    "ar_mean", 9.0, "ar_std", 0.5, "od_mean", 8.0, "od_std", 0.5, "bpm_mean", 180.0, "bpm_std", 15.0);
            List<Recommendation> recs = VariantRanking.rankVariants(table, sim, Map.of(), profile, Map.of(), s, null).slice(0, 10);
            assertEquals("10", recs.getFirst().beatmapId());
            assertEquals(1.0, recs.getFirst().difficultyScore(), 1e-5);
            assertTrue(recs.get(1).difficultyScore() < recs.getFirst().difficultyScore());

            for (Recommendation r : VariantRanking.rankVariants(table, sim, Map.of(), Map.of(), Map.of(), s, null).slice(0, 10)) {
                assertEquals(0.5, r.difficultyScore(), 1e-9);
            }
        }
    }

    @Test
    void requestedModsExactModsAndExclusionsWork() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            double[] sim = fullSim(table, Set.of("10"));

            RecommendationSettings s1 = new RecommendationSettings();
            s1.mods = List.of("hd", "nm");
            s1.normalizeAndValidate();
            assertEquals(Set.of("NM", "HD"), rankMods(table, sim, s1));

            RecommendationSettings s2 = new RecommendationSettings();
            s2.mods = List.of("HD", "DT");
            s2.exactMods = true;
            assertEquals(Set.of("HDDT"), rankMods(table, sim, s2));

            RecommendationSettings s3 = new RecommendationSettings();
            s3.excludedMods = List.of("DT", "HR");
            assertEquals(Set.of("NM", "HD"), rankMods(table, sim, s3));
        }
    }

    @Test
    void numericStatusAndDateFiltersWork() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            db.addBeatmap("15", 5.0, 180.0, 9.0, 8.0, 4.0, "graveyard", 2022, 20220315, TestCatalogBuilder.DEFAULT_MODS, null, "Graveyard March", 120.0);
            db.addBeatmap("16", 5.0, 180.0, 9.0, 8.0, 4.0, "graveyard", 0, 0, TestCatalogBuilder.DEFAULT_MODS, null, "Unknown Date Map", 120.0);
            db.addBeatmap("17", 5.0, 180.0, 9.0, 8.0, 4.0, "graveyard", 2022, 20221120, TestCatalogBuilder.DEFAULT_MODS, null, "Graveyard Nov", 120.0);
            VariantTable table = VariantTable.loadCached(db.catalogPath, true);
            VariantTable fromCache = VariantTable.loadCached(db.catalogPath, true);
            assertTrue(fromCache.loadedFromCache);
            assertArrayEquals(table.lastUpdatedDate, fromCache.lastUpdatedDate);

            double[] sim = fullSim(fromCache, Set.of("10", "11", "12", "13", "14", "15", "16", "17"));

            assertEquals(List.of("11"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> s.beatmapStatuses = List.of("loved"))));
            assertEquals(Set.of("11", "15", "16", "17"), Set.copyOf(rankIds(fromCache, sim, Map.of(), nmSettings(s -> s.beatmapStatuses = List.of("loved", "graveyard")))));
            assertEquals(Set.of("15", "17"), Set.copyOf(rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.beatmapStatuses = List.of("graveyard"); s.maxYear = 2025; }))));
            // Day-exact min_date / max_date splits March vs November within 2022.
            assertEquals(List.of("17"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.beatmapStatuses = List.of("graveyard"); s.minDate = "2022-06-01"; s.maxDate = "2022-12-31"; })));
            assertEquals(List.of("15"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.beatmapStatuses = List.of("graveyard"); s.minDate = "2022-01-01"; s.maxDate = "2022-05-01"; })));
            // Legacy year-only map ("12" has year=2010, lastUpdatedDate=0) falls back to year comparison.
            assertEquals(List.of("12"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.minYear = 2009; s.maxYear = 2012; })));
            assertEquals(List.of("12"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.minDate = "2009-01-01"; s.maxDate = "2012-12-31"; })));
            assertEquals(List.of("10"), rankIds(fromCache, sim, Map.of(), nmSettings(s -> { s.minStars = 4.9; s.maxStars = 5.5; s.minBpm = 180.0; s.maxBpm = 188.0; })));
        }
    }

    @Test
    void playedVariantsCanonicalModsNightcoreAndExcludeRecentPlays() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(1, 5.0, 180.0);
            db.addBeatmap(2, 4.5, 170.0);
            db.addScore(100L, 1, "NC,HD", "top", 300.0);
            db.addScore(100L, 2, "", "recent", 120.0);

            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(100L);
            List<VariantRanking.PlayedVariant> all = VariantRanking.getPlayerPlayedVariants(table, scores, false, null);
            assertEquals(2, all.size());
            assertTrue(all.stream().anyMatch(v -> v.beatmapId().equals("1") && v.mods().equals("HDDT")));

            List<VariantRanking.PlayedVariant> topOnly = VariantRanking.getPlayerPlayedVariants(table, scores, true, null);
            assertEquals(1, topOnly.size());
            assertEquals("1", topOnly.getFirst().beatmapId());
            var defaultParams = new VariantRanking.AbilityWeightParams(30.0, 1.0, 2.0, 0.05);
            assertTrue(VariantRanking.getPlayerDifficultyProfiles(table, List.of(), defaultParams, false, null).isEmpty());
        }
    }

    @Test
    void starWindowExplicitStarsAndMinPpCeilingBehavior() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Map<String, Double> profile = VariantRanking.getPlayerDifficultyProfiles(
                    table, scores, new VariantRanking.AbilityWeightParams(30.0, 1.0, 2.0, 0.05), false, null);
            double[] sim = fullSim(table, Set.of("10", "13", "14"));

            List<String> wIds = rankIds(table, sim, profile, nmSettings(s -> {}));
            assertTrue(wIds.contains("10") && !wIds.contains("13") && !wIds.contains("14"));

            assertEquals(3, rankIds(table, sim, profile, nmSettings(s -> s.minStars = 0.0)).size());

            List<String> ppIds = rankIds(table, sim, profile, nmSettings(s -> s.minPp = 500.0));
            assertTrue(ppIds.contains("13") && !ppIds.contains("14"));

            assertFalse(rankIds(table, sim, profile, nmSettings(s -> { s.minPp = 100.0; s.maxStars = 6.0; })).contains("13"));
        }
    }

    @Test
    void finalScoreWeightedSumLimitTruncationValidationAndCancellation() throws Exception {
        try (TestCatalogBuilder db = TestCatalogBuilder.createSeeded(tempDir)) {
            VariantTable table = db.loadTable();
            List<ScoreRepository.PlayerScore> scores = db.scores.loadPlayerScores(TestCatalogBuilder.PLAYER_ID);
            Set<String> played = db.playedBeatmaps.loadPlayedBeatmapIds(TestCatalogBuilder.PLAYER_ID, scores);
            double[] sim = ContentSimilarity.buildSeedSimilarity(
                    table, scores, played, ContentSimilarity.SimilarityOptions.DEFAULT, null).similarities();
            Map<String, Double> modPrefs = ModPreferences.getPreferredMods(TestCatalogBuilder.PLAYER_ID, scores, 3.0, 1.0, 0.25);
            Map<String, Double> profile = VariantRanking.getPlayerDifficultyProfiles(
                    table, scores, new VariantRanking.AbilityWeightParams(30.0, 1.0, 2.0, 0.05), false, null);
            Map<String, Double> catPrefs = ClassifierInfluence.getPlayerCategoryPreferences(table, scores, 30.0, 1.0, 2.0, 0.05);

            RecommendationSettings s = new RecommendationSettings();
            s.minStars = 0.0;
            s.limit = 3;
            List<Recommendation> recs = VariantRanking.rankVariants(table, sim, modPrefs, profile, catPrefs, s, null).slice(0, 3);
            assertEquals(3, recs.size());
            for (int i = 0; i < recs.size(); i++) {
                Recommendation r = recs.get(i);
                double expected = ScoringDefaults.RECOMMENDATION_WEIGHTS.get("content") * r.contentSimilarity()
                        + ScoringDefaults.RECOMMENDATION_WEIGHTS.get("mod_preference") * r.modPreference()
                        + ScoringDefaults.RECOMMENDATION_WEIGHTS.get("difficulty") * r.difficultyScore()
                        + ScoringDefaults.RECOMMENDATION_WEIGHTS.get("classifier") * r.classifierScore();
                assertEquals(expected, r.finalScore(), 1e-6);
                if (i > 0) {
                    assertTrue(recs.get(i - 1).finalScore() >= r.finalScore());
                }
            }

            RecommendationSettings badRange = new RecommendationSettings();
            badRange.minStars = 7.0;
            badRange.maxStars = 5.0;
            assertThrows(IllegalArgumentException.class, badRange::normalizeAndValidate);
            assertThrows(IllegalArgumentException.class, () -> VariantRanking.rankVariants(table, sim, modPrefs, profile, catPrefs, badRange, null));

            PlayerPresetRepository presets = new PlayerPresetRepository(db.store);
            assertThrows(IllegalArgumentException.class, () -> presets.savePreset(TestCatalogBuilder.PLAYER_ID, "Bad", badRange));
            assertEquals("DT Farm", PresetRequest.normalizeName("  DT Farm  "));
            assertThrows(IllegalArgumentException.class, () -> PresetRequest.normalizeName(null));
            assertThrows(IllegalArgumentException.class, () -> PresetRequest.normalizeName("   "));
            String tooLongName = "A".repeat(PresetRequest.MAX_NAME_LENGTH + 1);
            assertThrows(IllegalArgumentException.class, () -> PresetRequest.normalizeName(tooLongName));

            double[] emptySim = new double[table.beatmapCount];
            Arrays.fill(emptySim, Double.NaN);
            assertEquals(0, VariantRanking.rankVariants(table, emptySim, modPrefs, profile, catPrefs, s, null).size());
            AtomicBoolean cancelled = new AtomicBoolean(true);
            assertThrows(ContentSimilarity.CancellationException.class, () -> VariantRanking.rankVariants(table, sim, modPrefs, profile, catPrefs, s, cancelled));
        }
    }

    @Test
    void tieBreakSortingUsesConfiguredSortKeys() throws Exception {
        try (TestCatalogBuilder db = new TestCatalogBuilder(tempDir)) {
            db.addBeatmap(10, 5.0, 180.0);
            db.addBeatmap(11, 5.0, 180.0);
            VariantTable table = db.loadTable();
            double[] sim = new double[table.beatmapCount];
            sim[table.beatmapCodeOf("10")] = 0.5;
            sim[table.beatmapCodeOf("11")] = 0.9;

            RecommendationSettings s = nmSettings(cfg ->
                    cfg.recommendationConfig = new RecommendationConfig(
                            Map.of("content", 0.0, "mod_preference", 0.0, "difficulty", 1.0, "classifier", 0.0), List.of("final_score", "content_similarity")
                    )
            );
            List<Recommendation> recs = VariantRanking.rankVariants(table, sim, Map.of(), Map.of(), Map.of(), s, null).slice(0, 2);
            assertEquals(recs.get(0).finalScore(), recs.get(1).finalScore(), 1e-12);
            assertEquals(List.of("11", "10"), recs.stream().map(Recommendation::beatmapId).toList());
        }
    }

    private static RecommendationSettings nmSettings(Consumer<RecommendationSettings> customizer) {
        RecommendationSettings s = new RecommendationSettings();
        s.mods = List.of("NM");
        s.exactMods = true;
        customizer.accept(s);
        return s;
    }

    private static List<String> rankIds(VariantTable t, double[] sim, Map<String, Double> profile, RecommendationSettings s) {
        return VariantRanking.rankVariants(t, sim, Map.of(), profile, Map.of(), s, null)
                .slice(0, 20).stream().map(Recommendation::beatmapId).toList();
    }

    private static Set<String> rankMods(VariantTable t, double[] sim, RecommendationSettings s) {
        return Set.copyOf(VariantRanking.rankVariants(t, sim, Map.of(), Map.of(), Map.of(), s, null)
                .slice(0, 20).stream().map(Recommendation::mods).toList());
    }

    private static double[] fullSim(VariantTable table, Set<String> beatmapIds) {
        double[] sim = new double[table.beatmapCount];
        Arrays.fill(sim, Double.NaN);
        beatmapIds.forEach(id -> {
            int code = table.beatmapCodeOf(id);
            if (code >= 0) sim[code] = 0.8;
        });
        return sim;
    }
}
