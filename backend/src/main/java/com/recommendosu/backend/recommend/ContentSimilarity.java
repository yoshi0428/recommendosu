package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;

import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * 10-feature content similarity using winsorized {@code float32} NM features and
 * zero-copy candidate streaming against L1-resident SoA seed vectors for AVX2 auto-vectorization.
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

    /** Configuration controlling candidate filtering and feature weighting. */
    public record SimilarityOptions(
            Map<String, Double> featureWeights,
            boolean excludeAlreadyPlayed,
            Set<String> allowedStatuses
    ) {
        public static final SimilarityOptions DEFAULT = new SimilarityOptions(null, true, null);
    }

    /**
     * Compact attribution lookup mapping each catalog beatmap code to its highest-similarity seed play
     * ({@code null} index array in single-seed mode, {@code short[]} otherwise).
     */
    public static final class SeedAttribution {
        private final short[] matchedSeedShortByBm;
        private final int beatmapCount;
        private final MatchedPlay[] seeds;

        public SeedAttribution(short[] matchedSeedShortByBm, MatchedPlay[] seeds) {
            this.matchedSeedShortByBm = matchedSeedShortByBm;
            this.beatmapCount = matchedSeedShortByBm != null ? matchedSeedShortByBm.length : 0;
            this.seeds = seeds;
        }

        private SeedAttribution(int beatmapCount, MatchedPlay singleSeed) {
            this.matchedSeedShortByBm = null;
            this.beatmapCount = beatmapCount;
            this.seeds = new MatchedPlay[]{singleSeed};
        }

        public static SeedAttribution singleSeed(int beatmapCount, MatchedPlay seed) {
            return new SeedAttribution(beatmapCount, seed);
        }

        public MatchedPlay[] seeds() {
            return seeds;
        }

        public long estimatedBytes() {
            long idxBytes = matchedSeedShortByBm != null ? matchedSeedShortByBm.length * 2L : 0L;
            return idxBytes + seeds.length * 160L + 64L;
        }

        public MatchedPlay forBeatmapCode(int bmCode) {
            if (bmCode < 0 || bmCode >= beatmapCount) {
                return null;
            }
            if (matchedSeedShortByBm == null) {
                return seeds.length == 1 ? seeds[0] : null;
            }
            int idx = matchedSeedShortByBm[bmCode];
            return (idx >= 0 && idx < seeds.length) ? seeds[idx] : null;
        }
    }

    /** Combined per-beatmap maximum similarity and winning seed attribution. */
    public record SeedSimilarityResult(double[] similarities, SeedAttribution attribution) {
        @Override
        public boolean equals(Object o) {
            return o instanceof SeedSimilarityResult(double[] otherSimilarities, SeedAttribution otherAttribution)
                    && Arrays.equals(similarities, otherSimilarities)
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

    /** Per-feature winsorized mean and standard deviation across all catalog NM variants. */
    public record ReferenceScaling(double[] means, double[] stds) {
        @Override
        public boolean equals(Object o) {
            return o instanceof ReferenceScaling(double[] otherMeans, double[] otherStds)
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

    /** Computes catalog-wide winsorized scaling parameters over all NoMod beatmaps in {@code table}. */
    public static ReferenceScaling computeReferenceScaling(VariantTable table) {
        int[] nmCodes = collectNmBeatmapCodes(table, null, null, null);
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
            out[base]     = (float) ((clean(table.starRating[row])       - means[0]) / stds[0]);
            out[base + 1] = (float) ((clean(table.baseBpm[bm])           - means[1]) / stds[1]);
            out[base + 2] = (float) ((clean(table.baseLengthSeconds[bm]) - means[2]) / stds[2]);
            out[base + 3] = (float) ((table.objectCount[bm]              - means[3]) / stds[3]);
            out[base + 4] = (float) ((clean(table.baseAr[bm])            - means[4]) / stds[4]);
            out[base + 5] = (float) ((clean(table.baseOd[bm])            - means[5]) / stds[5]);
            out[base + 6] = (float) ((clean(table.baseCircleSize[bm])    - means[6]) / stds[6]);
            out[base + 7] = (float) ((clean(table.ppAim[row])            - means[7]) / stds[7]);
            out[base + 8] = (float) ((clean(table.ppSpeed[row])          - means[8]) / stds[8]);
            out[base + 9] = (float) ((clean(table.ppAcc[row])            - means[9]) / stds[9]);
        }
        return out;
    }

    /**
     * Computes mean and population standard deviation per feature after clamping observations to the
     * {@code [0.1, 99.9]} percentile range so extreme gimmick maps do not squash normal maps together.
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

    /** Computes each candidate beatmap's maximum content similarity in {@code [0, 1]} along with attribution. */
    public static SeedSimilarityResult buildSeedSimilarity(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            SimilarityOptions options, AtomicBoolean cancelled
    ) {
        return buildSeedSimilarity(table, playerScores, playedBeatmapIds, options, null, cancelled);
    }

    /**
     * Computes each candidate beatmap's maximum content similarity in {@code [0, 1]} along with
     * winning source play attribution, optionally restricting the scan to {@code eligibleMask}.
     */
    public static SeedSimilarityResult buildSeedSimilarity(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            SimilarityOptions options, boolean[] eligibleMask, AtomicBoolean cancelled
    ) {
        long startNs = System.nanoTime();
        SimilarityOptions opts = options != null ? options : SimilarityOptions.DEFAULT;
        double[] bestByBm = new double[table.beatmapCount];
        Arrays.fill(bestByBm, Double.NaN);

        CollectedSeeds collected = collectSeedPlays(table, playerScores);
        if (collected.plays.length == 0) {
            return new SeedSimilarityResult(bestByBm, emptyAttribution(table.beatmapCount, collected.plays));
        }
        int[] seedCodes = collected.beatmapCodes;
        int[] candCodes = collectNmBeatmapCodes(
                table,
                opts.allowedStatuses(),
                buildExcludedMask(table, playedBeatmapIds, opts.excludeAlreadyPlayed()),
                eligibleMask);
        if (candCodes.length == 0) {
            return new SeedSimilarityResult(bestByBm, emptyAttribution(table.beatmapCount, collected.plays));
        }

        float[] stdFeatures = table.standardizedNmFeatures();
        float[] weights = resolveWeights(opts.featureWeights());
        SeedSoA seedSoA = buildSeedSoA(stdFeatures, seedCodes, weights);
        checkCancelled(cancelled);

        short[] matchedShort = filledShorts(table.beatmapCount, (short) -1);
        scanFullPool(stdFeatures, weights, seedSoA, candCodes, new ScanTarget(bestByBm, matchedShort), cancelled);
        checkCancelled(cancelled);

        if (log.isInfoEnabled()) {
            log.info("Seed similarity ({} seeds x {} candidates): {}ms",
                    seedCodes.length, candCodes.length,
                    String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        }
        return new SeedSimilarityResult(bestByBm, new SeedAttribution(matchedShort, collected.plays));
    }

    private static SeedAttribution emptyAttribution(int beatmapCount, MatchedPlay[] plays) {
        return new SeedAttribution(filledShorts(beatmapCount, (short) -1), plays);
    }

    private static short[] filledShorts(int len, short val) {
        short[] arr = new short[len];
        Arrays.fill(arr, val);
        return arr;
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
            int seedBm = table.beatmapCode(seedRow);
            int seedMod = Byte.toUnsignedInt(table.modCodes[seedRow]);
            this.s0 = cleanFloat(table.starRating[seedRow]);
            this.s1 = cleanFloat(table.bpmFor(seedBm, seedMod));
            this.s2 = cleanFloat(table.lengthSecondsFor(seedBm, seedMod));
            this.s3 = (float) table.objectCount[seedBm];
            this.s4 = cleanFloat(table.arFor(seedBm, seedMod));
            this.s5 = cleanFloat(table.odFor(seedBm, seedMod));
            this.s6 = cleanFloat(table.circleSizeFor(seedBm, seedMod));
            this.s7 = cleanFloat(table.ppAim[seedRow]);
            this.s8 = cleanFloat(table.ppSpeed[seedRow]);
            this.s9 = cleanFloat(table.ppAcc[seedRow]);

            boolean[] mask = table.beatmapMaskForIds(excludedBeatmapIds);
            mask[seedBm] = true;
            this.excludedBm = mask;
        }

        public boolean isExcluded(int beatmapCode) {
            return excludedBm[beatmapCode];
        }

        public double scoreRow(VariantTable table, int row) {
            int bm = table.beatmapCode(row);
            int mod = Byte.toUnsignedInt(table.modCodes[row]);
            float d0 = (cleanFloat(table.starRating[row]) - s0) * k0;
            float d1 = (cleanFloat(table.bpmFor(bm, mod)) - s1) * k1;
            float d2 = (cleanFloat(table.lengthSecondsFor(bm, mod)) - s2) * k2;
            float d3 = ((float) table.objectCount[bm] - s3) * k3;
            float d4 = (cleanFloat(table.arFor(bm, mod)) - s4) * k4;
            float d5 = (cleanFloat(table.odFor(bm, mod)) - s5) * k5;
            float d6 = (cleanFloat(table.circleSizeFor(bm, mod)) - s6) * k6;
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
     * Builds a 0-byte-array constant {@link SeedAttribution} attributing every beatmap to the given single seed variant.
     */
    public static SeedAttribution buildSingleSeedAttribution(VariantTable table, int seedCode, String seedMods) {
        String displayMods = (seedMods == null || seedMods.isBlank()) ? "NM" : seedMods;
        MatchedPlay seedPlay = new MatchedPlay(
                table.beatmapId(seedCode), null, table.title(seedCode), table.artist(seedCode),
                table.version(seedCode), displayMods, SOURCE_SEED_MAP);
        return SeedAttribution.singleSeed(table.beatmapCount, seedPlay);
    }

    private static final class CollectedSeeds {
        final int[] beatmapCodes;
        final MatchedPlay[] plays;

        CollectedSeeds(int[] beatmapCodes, MatchedPlay[] plays) {
            this.beatmapCodes = beatmapCodes;
            this.plays = plays;
        }
    }

    /** Structure-of-Arrays weighted seed feature vectors (~16 KB for 400 seeds, fits in L1d for AVX2 SuperWord). */
    private static final class SeedSoA {
        final int count;
        final float[] f0;
        final float[] f1;
        final float[] f2;
        final float[] f3;
        final float[] f4;
        final float[] f5;
        final float[] f6;
        final float[] f7;
        final float[] f8;
        final float[] f9;

        SeedSoA(int count) {
            this.count = count;
            this.f0 = new float[count];
            this.f1 = new float[count];
            this.f2 = new float[count];
            this.f3 = new float[count];
            this.f4 = new float[count];
            this.f5 = new float[count];
            this.f6 = new float[count];
            this.f7 = new float[count];
            this.f8 = new float[count];
            this.f9 = new float[count];
        }
    }

    private static final class ScanTarget {
        final double[] bestByBm;
        final short[] matchedShort;

        ScanTarget(double[] bestByBm, short[] matchedShort) {
            this.bestByBm = bestByBm;
            this.matchedShort = matchedShort;
        }
    }

    private static SeedSoA buildSeedSoA(float[] stdFeatures, int[] seedCodes, float[] w) {
        SeedSoA soa = new SeedSoA(seedCodes.length);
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
        for (int s = 0; s < seedCodes.length; s++) {
            int base = seedCodes[s] * NUM_FEATURES;
            soa.f0[s] = stdFeatures[base]     * w0;
            soa.f1[s] = stdFeatures[base + 1] * w1;
            soa.f2[s] = stdFeatures[base + 2] * w2;
            soa.f3[s] = stdFeatures[base + 3] * w3;
            soa.f4[s] = stdFeatures[base + 4] * w4;
            soa.f5[s] = stdFeatures[base + 5] * w5;
            soa.f6[s] = stdFeatures[base + 6] * w6;
            soa.f7[s] = stdFeatures[base + 7] * w7;
            soa.f8[s] = stdFeatures[base + 8] * w8;
            soa.f9[s] = stdFeatures[base + 9] * w9;
        }
        return soa;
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
            int code = table.beatmapCodeOf(entry.getKey());
            if (code >= 0 && table.nmRowByBeatmapCode[code] >= 0) {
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
                table.title(code),
                table.artist(code),
                table.version(code),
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
        return table.beatmapMaskForIds(playedIds);
    }

    private static float[] resolveWeights(Map<String, Double> featureWeights) {
        float[] weights = new float[NUM_FEATURES];
        for (int f = 0; f < NUM_FEATURES; f++) {
            Double w = featureWeights != null ? featureWeights.get(SIMILARITY_FEATURES.get(f)) : null;
            weights[f] = w != null ? w.floatValue() : 1.0f;
        }
        return weights;
    }

    private static void scanFullPool(
            float[] stdFeatures, float[] w, SeedSoA seeds, int[] candCodes,
            ScanTarget target, AtomicBoolean cancelled
    ) {
        int candCount = candCodes.length;
        int numChunks = (candCount + CHUNK_SIZE - 1) / CHUNK_SIZE;
        IntStream.range(0, numChunks).parallel().forEach(chunk -> {
            if (isCancelled(cancelled)) {
                return;
            }
            int start = chunk * CHUNK_SIZE;
            int end = Math.min(candCount, start + CHUNK_SIZE);
            scanFullPoolChunk(stdFeatures, w, seeds, candCodes, start, end, target);
        });
    }

    private static void scanFullPoolChunk(
            float[] stdFeatures, float[] w, SeedSoA seeds, int[] candCodes,
            int start, int end, ScanTarget target
    ) {
        int seedCount = seeds.count;
        float[] sqDists = new float[seedCount];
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

        for (int c = start; c < end; c++) {
            int bm = candCodes[c];
            int base = bm * NUM_FEATURES;
            computeSeedDistancesVectorized(
                    stdFeatures[base] * w0, stdFeatures[base + 1] * w1, stdFeatures[base + 2] * w2,
                    stdFeatures[base + 3] * w3, stdFeatures[base + 4] * w4, stdFeatures[base + 5] * w5,
                    stdFeatures[base + 6] * w6, stdFeatures[base + 7] * w7, stdFeatures[base + 8] * w8,
                    stdFeatures[base + 9] * w9, seeds, sqDists);
            int bestSeed = argMin(sqDists, seedCount);
            target.bestByBm[bm] = squaredDistanceToSimilarity(sqDists[bestSeed]);
            target.matchedShort[bm] = bestSeed <= Short.MAX_VALUE ? (short) bestSeed : -1;
        }
    }

    /** Unit-stride, branchless inner loop over SoA seed columns so HotSpot C2 auto-vectorizes with AVX2. */
    @SuppressWarnings("java:S107")
    private static void computeSeedDistancesVectorized(
            float c0, float c1, float c2, float c3, float c4,
            float c5, float c6, float c7, float c8, float c9,
            SeedSoA seeds, float[] sqDists
    ) {
        float[] s0 = seeds.f0;
        float[] s1 = seeds.f1;
        float[] s2 = seeds.f2;
        float[] s3 = seeds.f3;
        float[] s4 = seeds.f4;
        float[] s5 = seeds.f5;
        float[] s6 = seeds.f6;
        float[] s7 = seeds.f7;
        float[] s8 = seeds.f8;
        float[] s9 = seeds.f9;
        int n = seeds.count;
        for (int s = 0; s < n; s++) {
            float d0 = c0 - s0[s];
            float d1 = c1 - s1[s];
            float d2 = c2 - s2[s];
            float d3 = c3 - s3[s];
            float d4 = c4 - s4[s];
            float d5 = c5 - s5[s];
            float d6 = c6 - s6[s];
            float d7 = c7 - s7[s];
            float d8 = c8 - s8[s];
            float d9 = c9 - s9[s];
            sqDists[s] = d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4
                    + d5 * d5 + d6 * d6 + d7 * d7 + d8 * d8 + d9 * d9;
        }
    }

    private static int argMin(float[] arr, int len) {
        float minSq = arr[0];
        int bestIdx = 0;
        for (int s = 1; s < len; s++) {
            if (arr[s] < minSq) {
                minSq = arr[s];
                bestIdx = s;
            }
        }
        return bestIdx;
    }

    private static double squaredDistanceToSimilarity(float distSq) {
        return 1.0 / (1.0 + Math.sqrt(Math.max(distSq, 0.0)));
    }

    private static boolean hasAnyTrue(boolean[] mask) {
        for (boolean allowed : mask) {
            if (allowed) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCandidateBeatmap(
            int bm, int nmRow, boolean[] eligibleMask, boolean[] excludedMask, boolean[] statusMask, byte[] statuses
    ) {
        if (nmRow < 0) {
            return false;
        }
        if (eligibleMask != null && !eligibleMask[bm]) {
            return false;
        }
        if (excludedMask != null && excludedMask.length > 0 && excludedMask[bm]) {
            return false;
        }
        return statusMask == null || statusMask[Byte.toUnsignedInt(statuses[bm])];
    }

    private static int[] collectNmBeatmapCodes(
            VariantTable table, Set<String> allowedStatuses, boolean[] excludedMask, boolean[] eligibleMask
    ) {
        boolean[] statusMask = allowedStatuses != null ? table.statusMaskFor(allowedStatuses) : null;
        if (statusMask != null && !hasAnyTrue(statusMask)) {
            return new int[0];
        }
        int[] nmRows = table.nmRowByBeatmapCode;
        byte[] statuses = table.statusCodes;
        int[] matched = new int[table.beatmapCount];
        int count = 0;
        for (int bm = 0; bm < table.beatmapCount; bm++) {
            if (isCandidateBeatmap(bm, nmRows[bm], eligibleMask, excludedMask, statusMask, statuses)) {
                matched[count++] = bm;
            }
        }
        return Arrays.copyOf(matched, count);
    }

    private static double[][] extractFeatureColumns(VariantTable table, int[] bmCodes) {
        double[][] cols = new double[NUM_FEATURES][bmCodes.length];
        int[] nmRows = table.nmRowByBeatmapCode;
        for (int i = 0; i < bmCodes.length; i++) {
            int bm = bmCodes[i];
            int row = nmRows[bm];
            cols[0][i] = clean(table.starRating[row]);
            cols[1][i] = clean(table.baseBpm[bm]);
            cols[2][i] = clean(table.baseLengthSeconds[bm]);
            cols[3][i] = table.objectCount[bm];
            cols[4][i] = clean(table.baseAr[bm]);
            cols[5][i] = clean(table.baseOd[bm]);
            cols[6][i] = clean(table.baseCircleSize[bm]);
            cols[7][i] = clean(table.ppAim[row]);
            cols[8][i] = clean(table.ppSpeed[row]);
            cols[9][i] = clean(table.ppAcc[row]);
        }
        return cols;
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
