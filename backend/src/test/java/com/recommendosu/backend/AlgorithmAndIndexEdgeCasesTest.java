package com.recommendosu.backend;

import com.recommendosu.backend.recommend.AbilityMath;
import com.recommendosu.backend.catalog.BeatmapSearchIndex;
import com.recommendosu.backend.recommend.ClassifierInfluence;
import com.recommendosu.backend.recommend.ContentSimilarity;
import com.recommendosu.backend.recommend.VariantRanking;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class AlgorithmAndIndexEdgeCasesTest {

    // ── AbilityMath & ClassifierInfluence ──────────────────────────────────────

    @Test
    void abilityMathAndClassifierInfluenceEdgeCases(@TempDir Path tmp) throws Exception {
        assertFalse(AbilityMath.isTopSource(null));
        AbilityMath.MeanStd emptyStats = AbilityMath.weightedMeanAndStd(List.of(), List.of());
        assertEquals(0.0, emptyStats.mean());
        assertEquals(0.0, emptyStats.std());
        // OffsetDateTime fallback inside parseIsoInstant
        assertTrue(AbilityMath.getAbilityScoreWeight("top", 200.0, "2026-01-01T12:00:00+02:00", 30.0, 1.0, 0.5, 0.5) > 0.0);

        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.5, 0.2, 0.1, 0.1, 0.1}, "Title", 120.0);
            VariantTable catalog = db.loadTable();

            assertEquals(Map.of(), ClassifierInfluence.getPlayerCategoryPreferences(catalog, List.of(), 30.0, 1.0, 0.5, 0.5));
            ScoreRepository.PlayerScore unknownBm = new ScoreRepository.PlayerScore(
                    "99999", "NM", "top", 100.0, "2026-01-01T00:00:00Z", "S", "s1");
            assertEquals(Map.of(), ClassifierInfluence.getPlayerCategoryPreferences(catalog, List.of(unknownBm), 30.0, 1.0, 0.5, 0.5));

            assertArrayEquals(new double[]{0.0}, ClassifierInfluence.calculateClassifierScores(catalog, null));
            assertArrayEquals(new double[]{0.0}, ClassifierInfluence.calculateClassifierScores(catalog, Map.of()));
            assertArrayEquals(new double[]{0.0}, ClassifierInfluence.calculateClassifierScores(catalog, Map.of("NM1", 0.0)));
        }
    }

    // ── BeatmapSearchIndex ─────────────────────────────────────────────────────

    @Test
    void beatmapSearchIndexCoversNormalizationFuzzyTranspositionEmptyAndEof(@TempDir Path tmp) throws Exception {
        assertEquals("", BeatmapSearchIndex.normalizeText(null));
        assertEquals("", BeatmapSearchIndex.normalizeText(""));
        assertTrue(BeatmapSearchIndex.tokenizeQuery("   ").isEmpty());
        assertEquals(0, BeatmapSearchIndex.maxEditsForToken(2));

        // Empty index edge cases
        BeatmapSearchIndex emptyIdx = new BeatmapSearchIndex(0, new String[0], new String[0], new String[0], new String[0]);
        assertEquals(0, emptyIdx.wordCount());
        assertEquals(0, emptyIdx.matchMask("hello").length);
        assertEquals(0, emptyIdx.matchMask("").length);

        // Non-ASCII symbols, leading outer punctuation "(freedom)", 2-char exact-only miss,
        // 1-edit miss with 3 diffs, 2-edit transposition ("abdcfegh" -> "abcdefgh"), 1-edit prefix ("abdc" -> "abcdefghi")
        BeatmapSearchIndex idx = new BeatmapSearchIndex(
                2,
                new String[]{"(freedom) ★dive", "   "},
                new String[]{"xi", "abcdef"},
                new String[]{"mapper", "abcdefgh"},
                new String[]{"four dimensions", "abcdefghi"}
        );
        assertTrue(idx.wordCount() > 0);
        boolean[] allMatch = idx.matchMask("");
        assertTrue(allMatch[0] && allMatch[1]);
        assertFalse(idx.matchMask("zzzzzzzzzz")[0]);
        assertFalse(idx.matchMask("cd")[0]); // 2-char exact-only (maxEdits=0)
        assertFalse(idx.matchMask("abcxyz")[1]); // 3 diffs at maxEdits=1
        assertTrue(idx.matchMask("abdcfegh")[1]); // 2 transpositions at maxEdits=2
        assertTrue(idx.matchMask("abdc")[1]); // 1-edit prefix match against "abcdefghi"

        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            db.addBeatmap("10", 5.0, 180.0, 9.0, 8.0, 4.0, "ranked", 2020,
                    List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Alpha", 120.0);
            VariantTable table = db.loadTable();
            VariantTable.VariantRows rows = VariantTable.VariantRows.empty(table);
            BeatmapSearchIndex.FilterResult blank = table.searchIndex().filterRows(rows, "   ");
            assertEquals(rows, blank.rows());
            assertNull(blank.positions());

            BeatmapSearchIndex.FilterResult fr1 = new BeatmapSearchIndex.FilterResult(rows, new int[]{0});
            BeatmapSearchIndex.FilterResult fr2 = new BeatmapSearchIndex.FilterResult(rows, new int[]{0});
            assertEquals(fr1, fr2);
            assertEquals(fr1.hashCode(), fr2.hashCode());
            assertNotEquals(new Object(), fr1);
            assertTrue(fr1.toString().contains("FilterResult"));
        }

        // Truncated stream throws EOFException
        assertThrows(EOFException.class, () -> BeatmapSearchIndex.readFrom(
                new DataInputStream(new ByteArrayInputStream(new byte[]{0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 50, 1, 2}))));
    }

    // ── ContentSimilarity ──────────────────────────────────────────────────────

    @Test
    void contentSimilarityCoversRecordsTopKHeapSiftDownAndEdgeCases(@TempDir Path tmp) throws Exception {
        // Record equals/hashCode/toString + out-of-bounds forBeatmapCode
        ContentSimilarity.MatchedPlay mp = new ContentSimilarity.MatchedPlay("10", "s1", "T", "A", "V", "NM", "top");
        ContentSimilarity.SeedAttribution a1 = new ContentSimilarity.SeedAttribution(new int[]{0}, new ContentSimilarity.MatchedPlay[]{mp});
        ContentSimilarity.SeedAttribution a2 = new ContentSimilarity.SeedAttribution(new int[]{0}, new ContentSimilarity.MatchedPlay[]{mp});
        assertNull(a1.forBeatmapCode(-1));
        assertNull(a1.forBeatmapCode(5));
        assertEquals(a1, a2);
        assertEquals(a1.hashCode(), a2.hashCode());
        assertNotEquals(new Object(), a1);
        assertTrue(a1.toString().contains("SeedAttribution"));

        ContentSimilarity.SeedSimilarityResult sr1 = new ContentSimilarity.SeedSimilarityResult(new double[]{0.5}, a1);
        ContentSimilarity.SeedSimilarityResult sr2 = new ContentSimilarity.SeedSimilarityResult(new double[]{0.5}, a2);
        assertEquals(sr1, sr2);
        assertEquals(sr1.hashCode(), sr2.hashCode());
        assertNotEquals(new Object(), sr1);
        assertTrue(sr1.toString().contains("SeedSimilarityResult"));

        ContentSimilarity.ReferenceScaling rs1 = new ContentSimilarity.ReferenceScaling(new double[]{1.0}, new double[]{2.0});
        ContentSimilarity.ReferenceScaling rs2 = new ContentSimilarity.ReferenceScaling(new double[]{1.0}, new double[]{2.0});
        assertEquals(rs1, rs2);
        assertEquals(rs1.hashCode(), rs2.hashCode());
        assertNotEquals(new Object(), rs1);
        assertTrue(rs1.toString().contains("ReferenceScaling"));

        // Empty columns in robustFeatureScaling
        ContentSimilarity.ReferenceScaling emptyScaling = ContentSimilarity.robustFeatureScaling(
                new double[ContentSimilarity.NUM_FEATURES][0]);
        assertEquals(1.0, emptyScaling.stds()[0]);

        // Catalog with NO NM rows (only DT) -> computeReferenceScaling returns unit stds
        Path noNmDir = tmp.resolve("nonm");
        java.nio.file.Files.createDirectories(noNmDir);
        try (TestCatalogBuilder db = new TestCatalogBuilder(noNmDir)) {
            db.addBeatmap("10", 6.0, 240.0, 9.5, 9.0, 4.0, "ranked", 2020,
                    List.of("DT"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "DT Only", 90.0);
            VariantTable noNmTable = db.loadTable();
            assertEquals(1.0, ContentSimilarity.computeReferenceScaling(noNmTable).stds()[0]);
            assertNotNull(noNmTable.standardizedNmFeatures());
        }

        // 20-beatmap catalog with small k=3 to exercise TopKMaxHeap siftDown & siftUp break + top vs recent + invalid mods + unknown status
        Path dir20 = tmp.resolve("cat20");
        java.nio.file.Files.createDirectories(dir20);
        try (TestCatalogBuilder db = new TestCatalogBuilder(dir20)) {
            for (int i = 1; i <= 20; i++) {
                db.addBeatmap(String.valueOf(i), 4.0 + i * 0.15, 160.0 + i * 3.0, 8.5 + i * 0.05, 8.0, 4.0,
                        "ranked", 2015 + (i % 8), List.of("NM"), new double[]{0.2, 0.2, 0.2, 0.2, 0.2},
                        "Map " + i, 100.0 + i * 5.0);
            }
            VariantTable table20 = db.loadTable();

            List<ScoreRepository.PlayerScore> scores = List.of(
                    new ScoreRepository.PlayerScore("10", "NM", "recent", 200.0, "2026-01-01T00:00:00Z", "S", "s1"),
                    new ScoreRepository.PlayerScore("10", "NM", "top", 190.0, "2026-01-01T00:00:00Z", "S", "s2"),
                    new ScoreRepository.PlayerScore("15", "BADMOD", "top", 210.0, "2026-01-01T00:00:00Z", "S", "s3")
            );
            ContentSimilarity.SimilarityOptions opts = new ContentSimilarity.SimilarityOptions(3, null, true, null);
            ContentSimilarity.SeedSimilarityResult res = ContentSimilarity.buildSeedSimilarity(
                    table20, scores, Set.of("10", "15"), opts, null);
            assertTrue(Arrays.stream(res.similarities()).anyMatch(v -> !Double.isNaN(v)));

            // Unknown statusFilter returns empty candidates -> all NaN
            ContentSimilarity.SimilarityOptions badStatus = new ContentSimilarity.SimilarityOptions(3, null, false, "graveyard");
            ContentSimilarity.SeedSimilarityResult emptyRes = ContentSimilarity.buildSeedSimilarity(table20, scores, Set.of(), badStatus, null);
            assertTrue(Arrays.stream(emptyRes.similarities()).allMatch(Double::isNaN));
        }
    }

    // ── VariantRanking (filters, sortBy, parallel threshold, RowBuffer growth) ─

    @Test
    void variantRankingCoversComboSortByModFilterNullAndParallelPath(@TempDir Path tmp) throws Exception {
        // Build a 4,200-row catalog (> PARALLEL_THRESHOLD=4096) by adding 700 beatmaps x 6 DEFAULT_MODS = 4,200 variants!
        try (TestCatalogBuilder db = new TestCatalogBuilder(tmp)) {
            for (int i = 1; i <= 700; i++) {
                db.addBeatmap(i, 4.5 + (i % 30) * 0.1, 170.0 + (i % 40));
            }
            VariantTable table = db.loadTable();
            assertEquals(4200, table.rowCount);

            double[] sim = new double[table.beatmapCount];
            Arrays.fill(sim, 0.8);
            sim[0] = 0.0; // hits descendingFloatBits(0.0f)

            // 1. Parallel path with combo filter + sortKeys=["mod_preference"]
            RecommendationSettings s1 = new RecommendationSettings();
            s1.minCombo = 300.0;
            s1.maxCombo = 900.0;
            s1.recommendationConfig.sortKeys = List.of("mod_preference", "final_score");
            s1.normalizeAndValidate();
            VariantTable.VariantRows r1 = VariantRanking.rankVariants(
                    table, sim, Map.of("NM", 1.0), Map.of("star_rating_mean", 5.5), Map.of("NM1", 1.0), s1, null);
            assertTrue(r1.size() > 0);

            // 2. Combo filter that rejects all rows (maxCombo < 700)
            RecommendationSettings sComboMiss = new RecommendationSettings();
            sComboMiss.maxCombo = 100.0;
            sComboMiss.normalizeAndValidate();
            assertEquals(0, VariantRanking.rankVariants(table, sim, Map.of(), Map.of(), Map.of(), sComboMiss, null).size());

            // 3. sortKeys=["star_rating"] (extractColumnForMatched) + excludedMods=["NM"]
            RecommendationSettings s2 = new RecommendationSettings();
            s2.recommendationConfig.sortKeys = List.of("star_rating", "final_score");
            s2.excludedMods = List.of("NM");
            s2.normalizeAndValidate();
            VariantTable.VariantRows r2 = VariantRanking.rankVariants(
                    table, sim, Map.of(), Map.of(), Map.of(), s2, null);
            assertTrue(r2.size() > 0);

            // 4. sortKeys=["bpm"] with partial diff profile (some features inactive)
            RecommendationSettings s3 = new RecommendationSettings();
            s3.recommendationConfig.sortKeys = List.of("bpm");
            s3.normalizeAndValidate();
            VariantTable.VariantRows r3 = VariantRanking.rankVariants(
                    table, sim, Map.of("NM", 0.5), Map.of("bpm_mean", 185.0, "bpm_std", 10.0), Map.of(), s3, null);
            assertEquals(4200, r3.size());

            // 5. Cooperative cancellation mid-scan
            AtomicBoolean cancelled = new AtomicBoolean(true);
            assertThrows(ContentSimilarity.CancellationException.class, () ->
                    VariantRanking.rankVariants(table, sim, Map.of("NM", 1.0), Map.of(), Map.of(), s3, cancelled));

            // 6. getPlayerDifficultyProfiles with invalid mods score & null-pp score
            List<ScoreRepository.PlayerScore> edgeScores = List.of(
                    new ScoreRepository.PlayerScore("1", "INVALID_MODS", "top", 200.0, "2026-01-01T00:00:00Z", "S", "s1"),
                    new ScoreRepository.PlayerScore("1", "NM", "recent", null, "2026-01-01T00:00:00Z", "A", "s2")
            );
            Map<String, Double> profile = VariantRanking.getPlayerDifficultyProfiles(
                    table, edgeScores, VariantRanking.AbilityWeightParams.fromSettings(new RecommendationSettings()), false, null);
            assertNotNull(profile);
        }
    }
}
