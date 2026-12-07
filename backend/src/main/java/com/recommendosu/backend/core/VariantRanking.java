package com.recommendosu.backend.core;

import com.recommendosu.backend.store.ScoreRepository;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import com.recommendosu.shared.dto.RecommendationConfig;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * Difficulty profiling, parallel candidate filtering + composite scoring, and zero-boxing
 * primitive {@code long[]} multi-key tie-break ranking.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the ability-profile, Gaussian difficulty match,
 * star-window, and composite ranking equations.
 */
public final class VariantRanking {
    private static final Logger log = LoggerFactory.getLogger(VariantRanking.class);
    private static final int PARALLEL_THRESHOLD = 32_768;
    private static final int MAX_PARALLEL_CHUNKS = 32;
    private static final int CANCEL_CHECK_MASK = 16_383;
    private static final double PP_RANK_DECAY = 0.80;
    private static final double NEUTRAL_DIFF_SCORE = 0.5;
    private static final String[] DIFF_KEYS = {"star_rating", "ar", "od", "bpm"};
    private static final String[] PROFILE_FEATURES = {"star_rating", "ar", "od", "bpm", "pp"};

    private VariantRanking() {}

    @FunctionalInterface
    private interface ChunkConsumer {
        void accept(int chunkIdx, int start, int end);
    }

    private enum StatColumn {
        STAR_RATING, BPM, PP, AR, OD, LENGTH_SECONDS, CIRCLE_SIZE;

        float read(VariantTable table, int row, int bmCode, byte modFlag) {
            return switch (this) {
                case STAR_RATING -> table.starRating[row];
                case BPM -> table.bpm(row, bmCode, modFlag);
                case PP -> table.pp[row];
                case AR -> table.ar(row, bmCode, modFlag);
                case OD -> table.od(row, bmCode, modFlag);
                case LENGTH_SECONDS -> table.lengthSeconds(row, bmCode, modFlag);
                case CIRCLE_SIZE -> table.circleSize(row, bmCode, modFlag);
            };
        }
    }

    private record StarWindow(Double minStars, Double maxStars) {}
    private record FloatFilter(StatColumn col, boolean hasMin, double min, boolean hasMax, double max) {}
    private record DifficultyParams(boolean hasAny, float[] means, float[] invStds, float[] weights, boolean[] active) {}

    /**
     * Catalog-matched mod variant joined with a player's non-failed score for ability profiling.
     *
     * @param variantId catalog variant ID
     * @param beatmapId numeric osu! beatmap ID
     * @param mods canonical mod combination
     * @param starRating mod-adjusted star rating
     * @param ar mod-adjusted approach rate
     * @param od mod-adjusted overall difficulty
     * @param bpm mod-adjusted BPM
     * @param source score source tag ({@code top}, {@code recent}, or {@code top,recent})
     * @param pp awarded pp (nullable)
     * @param createdAt UTC ISO-8601 play timestamp
     */
    public record PlayedVariant(
            long variantId, String beatmapId, String mods,
            double starRating, double ar, double od, double bpm,
            String source, Double pp, String createdAt
    ) {
        double featureValue(String feature) {
            return switch (feature) {
                case "star_rating" -> starRating;
                case "ar" -> ar;
                case "od" -> od;
                case "bpm" -> bpm;
                case "pp" -> pp == null ? Double.NaN : pp;
                default -> Double.NaN;
            };
        }
    }

