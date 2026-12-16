package com.recommendosu.backend.core;

import com.recommendosu.backend.repository.ScoreRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.NonNull;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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

    private ContentSimilarity() {}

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

    static float[] computeStandardizedNmFeatures(VariantTable table) {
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
     * @param playedBeatmapIds beatmap IDs excluded when {@code excludeAlreadyPlayed} is {@code true}
     * @param topK optional per-seed nearest-neighbor cap ({@code null} scans all candidates)
     * @param featureWeights optional per-feature weight overrides (defaults to {@code 1.0} per missing key)
     * @param excludeAlreadyPlayed whether to mask out beatmaps in {@code playedBeatmapIds}
     * @param statusFilter optional beatmap status ({@code "ranked"}, {@code "loved"}, or {@code null}/{@code "all"})
     * @param cancelled optional cooperative cancellation flag
     * @return array indexed by beatmap code with similarities in {@code [0, 1]} or {@link Double#NaN}
     * @throws CancellationException if {@code cancelled} becomes {@code true} during execution
     */
    public static double[] buildSeedSimilarityArray(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            Integer topK, Map<String, Double> featureWeights, boolean excludeAlreadyPlayed,
            String statusFilter, AtomicBoolean cancelled
    ) {
        long startNs = System.nanoTime();
        double[] bestByBm = new double[table.beatmapCount];
        Arrays.fill(bestByBm, Double.NaN);

        int[] seedCodes = collectSeedBeatmapCodes(table, playerScores);
        if (seedCodes.length == 0) {
            return bestByBm;
        }
        int[] candCodes = collectNmBeatmapCodes(table, statusFilter, buildExcludedMask(table, playedBeatmapIds, excludeAlreadyPlayed));
        if (candCodes.length == 0) {
            return bestByBm;
        }

        float[] stdFeatures = table.standardizedNmFeatures();
        float[] weights = resolveWeights(featureWeights);
        float[] seedVecs = buildWeightedMatrix(stdFeatures, seedCodes, weights);
        float[] candVecs = buildWeightedMatrix(stdFeatures, candCodes, weights);
        checkCancelled(cancelled);

        double[] bestCandSim = new double[candCodes.length];
        Arrays.fill(bestCandSim, Double.NaN);
        if (topK == null || topK >= candCodes.length) {
            scanFullPool(seedVecs, seedCodes.length, candVecs, candCodes.length, bestCandSim, cancelled);
        } else {
            scanTopKPerSeed(seedVecs, seedCodes.length, candVecs, candCodes.length, topK, bestCandSim, cancelled);
        }
        checkCancelled(cancelled);

        int matched = 0;
        for (int c = 0; c < candCodes.length; c++) {
            if (!Double.isNaN(bestCandSim[c])) {
                bestByBm[candCodes[c]] = bestCandSim[c];
                matched++;
            }
        }
        if (log.isInfoEnabled()) {
            log.info("Seed similarity ({} seeds x {} candidates -> {} matched): {}ms",
                    seedCodes.length, candCodes.length, matched,
                    String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        }
        return bestByBm;
    }

    /**
     * Convenience wrapper returning matched similarities keyed by beatmap ID string (used by unit tests).
     *
     * @param table catalog table
     * @param playerScores player's stored scores
     * @param playedBeatmapIds beatmap IDs excluded when {@code excludeAlreadyPlayed} is {@code true}
     * @param topK optional per-seed nearest-neighbor cap
     * @param featureWeights optional per-feature weights
     * @param excludeAlreadyPlayed whether to exclude played beatmaps
     * @param statusFilter optional beatmap status filter
     * @return map of beatmap ID to best similarity in {@code [0, 1]}
     */
    public static Map<String, Double> buildSeedSimilarityMap(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, Set<String> playedBeatmapIds,
            Integer topK, Map<String, Double> featureWeights, boolean excludeAlreadyPlayed, String statusFilter
    ) {
        double[] arr = buildSeedSimilarityArray(table, playerScores, playedBeatmapIds, topK, featureWeights, excludeAlreadyPlayed, statusFilter, null);
        Map<String, Double> out = new HashMap<>();
        for (int bm = 0; bm < arr.length; bm++) {
            if (!Double.isNaN(arr[bm])) {
                out.put(table.beatmapIds[bm], arr[bm]);
            }
        }
        return out;
    }

    private static int[] collectSeedBeatmapCodes(VariantTable table, List<ScoreRepository.PlayerScore> scores) {
        TreeSet<String> seedIds = new TreeSet<>();
        for (ScoreRepository.PlayerScore score : scores) {
            if (!score.isFail() && score.beatmapId() != null) {
                seedIds.add(score.beatmapId());
            }
        }
        int[] codes = new int[seedIds.size()];
        int count = 0;
        for (String id : seedIds) {
            Integer code = table.beatmapCodeById.get(id);
            if (code != null && table.nmRowByBeatmapCode[code] >= 0) {
                codes[count++] = code;
            }
        }
        return Arrays.copyOf(codes, count);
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

    private static void scanFullPool(
            float[] seedVecs, int seedCount, float[] candVecs, int candCount,
            double[] bestCandSim, AtomicBoolean cancelled
    ) {
        int numChunks = (candCount + CHUNK_SIZE - 1) / CHUNK_SIZE;
        IntStream.range(0, numChunks).parallel().forEach(chunk -> {
            if (isCancelled(cancelled)) {
                return;
            }
            int start = chunk * CHUNK_SIZE;
            int end = Math.min(candCount, start + CHUNK_SIZE);
            for (int c = start; c < end; c++) {
                int b = c * NUM_FEATURES;
                // Keep all 10 candidate coordinates in registers while scanning the L1-resident seed matrix.
                float c0 = candVecs[b];
                float c1 = candVecs[b + 1];
                float c2 = candVecs[b + 2];
                float c3 = candVecs[b + 3];
                float c4 = candVecs[b + 4];
                float c5 = candVecs[b + 5];
                float c6 = candVecs[b + 6];
                float c7 = candVecs[b + 7];
                float c8 = candVecs[b + 8];
                float c9 = candVecs[b + 9];
                float minSq = Float.POSITIVE_INFINITY;
                for (int s = 0; s < seedCount; s++) {
                    float sq = squaredDistance10(seedVecs, s * NUM_FEATURES, c0, c1, c2, c3, c4, c5, c6, c7, c8, c9);
                    if (sq < minSq) {
                        minSq = sq;
                    }
                }
                bestCandSim[c] = squaredDistanceToSimilarity(minSq);
            }
        });
    }

    private static void scanTopKPerSeed(
            float[] seedVecs, int seedCount, float[] candVecs, int candCount, int topK,
            double[] bestCandSim, AtomicBoolean cancelled
    ) {
        int k = Math.min(topK, candCount);
        TopKMaxHeap[] heaps = new TopKMaxHeap[seedCount];
        IntStream.range(0, seedCount).parallel().forEach(s -> {
            if (isCancelled(cancelled)) {
                return;
            }
            int b = s * NUM_FEATURES;
            float s0 = seedVecs[b];
            float s1 = seedVecs[b + 1];
            float s2 = seedVecs[b + 2];
            float s3 = seedVecs[b + 3];
            float s4 = seedVecs[b + 4];
            float s5 = seedVecs[b + 5];
            float s6 = seedVecs[b + 6];
            float s7 = seedVecs[b + 7];
            float s8 = seedVecs[b + 8];
            float s9 = seedVecs[b + 9];
            TopKMaxHeap heap = new TopKMaxHeap(k);
            for (int c = 0; c < candCount; c++) {
                heap.offer(c, squaredDistance10(candVecs, c * NUM_FEATURES, s0, s1, s2, s3, s4, s5, s6, s7, s8, s9));
            }
            heaps[s] = heap;
        });
        checkCancelled(cancelled);
        for (TopKMaxHeap heap : heaps) {
            for (int i = 0; i < heap.size; i++) {
                double sim = squaredDistanceToSimilarity(heap.distSq[i]);
                int candIdx = heap.candidateIdx[i];
                if (Double.isNaN(bestCandSim[candIdx]) || sim > bestCandSim[candIdx]) {
                    bestCandSim[candIdx] = sim;
                }
            }
        }
    }

    // Manually unrolled 10-D squared Euclidean distance eliminates loop bounds checks in the hot inner loop.
    private static float squaredDistance10(
            float[] vecs, int base,
            float v0, float v1, float v2, float v3, float v4,
            float v5, float v6, float v7, float v8, float v9
    ) {
        float d0 = vecs[base] - v0;
        float d1 = vecs[base + 1] - v1;
        float d2 = vecs[base + 2] - v2;
        float d3 = vecs[base + 3] - v3;
        float d4 = vecs[base + 4] - v4;
        float d5 = vecs[base + 5] - v5;
        float d6 = vecs[base + 6] - v6;
        float d7 = vecs[base + 7] - v7;
        float d8 = vecs[base + 8] - v8;
        float d9 = vecs[base + 9] - v9;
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
