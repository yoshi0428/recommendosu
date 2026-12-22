package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;

import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.NonNull;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * 10-feature content similarity using robust standardization over cached {@code float32} NM features,
 * chunked parallel L1-friendly scans, and a parallel per-seed primitive max-heap when {@code topK} is bounded.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the winsorized z-score and distance-to-similarity equations.
 */
public final class ContentSimilarity {
    private static final Logger log = LoggerFactory.getLogger(ContentSimilarity.class);

    // Order matches computeStandardizedNmFeatures and extractFeatureColumns (indices 0..9).
    public static final List<String> SIMILARITY_FEATURES = List.of(
            "star_rating", "bpm", "length_seconds", "object_count", "ar",
            "od", "circle_size", "pp_aim", "pp_speed", "pp_acc"
    );
    public static final int NUM_FEATURES = SIMILARITY_FEATURES.size();
    private static final int CHUNK_SIZE = 4096;

    public static final String SOURCE_TOP_PLAY = "TOP_PLAY";
    public static final String SOURCE_RECENT_PLAY = "RECENT_PLAY";
    public static final String SOURCE_SEED_MAP = "SEED_MAP";

    private ContentSimilarity() {}

    /**
     * Source play metadata for a single seed beatmap used to explain a recommendation's content similarity.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @param scoreId osu! score ID (may be {@code null})
     * @param title song title
     * @param artist song artist
     * @param difficultyName difficulty version name
     * @param mods canonical mod combination played on this seed
     * @param source {@link #SOURCE_TOP_PLAY} or {@link #SOURCE_RECENT_PLAY}
     */
    public record MatchedPlay(
            String beatmapId,
            String scoreId,
            String title,
            String artist,
            String difficultyName,
            String mods,
            String source
    ) {}

    /**
     * Configuration controlling candidate filtering, feature weighting, and per-seed neighbor caps.
     *
     * @param topK optional per-seed nearest-neighbor cap ({@code null} scans all candidates)
     * @param featureWeights optional per-feature weight overrides (defaults to {@code 1.0} per missing key)
     * @param excludeAlreadyPlayed whether to mask out beatmaps in {@code playedBeatmapIds}
     * @param statusFilter optional beatmap status ({@code "ranked"}, {@code "loved"}, or {@code null}/{@code "all"})
     */
    public record SimilarityOptions(
            Integer topK,
            Map<String, Double> featureWeights,
            boolean excludeAlreadyPlayed,
            String statusFilter
    ) {
        /** Default options: scan all unplayed candidates across all statuses with unit weights. */
        public static final SimilarityOptions DEFAULT = new SimilarityOptions(null, null, true, null);
    }

    /**
     * Compact attribution lookup mapping each catalog beatmap code to its highest-similarity seed play.
     *
     * @param matchedSeedIdxByBm index into {@code seeds} per beatmap code, or {@code -1} when unmatched
     * @param seeds deduplicated seed plays for this recommendation run
     */
    public record SeedAttribution(int[] matchedSeedIdxByBm, MatchedPlay[] seeds) {
        /** Returns the winning {@link MatchedPlay} for {@code bmCode}, or {@code null} if unmatched. */
        public MatchedPlay forBeatmapCode(int bmCode) {
            if (bmCode < 0 || bmCode >= matchedSeedIdxByBm.length) {
                return null;
            }
            int idx = matchedSeedIdxByBm[bmCode];
            return (idx >= 0 && idx < seeds.length) ? seeds[idx] : null;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof SeedAttribution(var otherIdx, var otherSeeds)
                    && Arrays.equals(matchedSeedIdxByBm, otherIdx)
                    && Arrays.equals(seeds, otherSeeds);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(matchedSeedIdxByBm) + Arrays.hashCode(seeds);
        }

        @Override
        @NonNull
        public String toString() {
            return "SeedAttribution[matchedSeedIdxByBm=" + Arrays.toString(matchedSeedIdxByBm)
                    + ", seeds=" + Arrays.toString(seeds) + "]";
        }
    }