    /**
     * Matches a player's non-failed scores against their exact mod variants in {@code table} so ability
     * profiling uses mod-adjusted star rating, AR, OD, and BPM.
     *
     * @param table loaded beatmap variant catalog
     * @param playerScores player's stored scores
     * @param excludeRecentPlays when {@code true}, drops recent-only scores from the returned list
     * @param cancelled optional cooperative cancellation flag
     * @return list of catalog-matched {@link PlayedVariant} entries
     * @throws ContentSimilarity.CancellationException if {@code cancelled} becomes {@code true}
     */
    public static List<PlayedVariant> getPlayerPlayedVariants(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, boolean excludeRecentPlays, AtomicBoolean cancelled
    ) {
        ContentSimilarity.checkCancelled(cancelled);
        List<ScoreRepository.PlayerScore> nonFail = new ArrayList<>();
        Set<Integer> wantedCodes = new HashSet<>();
        for (ScoreRepository.PlayerScore score : playerScores) {
            if (!score.isFail() && score.beatmapId() != null) {
                nonFail.add(score);
                int code = table.beatmapCode(score.beatmapId());
                if (code >= 0) {
                    wantedCodes.add(code);
                }
            }
        }
        if (nonFail.isEmpty() || wantedCodes.isEmpty()) {
            return List.of();
        }

        boolean[] wantedMask = new boolean[table.beatmapCount];
        wantedCodes.forEach(c -> wantedMask[c] = true);

        record VariantKey(String beatmapId, String mods) {}
        record VariantStats(long id, String bmId, String mods, double sr, double ar, double od, double bpm) {}

        Map<VariantKey, VariantStats> byKey = new HashMap<>(wantedCodes.size() * 4);
        for (int r = 0; r < table.rowCount; r++) {
            int bmCode = table.beatmapCodes[r];
            if (!wantedMask[bmCode]) {
                continue;
            }
            String bmId = table.beatmapId(bmCode);
            String canonical = Mods.canonicalizeMods(table.modNames[Byte.toUnsignedInt(table.modCodes[r])]);
            byKey.putIfAbsent(new VariantKey(bmId, canonical), new VariantStats(
                    table.variantId(r), bmId, canonical, table.starRating[r], table.ar(r), table.od(r), table.bpm(r)));
        }

        ContentSimilarity.checkCancelled(cancelled);
        List<PlayedVariant> out = new ArrayList<>(nonFail.size());
        for (ScoreRepository.PlayerScore score : nonFail) {
            String canonical;
            try {
                canonical = Mods.canonicalizeMods(score.mods());
            } catch (IllegalArgumentException e) {
                continue;
            }
            VariantStats v = byKey.get(new VariantKey(score.beatmapId(), canonical));
            if (v != null && (!excludeRecentPlays || AbilityMath.isTopSource(score.source()))) {
                out.add(new PlayedVariant(v.id(), v.bmId(), v.mods(), v.sr(), v.ar(), v.od(), v.bpm(),
                        score.source(), score.pp(), score.createdAt()));
            }
        }
        return out;
    }

    /**
     * Estimates weighted mean and standard deviation for {@code star_rating}, {@code ar}, {@code od},
     * {@code bpm}, and {@code pp} from the player's matched plays.
     *
     * @param table loaded beatmap variant catalog
     * @param playerScores player's stored scores
     * @param recencyHalfLifeDays exponential recency half-life in days
     * @param abilityTopWeight multiplier for top plays
     * @param abilityRecentWeight multiplier for recent-only plays
     * @param abilityPpWeight pp scaling weight
     * @param excludeRecentPlays when {@code true}, ignores recent-only plays
     * @param cancelled optional cooperative cancellation flag
     * @return map containing {@code <feature>_mean} and {@code <feature>_std} keys for each computable feature
     * @throws ContentSimilarity.CancellationException if {@code cancelled} becomes {@code true}
     */
    public static Map<String, Double> getPlayerDifficultyProfiles(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores,
            double recencyHalfLifeDays, double abilityTopWeight, double abilityRecentWeight,
            double abilityPpWeight, boolean excludeRecentPlays, AtomicBoolean cancelled
    ) {
        List<PlayedVariant> variants = getPlayerPlayedVariants(table, playerScores, excludeRecentPlays, cancelled);
        if (variants.isEmpty()) {
            return Map.of();
        }

        List<PlayedVariant> topPlays = variants.stream()
                .filter(v -> AbilityMath.isTopSource(v.source()) && v.pp() != null && Double.isFinite(v.pp()))
                .sorted(Comparator.comparingDouble((PlayedVariant v) -> v.pp()).reversed())
                .toList();

        double topPp = topPlays.isEmpty() ? 0.0 : topPlays.getFirst().pp();

        Map<String, Double> profile = new LinkedHashMap<>();
        for (String feature : PROFILE_FEATURES) {
            ContentSimilarity.checkCancelled(cancelled);
            List<PlayedVariant> sourceList = "pp".equals(feature) ? topPlays : variants;
            List<Double> values = new ArrayList<>(sourceList.size());
            List<Double> weights = new ArrayList<>(sourceList.size());

            for (int i = 0; i < sourceList.size(); i++) {
                if ((i & 1023) == 0) {
                    ContentSimilarity.checkCancelled(cancelled);
                }
                PlayedVariant v = sourceList.get(i);
                double val = v.featureValue(feature);
                if (!Double.isFinite(val)) {
                    continue;
                }
                double weight;
                if ("pp".equals(feature)) {
                    weight = Math.pow(PP_RANK_DECAY, i);
                } else {
                    weight = AbilityMath.getAbilityScoreWeight(v.source(), v.pp(), v.createdAt(),
                            recencyHalfLifeDays, abilityTopWeight, abilityRecentWeight, abilityPpWeight);
                    if ("star_rating".equals(feature)) {
                        // Scale star-rating contributions by sqrt(pp / topPp) so low-pp passes do not drag down ability SR.
                        if (v.pp() == null || !Double.isFinite(v.pp()) || topPp <= 0.0) {
                            continue;
                        }
                        weight *= Math.sqrt(v.pp() / topPp);
                    }
                }
                values.add(val);
                weights.add(weight);
            }
            if (!values.isEmpty()) {
                AbilityMath.MeanStd ms = AbilityMath.weightedMeanAndStd(values, weights);
                profile.put(feature + "_mean", ms.mean());
                profile.put(feature + "_std", ms.std());
            }
        }
        return profile;
    }