    /**
     * Combined result of {@link #buildSeedSimilarity} containing per-beatmap maximum similarity and attribution.
     *
     * @param similarities array indexed by beatmap code with similarities in {@code [0, 1]} or {@link Double#NaN}
     * @param attribution lookup from candidate beatmap code to winning {@link MatchedPlay}
     */
    public record SeedSimilarityResult(double[] similarities, SeedAttribution attribution) {
        @Override
        public boolean equals(Object obj) {
            return obj instanceof SeedSimilarityResult(var otherSim, var otherAttribution)
                    && Arrays.equals(similarities, otherSim)
                    && Objects.equals(attribution, otherAttribution);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(similarities) + Objects.hashCode(attribution);
        }

        @Override
        @NonNull
        public String toString() {
            return "SeedSimilarityResult[similarities=" + Arrays.toString(similarities)
                    + ", attribution=" + attribution + "]";
        }
    }

    /**
     * Per-feature winsorized mean and standard deviation across all catalog NM variants.
     *
     * @param means feature means in {@link #SIMILARITY_FEATURES} order
     * @param stds feature standard deviations in {@link #SIMILARITY_FEATURES} order ({@code 1.0} when zero)
     */
    public record ReferenceScaling(double[] means, double[] stds) {
        @Override
        public boolean equals(Object obj) {
            return obj instanceof ReferenceScaling(var otherMeans, var otherStds)
                    && Arrays.equals(means, otherMeans)
                    && Arrays.equals(stds, otherStds);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(means) + Arrays.hashCode(stds);
        }

        @Override
        @NonNull
        public String toString() {
            return "ReferenceScaling[means=" + Arrays.toString(means) + ", stds=" + Arrays.toString(stds) + "]";
        }
    }

    /**
     * Computes catalog-wide winsorized scaling parameters over all NoMod beatmaps in {@code table}.
     *
     * @param table loaded beatmap variant catalog
     * @return {@link ReferenceScaling} used to z-score NM feature vectors
     */
    public static ReferenceScaling computeReferenceScaling(VariantTable table) {
        int[] nmCodes = collectNmBeatmapCodes(table, null, null);
        if (nmCodes.length == 0) {
            double[] ones = new double[NUM_FEATURES];
            Arrays.fill(ones, 1.0);
            return new ReferenceScaling(new double[NUM_FEATURES], ones);
        }
        return robustFeatureScaling(extractFeatureColumns(table, nmCodes));
    }

    public static float[] computeStandardizedNmFeatures(VariantTable table) {
        ReferenceScaling scaling = table.referenceScaling();
        double[] means = scaling.means();
        double[] stds = scaling.stds();
        float[] out = new float[table.beatmapCount * NUM_FEATURES];
        int[] nmRows = table.nmRowByBeatmapCode;
        for (int bm = 0; bm < table.beatmapCount; bm++) {
            int row = nmRows[bm];
            if (row < 0) {
                continue;
            }
            int base = bm * NUM_FEATURES;
            out[base]     = (float) ((clean(table.starRating[row])    - means[0]) / stds[0]);
            out[base + 1] = (float) ((clean(table.bpm[row])           - means[1]) / stds[1]);
            out[base + 2] = (float) ((clean(table.lengthSeconds[row]) - means[2]) / stds[2]);
            out[base + 3] = (float) ((table.objectCount[row]          - means[3]) / stds[3]);
            out[base + 4] = (float) ((clean(table.ar[row])            - means[4]) / stds[4]);
            out[base + 5] = (float) ((clean(table.od[row])            - means[5]) / stds[5]);
            out[base + 6] = (float) ((clean(table.circleSize[row])    - means[6]) / stds[6]);
            out[base + 7] = (float) ((clean(table.ppAim[row])         - means[7]) / stds[7]);
            out[base + 8] = (float) ((clean(table.ppSpeed[row])       - means[8]) / stds[8]);
            out[base + 9] = (float) ((clean(table.ppAcc[row])         - means[9]) / stds[9]);
        }
        return out;
    }

    /**
     * Computes mean and population standard deviation per feature after clamping observations to the
     * {@code [0.1, 99.9]} percentile range so extreme gimmick maps (e.g. 10,000 BPM aspire/loved outliers)
     * do not squash normal maps together.
     *
     * @param featureColumns matrix of shape {@code [NUM_FEATURES][n]}
     * @return winsorized {@link ReferenceScaling}
     */
    public static ReferenceScaling robustFeatureScaling(double[][] featureColumns) {
        double[] means = new double[NUM_FEATURES];
        double[] stds = new double[NUM_FEATURES];
        for (int f = 0; f < NUM_FEATURES; f++) {
            double[] col = featureColumns[f];
            if (col.length == 0) {
                stds[f] = 1.0;
                continue;
            }
            double[] sorted = Arrays.copyOf(col, col.length);
            Arrays.sort(sorted);
            double low = linearPercentile(sorted, 0.1);
            double high = linearPercentile(sorted, 99.9);

            double sum = 0.0;
            for (double v : col) {
                sum += Math.clamp(v, low, high);
            }
            double mean = sum / col.length;
            double varSum = 0.0;
            for (double v : col) {
                double diff = Math.clamp(v, low, high) - mean;
                varSum += diff * diff;
            }
            double std = Math.sqrt(Math.max(varSum / col.length, 0.0));
            means[f] = mean;
            stds[f] = std == 0.0 ? 1.0 : std;
        }
        return new ReferenceScaling(means, stds);
    }

    /**
     * Computes each candidate beatmap's maximum content similarity in {@code [0, 1]} against the player's
     * non-failed seed plays. Excluded or unmatched beatmaps retain {@link Double#NaN}.
     *
     * @param table catalog table providing standardized NM features
     * @param playerScores player's stored scores (failed plays are ignored as seeds)
     * @param playedBeatmapIds beatmap IDs excluded when {@code options.excludeAlreadyPlayed()} is {@code true}
     * @param options candidate filtering, feature weighting, and neighbor-cap options
     * @param cancelled optional cooperative cancellation flag
     * @return array indexed by beatmap code with similarities in {@code [0, 1]} or {@link Double#NaN}
     * @throws CancellationException if {@code cancelled} becomes {@code true} during execution
     */
    public static double[] buildSeedSimilarityArray(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            SimilarityOptions options, AtomicBoolean cancelled
    ) {
        return buildSeedSimilarity(table, playerScores, playedBeatmapIds, options, cancelled).similarities();
    }