    /**
     * Filters all catalog variants against user constraints and automatic star bounds, computes composite
     * scores in parallel, and sorts matches descending by the configured sort keys.
     *
     * @param table immutable beatmap variant catalog
     * @param similarityByBm per-beatmap content similarity array ({@link Double#NaN} marks excluded beatmaps)
     * @param modPreferences normalized mod affinities keyed by canonical mod string
     * @param difficultyProfile player difficulty profile map from {@link #getPlayerDifficultyProfiles}
     * @param categoryPreferences player NM1-NM5 skill shares (nullable/empty disables classifier boost)
     * @param settings normalized recommendation filter and scoring settings
     * @param cancelled optional cooperative cancellation flag
     * @return ranked compact {@link VariantTable.VariantRows} truncated to {@code settings.limit}
     * @throws IllegalArgumentException if any {@code min_*} bound exceeds its matching {@code max_*} bound
     * @throws ContentSimilarity.CancellationException if {@code cancelled} becomes {@code true}
     */
    public static VariantTable.VariantRows rankVariants(
            VariantTable table, double[] similarityByBm, Map<String, Double> modPreferences,
            Map<String, Double> difficultyProfile, Map<String, Double> categoryPreferences,
            RecommendationSettings settings, AtomicBoolean cancelled
    ) {
        ContentSimilarity.checkCancelled(cancelled);
        long startNs = System.nanoTime();

        validateFilterRanges(settings);
        StarWindow starWindow = resolveStarWindow(settings, difficultyProfile);
        boolean[] allowedMod = buildModMask(table.modNames, settings.mods, settings.exactMods, settings.excludedMods);
        boolean[] allowedStatus = buildStatusMask(table.statusNames, settings.beatmapStatus);

        RecommendationConfig config = settings.recommendationConfig;
        double[] modScoreByCode = new double[table.modNames.length];
        for (int i = 0; i < table.modNames.length; i++) {
            modScoreByCode[i] = modPreferences.getOrDefault(table.modNames[i], 0.0);
        }

        boolean useClassifier = config.weight("classifier") > 0.0
                && categoryPreferences != null
                && !categoryPreferences.isEmpty();
        double[] classScoreByBm = useClassifier
                ? ClassifierInfluence.calculateClassifierScores(table, categoryPreferences)
                : new double[table.beatmapCount];

        DifficultyParams diff = extractDifficultyParams(difficultyProfile, settings);
        FloatFilter[] activeFilters = buildActiveFloatFilters(settings, starWindow);

        VariantTable.VariantRows matched = filterAndScoreCandidates(
                table, similarityByBm, allowedMod, allowedStatus, activeFilters,
                settings, config, modScoreByCode, classScoreByBm, diff, cancelled
        );
        if (matched.size() == 0) {
            return matched;
        }
        ContentSimilarity.checkCancelled(cancelled);

        float[][] keyArrays = resolveSortKeyArrays(table, matched, config);
        long[] packed = sortMatchedIndices(keyArrays[0], matched.size(), cancelled);
        int outLen = Math.min(matched.size(), settings.limit);
        if (keyArrays.length > 1) {
            resolveSecondaryTies(packed, matched.size(), outLen, keyArrays);
        }
        ContentSimilarity.checkCancelled(cancelled);

        VariantTable.VariantRows result = gatherTopRows(table, matched, packed, outLen);
        log.info("Rank variants ({} matched -> {} returned): {}ms",
                matched.size(), outLen, String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        return result;
    }

    private static void validateFilterRanges(RecommendationSettings s) {
        validateRange("stars", s.minStars, s.maxStars);
        validateRange("bpm", s.minBpm, s.maxBpm);
        validateRange("pp", s.minPp, s.maxPp);
        validateRange("ar", s.minAr, s.maxAr);
        validateRange("od", s.minOd, s.maxOd);
        validateRange("length", s.minLength, s.maxLength);
        validateRange("combo", s.minCombo, s.maxCombo);
        validateRange("cs", s.minCs, s.maxCs);
        validateRange("year",
                s.minYear == null ? null : s.minYear.doubleValue(),
                s.maxYear == null ? null : s.maxYear.doubleValue());
    }

    /** Explicit user star bounds > profile window (open upper bound if minPp is set) > unconstrained. */
    private static StarWindow resolveStarWindow(RecommendationSettings s, Map<String, Double> profile) {
        Double mean = profile.get("star_rating_mean"), std = profile.get("star_rating_std");
        if (mean == null || std == null) {
            return new StarWindow(s.minStars, s.maxStars);
        }
        if (s.minStars != null || s.maxStars != null) {
            return new StarWindow(
                    s.minStars != null ? s.minStars : 0.0,
                    s.maxStars != null ? s.maxStars : Double.POSITIVE_INFINITY);
        }
        double minStars = mean - s.difficultyStarStdMultiplier * std;
        double maxStars = s.minPp != null ? Double.POSITIVE_INFINITY : mean + s.difficultyStarStdMultiplier * std;
        return new StarWindow(minStars, maxStars);
    }

    private static DifficultyParams extractDifficultyParams(Map<String, Double> profile, RecommendationSettings s) {
        int n = DIFF_KEYS.length;
        float[] means = new float[n], invStds = new float[n], weights = new float[n];
        boolean[] active = new boolean[n];
        boolean any = false;
        if (!profile.isEmpty()) {
            for (int f = 0; f < n; f++) {
                String key = DIFF_KEYS[f];
                Double w = s.difficultyFeatureWeights.get(key);
                Double m = profile.get(key + "_mean"), sd = profile.get(key + "_std");
                if (w != null && m != null && sd != null && Double.isFinite(m) && Double.isFinite(sd)) {
                    means[f] = m.floatValue();
                    invStds[f] = (float) (1.0 / Math.max(sd, s.difficultyStdFloors.getOrDefault(key, 0.0)));
                    weights[f] = w.floatValue();
                    active[f] = any = true;
                }
            }
        }
        return new DifficultyParams(any, means, invStds, weights, active);
    }

    private static FloatFilter[] buildActiveFloatFilters(RecommendationSettings s, StarWindow starWindow) {
        List<FloatFilter> filters = new ArrayList<>(7);
        addFloatFilter(filters, StatColumn.STAR_RATING, starWindow.minStars(), starWindow.maxStars());
        addFloatFilter(filters, StatColumn.BPM, s.minBpm, s.maxBpm);
        addFloatFilter(filters, StatColumn.PP, s.minPp, s.maxPp);
        addFloatFilter(filters, StatColumn.AR, s.minAr, s.maxAr);
        addFloatFilter(filters, StatColumn.OD, s.minOd, s.maxOd);
        addFloatFilter(filters, StatColumn.LENGTH_SECONDS, s.minLength, s.maxLength);
        addFloatFilter(filters, StatColumn.CIRCLE_SIZE, s.minCs, s.maxCs);
        return filters.toArray(FloatFilter[]::new);
    }

    private static VariantTable.VariantRows filterAndScoreCandidates(
            VariantTable table, double[] similarityByBm, boolean[] allowedMod, boolean[] allowedStatus,
            FloatFilter[] activeFilters, RecommendationSettings s, RecommendationConfig cfg,
            double[] modScoreByCode, double[] classScoreByBm, DifficultyParams diff, AtomicBoolean cancelled
    ) {
        boolean hasMinCombo = s.minCombo != null, hasMaxCombo = s.maxCombo != null;
        double minCombo = hasMinCombo ? s.minCombo : 0.0, maxCombo = hasMaxCombo ? s.maxCombo : 0.0;
        boolean hasMinYear = s.minYear != null, hasMaxYear = s.maxYear != null;
        int minYear = hasMinYear ? s.minYear : 0, maxYear = hasMaxYear ? s.maxYear : 0;
        double wContent = cfg.weight("content"), wMod = cfg.weight("mod_preference");
        double wDiff = cfg.weight("difficulty"), wClass = cfg.weight("classifier");

        int numChunks = chunkCountFor(table.rowCount);
        RowBuffer[] chunkBuffers = new RowBuffer[numChunks];
        forEachChunk(table.rowCount, numChunks, (chunkIdx, start, end) -> {
            RowBuffer buf = new RowBuffer(Math.min(end - start, 4096), end - start);
            for (int r = start; r < end; r++) {
                if ((r & CANCEL_CHECK_MASK) == 0 && ContentSimilarity.isCancelled(cancelled)) {
                    return;
                }
                int bmCode = table.beatmapCodes[r];
                double contentSim = similarityByBm[bmCode];
                if (Double.isNaN(contentSim)) {
                    continue;
                }
                int modCode = Byte.toUnsignedInt(table.modCodes[r]);
                if (!allowedMod[modCode] || !allowedStatus[Byte.toUnsignedInt(table.statusCodes[bmCode])]) {
                    continue;
                }
                byte modFlag = table.modFlag(modCode);
                if (!matchesFilters(table, r, bmCode, modFlag, activeFilters,
                        hasMinCombo, minCombo, hasMaxCombo, maxCombo, hasMinYear, minYear, hasMaxYear, maxYear)) {
                    continue;
                }
                double diffScore = computeDifficultyScore(table, diff, r, bmCode, modFlag);
                double modScore = modScoreByCode[modCode], classScore = classScoreByBm[bmCode];
                double finalScore = wContent * contentSim + wMod * modScore + wDiff * diffScore + wClass * classScore;
                buf.add(r, (float) contentSim, (float) modScore, (float) diffScore, (float) classScore, (float) finalScore);
            }
            chunkBuffers[chunkIdx] = buf;
        });
        ContentSimilarity.checkCancelled(cancelled);
        return mergeChunkBuffers(table, chunkBuffers);
    }

    private static boolean matchesFilters(
            VariantTable table, int row, int bmCode, byte modFlag, FloatFilter[] filters,
            boolean hasMinCombo, double minCombo, boolean hasMaxCombo, double maxCombo,
            boolean hasMinYear, int minYear, boolean hasMaxYear, int maxYear
    ) {
        for (FloatFilter f : filters) {
            float v = f.col.read(table, row, bmCode, modFlag);
            // Negated comparisons intentionally reject Float.NaN (do not simplify to `<` or `>`).
            if ((f.hasMin && !(v >= f.min)) || (f.hasMax && !(v <= f.max))) {
                return false;
            }
        }
        if (hasMinCombo || hasMaxCombo) {
            int combo = table.maxCombo[bmCode];
            if (combo == VariantTable.NULL_INT || (hasMinCombo && combo < minCombo) || (hasMaxCombo && combo > maxCombo)) {
                return false;
            }
        }
        if (hasMinYear || hasMaxYear) {
            short year = table.year[bmCode];
            if ((hasMinYear && year < minYear) || (hasMaxYear && year > maxYear)) {
                return false;
            }
        }
        return true;
    }

    private static double computeDifficultyScore(VariantTable table, DifficultyParams diff, int row, int bmCode, byte modFlag) {
        if (!diff.hasAny) {
            return NEUTRAL_DIFF_SCORE;
        }
        float weightedSqSum = 0f, totalWeight = 0f;
        if (diff.active[0]) {
            float val = table.starRating[row];
            if (Float.isFinite(val)) {
                float z = (val - diff.means[0]) * diff.invStds[0];
                weightedSqSum += (z * z) * diff.weights[0];
                totalWeight += diff.weights[0];
            }
        }
        if (diff.active[1]) {
            float val = table.ar(row, bmCode, modFlag);
            if (Float.isFinite(val)) {
                float z = (val - diff.means[1]) * diff.invStds[1];
                weightedSqSum += (z * z) * diff.weights[1];
                totalWeight += diff.weights[1];
            }
        }
        if (diff.active[2]) {
            float val = table.od(row, bmCode, modFlag);
            if (Float.isFinite(val)) {
                float z = (val - diff.means[2]) * diff.invStds[2];
                weightedSqSum += (z * z) * diff.weights[2];
                totalWeight += diff.weights[2];
            }
        }
        if (diff.active[3]) {
            float val = table.bpm(row, bmCode, modFlag);
            if (Float.isFinite(val)) {
                float z = (val - diff.means[3]) * diff.invStds[3];
                weightedSqSum += (z * z) * diff.weights[3];
                totalWeight += diff.weights[3];
            }
        }
        return totalWeight > 0f ? (float) Math.exp(-0.5f * (weightedSqSum / totalWeight)) : NEUTRAL_DIFF_SCORE;
    }

    private static VariantTable.VariantRows mergeChunkBuffers(VariantTable table, RowBuffer[] bufs) {
        int[] offsets = new int[bufs.length];
        int total = 0;
        for (int c = 0; c < bufs.length; c++) {
            offsets[c] = total;
            total += bufs[c].count;
        }
        if (total == 0) {
            return VariantTable.VariantRows.empty(table);
        }
        if (bufs.length == 1 && bufs[0].rows.length == total) {
            RowBuffer b = bufs[0];
            return new VariantTable.VariantRows(table, b.rows, b.content, b.mod, b.diff, b.classifier, b.finalScore);
        }

        int[] rows = new int[total];
        float[] content = new float[total], mod = new float[total], diff = new float[total];
        float[] classifier = new float[total], finalScore = new float[total];
        IntStream stream = IntStream.range(0, bufs.length);
        if (bufs.length > 1 && total >= PARALLEL_THRESHOLD) {
            stream = stream.parallel();
        }
        stream.forEach(c -> {
            RowBuffer b = bufs[c];
            if (b.count == 0) {
                return;
            }
            int off = offsets[c];
            System.arraycopy(b.rows, 0, rows, off, b.count);
            System.arraycopy(b.content, 0, content, off, b.count);
            System.arraycopy(b.mod, 0, mod, off, b.count);
            System.arraycopy(b.diff, 0, diff, off, b.count);
            System.arraycopy(b.classifier, 0, classifier, off, b.count);
            System.arraycopy(b.finalScore, 0, finalScore, off, b.count);
            // Release chunk buffer immediately so GC can reclaim it before sorting and gathering.
            bufs[c] = null;
        });
        return new VariantTable.VariantRows(table, rows, content, mod, diff, classifier, finalScore);
    }

    private static float[][] resolveSortKeyArrays(VariantTable table, VariantTable.VariantRows matched, RecommendationConfig cfg) {
        List<String> keys = (cfg.sortKeys == null || cfg.sortKeys.isEmpty()) ? ScoringDefaults.SORT_KEYS : cfg.sortKeys;
        float[][] arrays = new float[keys.size()][];
        for (int k = 0; k < keys.size(); k++) {
            String key = keys.get(k);
            arrays[k] = switch (key) {
                case "final_score" -> matched.finalScores();
                case "content_similarity" -> matched.contentScores();
                case "mod_preference" -> matched.modScores();
                case "difficulty_score" -> matched.difficultyScores();
                case "classifier_score" -> matched.classifierScores();
                default -> extractColumnForMatched(table, matched.rows(), matched.size(), key);
            };
        }
        return arrays;
    }

    private static long[] sortMatchedIndices(float[] primaryKey, int count, AtomicBoolean cancelled) {
        long[] packed = new long[count];
        forEachChunk(count, chunkCountFor(count), (chunkIdx, start, end) -> {
            for (int i = start; i < end; i++) {
                // Pack order-preserving key bits into upper 32 bits and stable index into lower 32 bits for primitive parallelSort.
                packed[i] = (((long) descendingFloatBits(primaryKey[i])) << 32) | (i & 0xFFFFFFFFL);
            }
        });
        Arrays.parallelSort(packed);
        ContentSimilarity.checkCancelled(cancelled);
        return packed;
    }

    private static VariantTable.VariantRows gatherTopRows(VariantTable table, VariantTable.VariantRows matched, long[] packed, int outLen) {
        int[] outRows = new int[outLen], srcRows = matched.rows();
        float[] outC = new float[outLen], outM = new float[outLen], outD = new float[outLen];
        float[] outCl = new float[outLen], outF = new float[outLen];
        float[] srcC = matched.contentScores(), srcM = matched.modScores(), srcD = matched.difficultyScores();
        float[] srcCl = matched.classifierScores(), srcF = matched.finalScores();

        forEachChunk(outLen, chunkCountFor(outLen), (chunkIdx, start, end) -> {
            for (int i = start; i < end; i++) {
                int idx = (int) packed[i];
                outRows[i] = srcRows[idx];
                outC[i] = srcC[idx];
                outM[i] = srcM[idx];
                outD[i] = srcD[idx];
                outCl[i] = srcCl[idx];
                outF[i] = srcF[idx];
            }
        });
        return new VariantTable.VariantRows(table, outRows, outC, outM, outD, outCl, outF);
    }

    private static int chunkCountFor(int length) {
        return length < PARALLEL_THRESHOLD
                ? 1
                : Math.min(MAX_PARALLEL_CHUNKS, Math.max(2, Runtime.getRuntime().availableProcessors() * 2));
    }

    private static void forEachChunk(int length, int numChunks, ChunkConsumer action) {
        if (numChunks <= 1) {
            action.accept(0, 0, length);
            return;
        }
        int chunkSize = (length + numChunks - 1) / numChunks;
        IntStream.range(0, numChunks).parallel().forEach(chunkIdx -> {
            int start = chunkIdx * chunkSize, end = Math.min(length, start + chunkSize);
            if (start < end) {
                action.accept(chunkIdx, start, end);
            }
        });
    }

    /** Maps float to signed int whose ascending order equals descending float order (NaN last, -0.0f == +0.0f). */
    private static int descendingFloatBits(float value) {
        if (Float.isNaN(value)) {
            return Integer.MAX_VALUE;
        }
        if (value == 0.0f) { // Prevents -0.0f mapping to Integer.MIN_VALUE where -asc overflows.
            return 0;
        }
        int bits = Float.floatToRawIntBits(value);
        return -(bits ^ ((bits >> 31) & 0x7FFFFFFF));
    }

    private static void resolveSecondaryTies(long[] packed, int count, int outLen, float[][] keyArrays) {
        for (int i = 0; i < outLen; ) {
            long primaryKeyBits = packed[i] >>> 32;
            int runEnd = i + 1;
            while (runEnd < count && (packed[runEnd] >>> 32) == primaryKeyBits) {
                runEnd++;
            }
            int runLen = runEnd - i;
            if (runLen > 1) {
                Integer[] tied = new Integer[runLen];
                for (int k = 0; k < runLen; k++) {
                    tied[k] = (int) packed[i + k];
                }
                Arrays.sort(tied, (a, b) -> compareSecondaryKeys(a, b, keyArrays));
                long highBits = primaryKeyBits << 32;
                for (int k = 0; k < runLen; k++) {
                    packed[i + k] = highBits | (tied[k] & 0xFFFFFFFFL);
                }
            }
            i = runEnd;
        }
    }

    private static int compareSecondaryKeys(int a, int b, float[][] keyArrays) {
        for (int k = 1; k < keyArrays.length; k++) {
            float va = keyArrays[k][a], vb = keyArrays[k][b];
            boolean aNaN = Float.isNaN(va), bNaN = Float.isNaN(vb);
            if (aNaN != bNaN) {
                return aNaN ? 1 : -1;
            }
            if (!aNaN) {
                int cmp = Float.compare(vb, va);
                if (cmp != 0) {
                    return cmp;
                }
            }
        }
        return Integer.compare(a, b);
    }

    private static void addFloatFilter(List<FloatFilter> out, StatColumn col, Double min, Double max) {
        boolean hasMin = min != null && Double.isFinite(min), hasMax = max != null && Double.isFinite(max);
        if (hasMin || hasMax) {
            out.add(new FloatFilter(col, hasMin, hasMin ? min : 0.0, hasMax, hasMax ? max : 0.0));
        }
    }

    private static final class RowBuffer {
        final int maxCap;
        int[] rows;
        float[] content, mod, diff, classifier, finalScore;
        int count = 0;

        RowBuffer(int initialCap, int maxCap) {
            int cap = Math.max(16, initialCap);
            this.maxCap = maxCap;
            this.rows = new int[cap];
            this.content = new float[cap];
            this.mod = new float[cap];
            this.diff = new float[cap];
            this.classifier = new float[cap];
            this.finalScore = new float[cap];
        }

        void add(int row, float c, float m, float d, float cl, float f) {
            if (count == rows.length) {
                int cap = Math.min(maxCap, rows.length + Math.max(16, rows.length >>> 1));
                rows = Arrays.copyOf(rows, cap);
                content = Arrays.copyOf(content, cap);
                mod = Arrays.copyOf(mod, cap);
                diff = Arrays.copyOf(diff, cap);
                classifier = Arrays.copyOf(classifier, cap);
                finalScore = Arrays.copyOf(finalScore, cap);
            }
            rows[count] = row;
            content[count] = c;
            mod[count] = m;
            diff[count] = d;
            classifier[count] = cl;
            finalScore[count] = f;
            count++;
        }
    }

    private static Set<String> normalizedModSet(List<String> mods) {
        Set<String> set = new HashSet<>();
        if (mods != null) {
            for (String mod : mods) {
                if (mod != null && !mod.isBlank()) {
                    set.add(mod.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        return set;
    }

    private static boolean[] buildModMask(String[] modNames, List<String> requestedMods, boolean exactMods, List<String> excludedMods) {
        Set<String> requested = normalizedModSet(requestedMods), gameplayReq = new HashSet<>(requested);
        gameplayReq.remove("NM");
        Set<String> excluded = normalizedModSet(excludedMods), gameplayExcl = new HashSet<>(excluded);
        gameplayExcl.remove("NM");

        boolean[] mask = new boolean[modNames.length];
        for (int i = 0; i < modNames.length; i++) {
            String mods = modNames[i];
            if (mods == null) {
                continue;
            }
            boolean isNm = "NM".equals(mods);
            Set<String> variantMods = isNm ? Set.of() : new HashSet<>(Mods.parseModString(mods));
            boolean allowed;
            if (requested.isEmpty()) {
                allowed = true;
            } else if (exactMods) {
                allowed = variantMods.equals(gameplayReq);
            } else {
                allowed = isNm ? requested.contains("NM") : gameplayReq.containsAll(variantMods);
            }
            if (allowed && isNm && excluded.contains("NM")) {
                allowed = false;
            }
            if (allowed && !gameplayExcl.isEmpty() && variantMods.stream().anyMatch(gameplayExcl::contains)) {
                allowed = false;
            }
            mask[i] = allowed;
        }
        return mask;
    }

    private static boolean[] buildStatusMask(String[] statusNames, String beatmapStatus) {
        boolean[] mask = new boolean[statusNames.length];
        if (beatmapStatus == null || "all".equals(beatmapStatus)) {
            Arrays.fill(mask, true);
        } else {
            for (int i = 0; i < statusNames.length; i++) {
                mask[i] = beatmapStatus.equals(statusNames[i]);
            }
        }
        return mask;
    }

    private static float[] extractColumnForMatched(VariantTable table, int[] rows, int count, String key) {
        float[] out = new float[count];
        for (int i = 0; i < count; i++) {
            out[i] = (float) table.featureAsDouble(rows[i], key);
        }
        return out;
    }

    private static void validateRange(String name, Double min, Double max) {
        if (min != null && max != null && min > max) {
            throw new IllegalArgumentException("min_" + name + " (" + min + ") cannot be greater than max_" + name + " (" + max + ")");
        }
    }
}