    /**
     * Computes each candidate beatmap's maximum content similarity in {@code [0, 1]} along with the
     * winning source play attribution ({@link SeedAttribution}).
     *
     * @param table catalog table providing standardized NM features
     * @param playerScores player's stored scores (failed plays are ignored as seeds)
     * @param playedBeatmapIds beatmap IDs excluded when {@code options.excludeAlreadyPlayed()} is {@code true}
     * @param options candidate filtering, feature weighting, and neighbor-cap options
     * @param cancelled optional cooperative cancellation flag
     * @return {@link SeedSimilarityResult} containing per-beatmap similarities and winning seed attribution
     * @throws CancellationException if {@code cancelled} becomes {@code true} during execution
     */
    public static SeedSimilarityResult buildSeedSimilarity(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            SimilarityOptions options, AtomicBoolean cancelled
    ) {
        long startNs = System.nanoTime();
        SimilarityOptions opts = options != null ? options : SimilarityOptions.DEFAULT;
        double[] bestByBm = new double[table.beatmapCount];
        Arrays.fill(bestByBm, Double.NaN);
        int[] matchedSeedIdxByBm = new int[table.beatmapCount];
        Arrays.fill(matchedSeedIdxByBm, -1);

        CollectedSeeds collected = collectSeedPlays(table, playerScores);
        if (collected.plays.length == 0) {
            return new SeedSimilarityResult(bestByBm, new SeedAttribution(matchedSeedIdxByBm, collected.plays));
        }
        int[] seedCodes = collected.beatmapCodes;
        int[] candCodes = collectNmBeatmapCodes(
                table, opts.statusFilter(), buildExcludedMask(table, playedBeatmapIds, opts.excludeAlreadyPlayed()));
        if (candCodes.length == 0) {
            return new SeedSimilarityResult(bestByBm, new SeedAttribution(matchedSeedIdxByBm, collected.plays));
        }

        float[] stdFeatures = table.standardizedNmFeatures();
        float[] weights = resolveWeights(opts.featureWeights());
        ScanInput scanInput = new ScanInput(
                buildWeightedMatrix(stdFeatures, seedCodes, weights), seedCodes.length,
                buildWeightedMatrix(stdFeatures, candCodes, weights), candCodes.length);
        checkCancelled(cancelled);

        double[] bestCandSim = new double[candCodes.length];
        Arrays.fill(bestCandSim, Double.NaN);
        int[] bestCandSeedIdx = new int[candCodes.length];
        Arrays.fill(bestCandSeedIdx, -1);
        ScanOutput scanOutput = new ScanOutput(bestCandSim, bestCandSeedIdx);
        Integer topK = opts.topK();
        if (topK == null || topK >= candCodes.length) {
            scanFullPool(scanInput, scanOutput, cancelled);
        } else {
            scanTopKPerSeed(scanInput, topK, scanOutput, cancelled);
        }
        checkCancelled(cancelled);

        int matched = 0;
        for (int c = 0; c < candCodes.length; c++) {
            if (!Double.isNaN(bestCandSim[c])) {
                int bm = candCodes[c];
                bestByBm[bm] = bestCandSim[c];
                matchedSeedIdxByBm[bm] = bestCandSeedIdx[c];
                matched++;
            }
        }
        if (log.isInfoEnabled()) {
            log.info("Seed similarity ({} seeds x {} candidates -> {} matched): {}ms",
                    seedCodes.length, candCodes.length, matched,
                    String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        }
        return new SeedSimilarityResult(bestByBm, new SeedAttribution(matchedSeedIdxByBm, collected.plays));
    }

    /**
     * Variant-level 10-feature similarity scorer comparing any candidate variant row directly
     * against a specific seed variant row (e.g. a DT variant's mod-adjusted stats rather than NM).
     */
    public static final class SingleVariantScorer {
        private final float s0;
        private final float s1;
        private final float s2;
        private final float s3;
        private final float s4;
        private final float s5;
        private final float s6;
        private final float s7;
        private final float s8;
        private final float s9;
        private final float k0;
        private final float k1;
        private final float k2;
        private final float k3;
        private final float k4;
        private final float k5;
        private final float k6;
        private final float k7;
        private final float k8;
        private final float k9;
        private final boolean[] excludedBm;

        public SingleVariantScorer(
                VariantTable table, int seedRow, Set<String> excludedBeatmapIds,
                Map<String, Double> featureWeights
        ) {
            ReferenceScaling scaling = table.referenceScaling();
            double[] stds = scaling.stds();
            float[] w = resolveWeights(featureWeights);
            this.k0 = (float) (w[0] / stds[0]);
            this.k1 = (float) (w[1] / stds[1]);
            this.k2 = (float) (w[2] / stds[2]);
            this.k3 = (float) (w[3] / stds[3]);
            this.k4 = (float) (w[4] / stds[4]);
            this.k5 = (float) (w[5] / stds[5]);
            this.k6 = (float) (w[6] / stds[6]);
            this.k7 = (float) (w[7] / stds[7]);
            this.k8 = (float) (w[8] / stds[8]);
            this.k9 = (float) (w[9] / stds[9]);
            this.s0 = cleanFloat(table.starRating[seedRow]);
            this.s1 = cleanFloat(table.bpm[seedRow]);
            this.s2 = cleanFloat(table.lengthSeconds[seedRow]);
            this.s3 = (float) table.objectCount[seedRow];
            this.s4 = cleanFloat(table.ar[seedRow]);
            this.s5 = cleanFloat(table.od[seedRow]);
            this.s6 = cleanFloat(table.circleSize[seedRow]);
            this.s7 = cleanFloat(table.ppAim[seedRow]);
            this.s8 = cleanFloat(table.ppSpeed[seedRow]);
            this.s9 = cleanFloat(table.ppAcc[seedRow]);

            boolean[] mask = new boolean[table.beatmapCount];
            if (excludedBeatmapIds != null) {
                for (String id : excludedBeatmapIds) {
                    Integer code = table.beatmapCodeById.get(id);
                    if (code != null) {
                        mask[code] = true;
                    }
                }
            }
            mask[table.beatmapCodes[seedRow]] = true;
            this.excludedBm = mask;
        }

        public boolean isExcluded(int beatmapCode) {
            return excludedBm[beatmapCode];
        }

        public double scoreRow(VariantTable table, int row) {
            float d0 = (cleanFloat(table.starRating[row]) - s0) * k0;
            float d1 = (cleanFloat(table.bpm[row]) - s1) * k1;
            float d2 = (cleanFloat(table.lengthSeconds[row]) - s2) * k2;
            float d3 = ((float) table.objectCount[row] - s3) * k3;
            float d4 = (cleanFloat(table.ar[row]) - s4) * k4;
            float d5 = (cleanFloat(table.od[row]) - s5) * k5;
            float d6 = (cleanFloat(table.circleSize[row]) - s6) * k6;
            float d7 = (cleanFloat(table.ppAim[row]) - s7) * k7;
            float d8 = (cleanFloat(table.ppSpeed[row]) - s8) * k8;
            float d9 = (cleanFloat(table.ppAcc[row]) - s9) * k9;
            float sq = d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4
                    + d5 * d5 + d6 * d6 + d7 * d7 + d8 * d8 + d9 * d9;
            return squaredDistanceToSimilarity(sq);
        }

        private static float cleanFloat(float v) {
            return Float.isFinite(v) ? v : 0f;
        }
    }

    /**
     * Builds a constant {@link SeedAttribution} attributing every beatmap to the given single seed variant.
     */
    public static SeedAttribution buildSingleSeedAttribution(VariantTable table, int seedCode, String seedMods) {
        String displayMods = (seedMods == null || seedMods.isBlank()) ? "NM" : seedMods;
        MatchedPlay seedPlay = new MatchedPlay(
                table.beatmapIds[seedCode], null, table.titles[seedCode], table.artists[seedCode],
                table.versions[seedCode], displayMods, SOURCE_SEED_MAP);
        int[] idx = new int[table.beatmapCount];
        Arrays.fill(idx, 0);
        return new SeedAttribution(idx, new MatchedPlay[]{seedPlay});
    }

    /**
     * Convenience wrapper returning matched similarities keyed by beatmap ID string (used by unit tests).
     *
     * @param table catalog table
     * @param playerScores player's stored scores
     * @param playedBeatmapIds beatmap IDs excluded when {@code options.excludeAlreadyPlayed()} is {@code true}
     * @param options candidate filtering, feature weighting, and neighbor-cap options
     * @return map of beatmap ID to best similarity in {@code [0, 1]}
     */
    public static Map<String, Double> buildSeedSimilarityMap(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            SimilarityOptions options
    ) {
        double[] arr = buildSeedSimilarityArray(table, playerScores, playedBeatmapIds, options, null);
        Map<String, Double> out = new HashMap<>();
        for (int bm = 0; bm < arr.length; bm++) {
            if (!Double.isNaN(arr[bm])) {
                out.put(table.beatmapIds[bm], arr[bm]);
            }
        }
        return out;
    }

    private static final class CollectedSeeds {
        final int[] beatmapCodes;
        final MatchedPlay[] plays;

        CollectedSeeds(int[] beatmapCodes, MatchedPlay[] plays) {
            this.beatmapCodes = beatmapCodes;
            this.plays = plays;
        }
    }

    private static final class ScanInput {
        final float[] seedVecs;
        final int seedCount;
        final float[] candVecs;
        final int candCount;

        ScanInput(float[] seedVecs, int seedCount, float[] candVecs, int candCount) {
            this.seedVecs = seedVecs;
            this.seedCount = seedCount;
            this.candVecs = candVecs;
            this.candCount = candCount;
        }
    }

    private static final class ScanOutput {
        final double[] bestCandSim;
        final int[] bestCandSeedIdx;

        ScanOutput(double[] bestCandSim, int[] bestCandSeedIdx) {
            this.bestCandSim = bestCandSim;
            this.bestCandSeedIdx = bestCandSeedIdx;
        }
    }

    private static CollectedSeeds collectSeedPlays(VariantTable table, List<ScoreRepository.PlayerScore> scores) {
        TreeMap<String, ScoreRepository.PlayerScore> bestScoreById = new TreeMap<>();
        for (ScoreRepository.PlayerScore score : scores) {
            if (!score.isFail() && score.beatmapId() != null) {
                bestScoreById.merge(score.beatmapId(), score, ContentSimilarity::preferSeedScore);
            }
        }
        int[] codes = new int[bestScoreById.size()];
        MatchedPlay[] plays = new MatchedPlay[bestScoreById.size()];
        int count = 0;
        for (Map.Entry<String, ScoreRepository.PlayerScore> entry : bestScoreById.entrySet()) {
            Integer code = table.beatmapCodeById.get(entry.getKey());
            if (code != null && table.nmRowByBeatmapCode[code] >= 0) {
                codes[count] = code;
                plays[count] = toMatchedPlay(table, code, entry.getKey(), entry.getValue());
                count++;
            }
        }
        return new CollectedSeeds(Arrays.copyOf(codes, count), Arrays.copyOf(plays, count));
    }

    private static MatchedPlay toMatchedPlay(
            VariantTable table, int code, String beatmapId, ScoreRepository.PlayerScore score
    ) {
        String source = AbilityMath.isTopSource(score.source()) ? SOURCE_TOP_PLAY : SOURCE_RECENT_PLAY;
        return new MatchedPlay(
                beatmapId,
                score.scoreId(),
                VariantTable.nonNull(table.titles[code]),
                VariantTable.nonNull(table.artists[code]),
                VariantTable.nonNull(table.versions[code]),
                safeCanonicalMods(score.mods()),
                source
        );
    }

    private static ScoreRepository.PlayerScore preferSeedScore(
            ScoreRepository.PlayerScore current, ScoreRepository.PlayerScore candidate
    ) {
        boolean currTop = AbilityMath.isTopSource(current.source());
        boolean candTop = AbilityMath.isTopSource(candidate.source());
        if (currTop != candTop) {
            return candTop ? candidate : current;
        }
        double currPp = current.pp() != null ? current.pp() : -1.0;
        double candPp = candidate.pp() != null ? candidate.pp() : -1.0;
        return candPp > currPp ? candidate : current;
    }

    private static String safeCanonicalMods(String rawMods) {
        if (rawMods == null || rawMods.isBlank()) {
            return "NM";
        }
        try {
            return Mods.canonicalizeMods(rawMods);
        } catch (IllegalArgumentException _) {
            return "NM";
        }
    }

    private static boolean[] buildExcludedMask(VariantTable table, Set<String> playedIds, boolean excludePlayed) {
        if (!excludePlayed || playedIds == null || playedIds.isEmpty()) {
            return new boolean[0];
        }
        boolean[] excluded = new boolean[table.beatmapCount];
        for (String id : playedIds) {
            Integer code = table.beatmapCodeById.get(id);
            if (code != null) {
                excluded[code] = true;
            }
        }
        return excluded;
    }

    private static float[] resolveWeights(Map<String, Double> featureWeights) {
        float[] weights = new float[NUM_FEATURES];
        for (int f = 0; f < NUM_FEATURES; f++) {
            Double w = featureWeights != null ? featureWeights.get(SIMILARITY_FEATURES.get(f)) : null;
            weights[f] = w != null ? w.floatValue() : 1.0f;
        }
        return weights;
    }

    private static void scanFullPool(ScanInput input, ScanOutput output, AtomicBoolean cancelled) {
        float[] seedVecs = input.seedVecs;
        int seedCount = input.seedCount;
        float[] candVecs = input.candVecs;
        int candCount = input.candCount;
        double[] bestCandSim = output.bestCandSim;
        int[] bestCandSeedIdx = output.bestCandSeedIdx;

        int numChunks = (candCount + CHUNK_SIZE - 1) / CHUNK_SIZE;
        IntStream.range(0, numChunks).parallel().forEach(chunk -> {
            if (isCancelled(cancelled)) {
                return;
            }
            int start = chunk * CHUNK_SIZE;
            int end = Math.min(candCount, start + CHUNK_SIZE);
            for (int c = start; c < end; c++) {
                int candBase = c * NUM_FEATURES;
                float minSq = Float.POSITIVE_INFINITY;
                int bestSeed = -1;
                for (int s = 0; s < seedCount; s++) {
                    float sq = squaredDistance10(seedVecs, s * NUM_FEATURES, candVecs, candBase);
                    if (sq < minSq) {
                        minSq = sq;
                        bestSeed = s;
                    }
                }
                bestCandSim[c] = squaredDistanceToSimilarity(minSq);
                bestCandSeedIdx[c] = bestSeed;
            }
        });
    }

    private static void scanTopKPerSeed(ScanInput input, int topK, ScanOutput output, AtomicBoolean cancelled) {
        float[] seedVecs = input.seedVecs;
        int seedCount = input.seedCount;
        float[] candVecs = input.candVecs;
        int candCount = input.candCount;
        double[] bestCandSim = output.bestCandSim;
        int[] bestCandSeedIdx = output.bestCandSeedIdx;

        int k = Math.min(topK, candCount);
        TopKMaxHeap[] heaps = new TopKMaxHeap[seedCount];
        IntStream.range(0, seedCount).parallel().forEach(s -> {
            if (isCancelled(cancelled)) {
                return;
            }
            int seedBase = s * NUM_FEATURES;
            TopKMaxHeap heap = new TopKMaxHeap(k);
            for (int c = 0; c < candCount; c++) {
                heap.offer(c, squaredDistance10(candVecs, c * NUM_FEATURES, seedVecs, seedBase));
            }
            heaps[s] = heap;
        });
        checkCancelled(cancelled);
        for (int s = 0; s < heaps.length; s++) {
            TopKMaxHeap heap = heaps[s];
            for (int i = 0; i < heap.size; i++) {
                double sim = squaredDistanceToSimilarity(heap.distSq[i]);
                int candIdx = heap.candidateIdx[i];
                if (Double.isNaN(bestCandSim[candIdx]) || sim > bestCandSim[candIdx]) {
                    bestCandSim[candIdx] = sim;
                    bestCandSeedIdx[candIdx] = s;
                }
            }
        }
    }

    // Manually unrolled 10-D squared Euclidean distance eliminates loop bounds checks in the hot inner loop.
    private static float squaredDistance10(float[] left, int leftBase, float[] right, int rightBase) {
        float d0 = left[leftBase] - right[rightBase];
        float d1 = left[leftBase + 1] - right[rightBase + 1];
        float d2 = left[leftBase + 2] - right[rightBase + 2];
        float d3 = left[leftBase + 3] - right[rightBase + 3];
        float d4 = left[leftBase + 4] - right[rightBase + 4];
        float d5 = left[leftBase + 5] - right[rightBase + 5];
        float d6 = left[leftBase + 6] - right[rightBase + 6];
        float d7 = left[leftBase + 7] - right[rightBase + 7];
        float d8 = left[leftBase + 8] - right[rightBase + 8];
        float d9 = left[leftBase + 9] - right[rightBase + 9];
        return d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4
                + d5 * d5 + d6 * d6 + d7 * d7 + d8 * d8 + d9 * d9;
    }

    private static double squaredDistanceToSimilarity(float distSq) {
        return 1.0 / (1.0 + Math.sqrt(Math.max(distSq, 0.0)));
    }

    /** Fixed-capacity primitive max-heap keeping the {@code k} smallest squared distances. */
    private static final class TopKMaxHeap {
        final float[] distSq;
        final int[] candidateIdx;
        int size = 0;

        TopKMaxHeap(int capacity) {
            this.distSq = new float[capacity];
            this.candidateIdx = new int[capacity];
        }

        void offer(int candIdx, float sq) {
            if (size < distSq.length) {
                distSq[size] = sq;
                candidateIdx[size] = candIdx;
                siftUp(size++);
            } else if (sq < distSq[0]) {
                distSq[0] = sq;
                candidateIdx[0] = candIdx;
                siftDown(0);
            }
        }

        private void siftUp(int idx) {
            while (idx > 0) {
                int parent = (idx - 1) >>> 1;
                if (distSq[parent] >= distSq[idx]) {
                    break;
                }
                swap(parent, idx);
                idx = parent;
            }
        }

        private void siftDown(int idx) {
            int left = (idx << 1) + 1;
            while (left < size) {
                int right = left + 1;
                int largest = (right < size && distSq[right] > distSq[left]) ? right : left;
                if (distSq[idx] >= distSq[largest]) {
                    break;
                }
                swap(idx, largest);
                idx = largest;
                left = (idx << 1) + 1;
            }
        }

        private void swap(int a, int b) {
            float tmpSq = distSq[a];
            distSq[a] = distSq[b];
            distSq[b] = tmpSq;
            int tmpIdx = candidateIdx[a];
            candidateIdx[a] = candidateIdx[b];
            candidateIdx[b] = tmpIdx;
        }
    }

    private static int[] collectNmBeatmapCodes(VariantTable table, String statusFilter, boolean[] excludedMask) {
        int statusCode = -1;
        if (statusFilter != null && !"all".equals(statusFilter)) {
            statusCode = Arrays.asList(table.statusNames).indexOf(statusFilter);
            if (statusCode < 0) {
                return new int[0];
            }
        }
        int[] nmRows = table.nmRowByBeatmapCode;
        byte[] statuses = table.statusCodes;
        int[] matched = new int[table.beatmapCount];
        int count = 0;
        for (int bm = 0; bm < table.beatmapCount; bm++) {
            int nmRow = nmRows[bm];
            if (nmRow >= 0 && (excludedMask == null || excludedMask.length == 0 || !excludedMask[bm]) && (statusCode < 0 || Byte.toUnsignedInt(statuses[nmRow]) == statusCode)) {
                matched[count++] = bm;
            }
        }
        return Arrays.copyOf(matched, count);
    }

    private static double[][] extractFeatureColumns(VariantTable table, int[] bmCodes) {
        double[][] cols = new double[NUM_FEATURES][bmCodes.length];
        int[] nmRows = table.nmRowByBeatmapCode;
        for (int i = 0; i < bmCodes.length; i++) {
            int row = nmRows[bmCodes[i]];
            cols[0][i] = clean(table.starRating[row]);
            cols[1][i] = clean(table.bpm[row]);
            cols[2][i] = clean(table.lengthSeconds[row]);
            cols[3][i] = table.objectCount[row];
            cols[4][i] = clean(table.ar[row]);
            cols[5][i] = clean(table.od[row]);
            cols[6][i] = clean(table.circleSize[row]);
            cols[7][i] = clean(table.ppAim[row]);
            cols[8][i] = clean(table.ppSpeed[row]);
            cols[9][i] = clean(table.ppAcc[row]);
        }
        return cols;
    }

    private static float[] buildWeightedMatrix(float[] stdFeatures, int[] bmCodes, float[] w) {
        float[] out = new float[bmCodes.length * NUM_FEATURES];
        float w0 = w[0];
        float w1 = w[1];
        float w2 = w[2];
        float w3 = w[3];
        float w4 = w[4];
        float w5 = w[5];
        float w6 = w[6];
        float w7 = w[7];
        float w8 = w[8];
        float w9 = w[9];
        for (int i = 0; i < bmCodes.length; i++) {
            int src = bmCodes[i] * NUM_FEATURES;
            int dst = i * NUM_FEATURES;
            out[dst]     = stdFeatures[src]     * w0;
            out[dst + 1] = stdFeatures[src + 1] * w1;
            out[dst + 2] = stdFeatures[src + 2] * w2;
            out[dst + 3] = stdFeatures[src + 3] * w3;
            out[dst + 4] = stdFeatures[src + 4] * w4;
            out[dst + 5] = stdFeatures[src + 5] * w5;
            out[dst + 6] = stdFeatures[src + 6] * w6;
            out[dst + 7] = stdFeatures[src + 7] * w7;
            out[dst + 8] = stdFeatures[src + 8] * w8;
            out[dst + 9] = stdFeatures[src + 9] * w9;
        }
        return out;
    }

    private static double clean(float value) {
        return Float.isFinite(value) ? value : 0.0;
    }

    private static double linearPercentile(double[] sorted, double percentile) {
        if (sorted.length == 1) {
            return sorted[0];
        }
        double idx = (percentile / 100.0) * (sorted.length - 1);
        int low = (int) Math.floor(idx);
        int high = (int) Math.ceil(idx);
        return low == high ? sorted[low] : sorted[low] + (idx - low) * (sorted[high] - sorted[low]);
    }

    static boolean isCancelled(AtomicBoolean cancelled) {
        return cancelled != null && cancelled.get();
    }

    static void checkCancelled(AtomicBoolean cancelled) {
        if (isCancelled(cancelled)) {
            throw new CancellationException();
        }
    }

    /** Cooperative cancellation signal thrown when a client cancels an in-flight recommendation run. */
    public static final class CancellationException extends RuntimeException {
        /** Creates a cancellation exception. */
        public CancellationException() {
            super("Recommendation cancelled");
        }
    }
}
