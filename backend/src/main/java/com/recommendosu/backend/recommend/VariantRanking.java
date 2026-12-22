package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;

import com.recommendosu.backend.player.ScoreRepository;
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
    private static final String STAR_RATING = "star_rating";
    private static final String[] DIFF_KEYS = {STAR_RATING, "ar", "od", "bpm"};
    private static final String[] PROFILE_FEATURES = {STAR_RATING, "ar", "od", "bpm", "pp"};

    private VariantRanking() {}

    @FunctionalInterface
    private interface ChunkConsumer {
        void accept(int chunkIdx, int start, int end);
    }

    private record StarWindow(Double minStars, Double maxStars) {}

    private record SimilaritySource(double[] byBm, ContentSimilarity.SingleVariantScorer perVariant) {}

    private static final class FloatFilter {
        final float[] col;
        final boolean hasMin;
        final double min;
        final boolean hasMax;
        final double max;

        FloatFilter(float[] col, boolean hasMin, double min, boolean hasMax, double max) {
            this.col = col;
            this.hasMin = hasMin;
            this.min = min;
            this.hasMax = hasMax;
            this.max = max;
        }
    }

    private static final class DifficultyParams {
        final boolean hasAny;
        final float[] means;
        final float[] invStds;
        final float[] weights;
        final boolean[] active;
        final float[][] cols;

        DifficultyParams(boolean hasAny, float[] means, float[] invStds, float[] weights, boolean[] active, float[][] cols) {
            this.hasAny = hasAny;
            this.means = means;
            this.invStds = invStds;
            this.weights = weights;
            this.active = active;
            this.cols = cols;
        }
    }

    private static final class CandidateFilters {
        final boolean[] allowedMod;
        final boolean[] allowedStatus;
        final FloatFilter[] floatFilters;
        final boolean hasMinCombo;
        final double minCombo;
        final boolean hasMaxCombo;
        final double maxCombo;
        final boolean hasMinYear;
        final int minYear;
        final boolean hasMaxYear;
        final int maxYear;

        CandidateFilters(boolean[] allowedMod, boolean[] allowedStatus, FloatFilter[] floatFilters, RecommendationSettings s) {
            this.allowedMod = allowedMod;
            this.allowedStatus = allowedStatus;
            this.floatFilters = floatFilters;
            this.hasMinCombo = s.minCombo != null;
            this.minCombo = this.hasMinCombo ? s.minCombo : 0.0;
            this.hasMaxCombo = s.maxCombo != null;
            this.maxCombo = this.hasMaxCombo ? s.maxCombo : 0.0;
            this.hasMinYear = s.minYear != null;
            this.minYear = this.hasMinYear ? s.minYear : 0;
            this.hasMaxYear = s.maxYear != null;
            this.maxYear = this.hasMaxYear ? s.maxYear : 0;
        }
    }

    private static final class ScoringInputs {
        final double[] similarityByBm;
        final ContentSimilarity.SingleVariantScorer variantScorer;
        final double[] modScoreByCode;
        final double[] classScoreByBm;
        final DifficultyParams diff;
        final double wContent;
        final double wMod;
        final double wDiff;
        final double wClass;

        ScoringInputs(
                double[] similarityByBm, ContentSimilarity.SingleVariantScorer variantScorer,
                double[] modScoreByCode, double[] classScoreByBm,
                DifficultyParams diff, RecommendationConfig cfg
        ) {
            this.similarityByBm = similarityByBm;
            this.variantScorer = variantScorer;
            this.modScoreByCode = modScoreByCode;
            this.classScoreByBm = classScoreByBm;
            this.diff = diff;
            this.wContent = cfg.weight("content");
            this.wMod = cfg.weight("mod_preference");
            this.wDiff = cfg.weight("difficulty");
            this.wClass = cfg.weight("classifier");
        }
    }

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
                case STAR_RATING -> starRating;
                case "ar" -> ar;
                case "od" -> od;
                case "bpm" -> bpm;
                case "pp" -> pp == null ? Double.NaN : pp;
                default -> Double.NaN;
            };
        }
    }

    private record VariantKey(String beatmapId, String mods) {}
    private record VariantStats(long id, String bmId, String mods, double sr, double ar, double od, double bpm) {}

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
                Integer code = table.beatmapCodeById.get(score.beatmapId());
                if (code != null) {
                    wantedCodes.add(code);
                }
            }
        }
        if (nonFail.isEmpty() || wantedCodes.isEmpty()) {
            return List.of();
        }

        Map<VariantKey, VariantStats> byKey = indexWantedVariants(table, wantedCodes);
        ContentSimilarity.checkCancelled(cancelled);
        return matchPlayedVariants(nonFail, byKey, excludeRecentPlays);
    }

    private static Map<VariantKey, VariantStats> indexWantedVariants(VariantTable table, Set<Integer> wantedCodes) {
        boolean[] wantedMask = new boolean[table.beatmapCount];
        wantedCodes.forEach(c -> wantedMask[c] = true);

        Map<VariantKey, VariantStats> byKey = HashMap.newHashMap(wantedCodes.size() * 4);
        for (int r = 0; r < table.rowCount; r++) {
            int bmCode = table.beatmapCodes[r];
            if (!wantedMask[bmCode]) {
                continue;
            }
            String bmId = table.beatmapIds[bmCode];
            String canonical = Mods.canonicalizeMods(table.modNames[Byte.toUnsignedInt(table.modCodes[r])]);
            byKey.putIfAbsent(new VariantKey(bmId, canonical), new VariantStats(
                    table.variantIds[r], bmId, canonical, table.starRating[r], table.ar[r], table.od[r], table.bpm[r]));
        }
        return byKey;
    }

    private static List<PlayedVariant> matchPlayedVariants(
            List<ScoreRepository.PlayerScore> nonFail, Map<VariantKey, VariantStats> byKey, boolean excludeRecentPlays
    ) {
        List<PlayedVariant> out = new ArrayList<>(nonFail.size());
        for (ScoreRepository.PlayerScore score : nonFail) {
            String canonical;
            try {
                canonical = Mods.canonicalizeMods(score.mods());
            } catch (IllegalArgumentException _) {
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
     * Weighting parameters governing how top plays, recent plays, pp, and recency contribute to ability estimates.
     *
     * @param recencyHalfLifeDays exponential recency half-life in days
     * @param abilityTopWeight multiplier for top plays
     * @param abilityRecentWeight multiplier for recent-only plays
     * @param abilityPpWeight pp scaling weight
     */
    public record AbilityWeightParams(
            double recencyHalfLifeDays,
            double abilityTopWeight,
            double abilityRecentWeight,
            double abilityPpWeight
    ) {
        /** Extracts ability weight parameters from a {@link RecommendationSettings} payload. */
        public static AbilityWeightParams fromSettings(RecommendationSettings s) {
            return new AbilityWeightParams(
                    s.recencyHalfLifeDays, s.abilityTopWeight, s.abilityRecentWeight, s.abilityPpWeight);
        }
    }

    /**
     * Estimates weighted mean and standard deviation for {@code star_rating}, {@code ar}, {@code od},
     * {@code bpm}, and {@code pp} from the player's matched plays.
     *
     * @param table loaded beatmap variant catalog
     * @param playerScores player's stored scores
     * @param params recency and ability weighting parameters
     * @param excludeRecentPlays when {@code true}, ignores recent-only plays
     * @param cancelled optional cooperative cancellation flag
     * @return map containing {@code <feature>_mean} and {@code <feature>_std} keys for each computable feature
     * @throws ContentSimilarity.CancellationException if {@code cancelled} becomes {@code true}
     */
    public static Map<String, Double> getPlayerDifficultyProfiles(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores,
            AbilityWeightParams params, boolean excludeRecentPlays, AtomicBoolean cancelled
    ) {
        List<PlayedVariant> variants = getPlayerPlayedVariants(table, playerScores, excludeRecentPlays, cancelled);
        if (variants.isEmpty()) {
            return Map.of();
        }

        List<PlayedVariant> topPlays = variants.stream()
                .filter(v -> AbilityMath.isTopSource(v.source()) && v.pp() != null && Double.isFinite(v.pp()))
                .sorted(Comparator.comparingDouble(PlayedVariant::pp).reversed())
                .toList();

        double topPp = topPlays.isEmpty() ? 0.0 : topPlays.getFirst().pp();

        Map<String, Double> profile = new LinkedHashMap<>();
        for (String feature : PROFILE_FEATURES) {
            ContentSimilarity.checkCancelled(cancelled);
            List<PlayedVariant> sourceList = "pp".equals(feature) ? topPlays : variants;
            AbilityMath.MeanStd ms = computeFeatureProfile(feature, sourceList, topPp, params, cancelled);
            if (ms != null) {
                profile.put(feature + "_mean", ms.mean());
                profile.put(feature + "_std", ms.std());
            }
        }
        return profile;
    }

    private static AbilityMath.MeanStd computeFeatureProfile(
            String feature, List<PlayedVariant> sourceList, double topPp,
            AbilityWeightParams params, AtomicBoolean cancelled
    ) {
        List<Double> values = new ArrayList<>(sourceList.size());
        List<Double> weights = new ArrayList<>(sourceList.size());

        for (int i = 0; i < sourceList.size(); i++) {
            if ((i & 1023) == 0) {
                ContentSimilarity.checkCancelled(cancelled);
            }
            PlayedVariant v = sourceList.get(i);
            double val = v.featureValue(feature);
            double weight = Double.isFinite(val)
                    ? computeFeatureWeight(feature, v, i, topPp, params)
                    : Double.NaN;
            if (Double.isFinite(weight)) {
                values.add(val);
                weights.add(weight);
            }
        }
        return values.isEmpty() ? null : AbilityMath.weightedMeanAndStd(values, weights);
    }

    private static double computeFeatureWeight(
            String feature, PlayedVariant v, int rankIndex, double topPp, AbilityWeightParams params
    ) {
        if ("pp".equals(feature)) {
            return Math.pow(PP_RANK_DECAY, rankIndex);
        }
        double weight = AbilityMath.getAbilityScoreWeight(v.source(), v.pp(), v.createdAt(),
                params.recencyHalfLifeDays(), params.abilityTopWeight(),
                params.abilityRecentWeight(), params.abilityPpWeight());
        if (STAR_RATING.equals(feature)) {
            // Scale star-rating contributions by sqrt(pp / topPp) so low-pp passes do not drag down ability SR.
            if (v.pp() == null || !Double.isFinite(v.pp()) || topPp <= 0.0) {
                return Double.NaN;
            }
            weight *= Math.sqrt(v.pp() / topPp);
        }
        return weight;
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
        return rankVariantsInternal(
                table, new SimilaritySource(similarityByBm, null), modPreferences, difficultyProfile, categoryPreferences, settings, cancelled);
    }

    /**
     * Ranks candidate variants using per-variant content similarity against a single seed variant row.
     */
    public static VariantTable.VariantRows rankVariantsForSeed(
            VariantTable table, ContentSimilarity.SingleVariantScorer variantScorer,
            Map<String, Double> modPreferences, Map<String, Double> difficultyProfile,
            Map<String, Double> categoryPreferences, RecommendationSettings settings, AtomicBoolean cancelled
    ) {
        return rankVariantsInternal(
                table, new SimilaritySource(null, variantScorer), modPreferences, difficultyProfile, categoryPreferences, settings, cancelled);
    }

    private static VariantTable.VariantRows rankVariantsInternal(
            VariantTable table, SimilaritySource similarity,
            Map<String, Double> modPreferences, Map<String, Double> difficultyProfile,
            Map<String, Double> categoryPreferences, RecommendationSettings settings, AtomicBoolean cancelled
    ) {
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

        DifficultyParams diff = extractDifficultyParams(table, difficultyProfile, settings);
        FloatFilter[] activeFilters = buildActiveFloatFilters(table, settings, starWindow);
        CandidateFilters filters = new CandidateFilters(allowedMod, allowedStatus, activeFilters, settings);
        ScoringInputs scoring = new ScoringInputs(
                similarity.byBm(), similarity.perVariant(), modScoreByCode, classScoreByBm, diff, config);

        VariantTable.VariantRows matched = filterAndScoreCandidates(table, filters, scoring, cancelled);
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
        if (log.isInfoEnabled()) {
            log.info("Rank variants ({} matched -> {} returned): {}ms",
                    matched.size(), outLen, String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        }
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
        Double mean = profile.get("star_rating_mean");
        Double std = profile.get("star_rating_std");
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

    private static DifficultyParams extractDifficultyParams(
            VariantTable table, Map<String, Double> profile, RecommendationSettings s
    ) {
        int n = DIFF_KEYS.length;
        float[] means = new float[n];
        float[] invStds = new float[n];
        float[] weights = new float[n];
        boolean[] active = new boolean[n];
        boolean any = false;
        if (!profile.isEmpty()) {
            for (int f = 0; f < n; f++) {
                String key = DIFF_KEYS[f];
                Double w = s.difficultyFeatureWeights.get(key);
                Double m = profile.get(key + "_mean");
                Double sd = profile.get(key + "_std");
                if (w != null && m != null && sd != null && Double.isFinite(m) && Double.isFinite(sd)) {
                    means[f] = m.floatValue();
                    invStds[f] = (float) (1.0 / Math.max(sd, s.difficultyStdFloors.getOrDefault(key, 0.0)));
                    weights[f] = w.floatValue();
                    active[f] = true;
                    any = true;
                }
            }
        }
        return new DifficultyParams(any, means, invStds, weights, active,
                new float[][]{table.starRating, table.ar, table.od, table.bpm});
    }

    private static FloatFilter[] buildActiveFloatFilters(
            VariantTable table, RecommendationSettings s, StarWindow starWindow
    ) {
        List<FloatFilter> filters = new ArrayList<>(7);
        addFloatFilter(filters, table.starRating, starWindow.minStars(), starWindow.maxStars());
        addFloatFilter(filters, table.bpm, s.minBpm, s.maxBpm);
        addFloatFilter(filters, table.pp, s.minPp, s.maxPp);
        addFloatFilter(filters, table.ar, s.minAr, s.maxAr);
        addFloatFilter(filters, table.od, s.minOd, s.maxOd);
        addFloatFilter(filters, table.lengthSeconds, s.minLength, s.maxLength);
        addFloatFilter(filters, table.circleSize, s.minCs, s.maxCs);
        return filters.toArray(FloatFilter[]::new);
    }

    private static VariantTable.VariantRows filterAndScoreCandidates(
            VariantTable table, CandidateFilters filters, ScoringInputs scoring, AtomicBoolean cancelled
    ) {
        int numChunks = chunkCountFor(table.rowCount);
        RowBuffer[] chunkBuffers = new RowBuffer[numChunks];
        forEachChunk(table.rowCount, numChunks, (chunkIdx, start, end) ->
                chunkBuffers[chunkIdx] = scoreChunk(table, filters, scoring, start, end, cancelled));
        ContentSimilarity.checkCancelled(cancelled);
        return mergeChunkBuffers(table, chunkBuffers);
    }

    private static double resolveRowSimilarity(
            VariantTable table, int r, int bmCode, int modCode, CandidateFilters filters, ScoringInputs scoring
    ) {
        if (!filters.allowedMod[modCode]
                || !filters.allowedStatus[Byte.toUnsignedInt(table.statusCodes[r])]) {
            return Double.NaN;
        }
        if (scoring.variantScorer != null) {
            if (scoring.variantScorer.isExcluded(bmCode) || !matchesFilters(table, r, filters)) {
                return Double.NaN;
            }
            return scoring.variantScorer.scoreRow(table, r);
        }
        double contentSim = scoring.similarityByBm[bmCode];
        return (Double.isNaN(contentSim) || !matchesFilters(table, r, filters)) ? Double.NaN : contentSim;
    }

    private static RowBuffer scoreChunk(
            VariantTable table, CandidateFilters filters, ScoringInputs scoring,
            int start, int end, AtomicBoolean cancelled
    ) {
        RowBuffer buf = new RowBuffer(Math.min(end - start, 4096), end - start);
        for (int r = start; r < end; r++) {
            if ((r & CANCEL_CHECK_MASK) == 0 && ContentSimilarity.isCancelled(cancelled)) {
                return buf;
            }
            int bmCode = table.beatmapCodes[r];
            int modCode = Byte.toUnsignedInt(table.modCodes[r]);
            double contentSim = resolveRowSimilarity(table, r, bmCode, modCode, filters, scoring);
            if (Double.isNaN(contentSim)) {
                continue;
            }
            double diffScore = computeDifficultyScore(scoring.diff, r);
            double modScore = scoring.modScoreByCode[modCode];
            double classScore = scoring.classScoreByBm[bmCode];
            double finalScore = scoring.wContent * contentSim
                    + scoring.wMod * modScore
                    + scoring.wDiff * diffScore
                    + scoring.wClass * classScore;
            buf.add(r, (float) contentSim, (float) modScore, (float) diffScore, (float) classScore, (float) finalScore);
        }
        return buf;
    }

    private static boolean matchesFilters(VariantTable table, int row, CandidateFilters filters) {
        for (FloatFilter f : filters.floatFilters) {
            float v = f.col[row];
            if (Float.isNaN(v) || (f.hasMin && v < f.min) || (f.hasMax && v > f.max)) {
                return false;
            }
        }
        return matchesComboAndYear(table, row, filters);
    }

    private static boolean matchesComboAndYear(VariantTable table, int row, CandidateFilters filters) {
        if (filters.hasMinCombo || filters.hasMaxCombo) {
            int combo = table.maxCombo[row];
            if (combo == VariantTable.NULL_INT
                    || (filters.hasMinCombo && combo < filters.minCombo)
                    || (filters.hasMaxCombo && combo > filters.maxCombo)) {
                return false;
            }
        }
        if (filters.hasMinYear || filters.hasMaxYear) {
            short year = table.year[row];
            return (!filters.hasMinYear || year >= filters.minYear) && (!filters.hasMaxYear || year <= filters.maxYear);
        }
        return true;
    }

    private static double computeDifficultyScore(DifficultyParams diff, int row) {
        if (!diff.hasAny) {
            return NEUTRAL_DIFF_SCORE;
        }
        float weightedSqSum = 0f;
        float totalWeight = 0f;
        for (int f = 0; f < diff.active.length; f++) {
            if (!diff.active[f]) {
                continue;
            }
            float val = diff.cols[f][row];
            if (Float.isFinite(val)) {
                float z = (val - diff.means[f]) * diff.invStds[f];
                weightedSqSum += (z * z) * diff.weights[f];
                totalWeight += diff.weights[f];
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
        float[] content = new float[total];
        float[] mod = new float[total];
        float[] diff = new float[total];
        float[] classifier = new float[total];
        float[] finalScore = new float[total];
        IntStream stream = (bufs.length > 1 && total >= PARALLEL_THRESHOLD)
                ? IntStream.range(0, bufs.length).parallel()
                : IntStream.range(0, bufs.length);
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
        forEachChunk(count, chunkCountFor(count), (_, start, end) -> {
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
        int[] outRows = new int[outLen];
        int[] srcRows = matched.rows();
        float[] outC = new float[outLen];
        float[] outM = new float[outLen];
        float[] outD = new float[outLen];
        float[] outCl = new float[outLen];
        float[] outF = new float[outLen];
        float[] srcC = matched.contentScores();
        float[] srcM = matched.modScores();
        float[] srcD = matched.difficultyScores();
        float[] srcCl = matched.classifierScores();
        float[] srcF = matched.finalScores();

        forEachChunk(outLen, chunkCountFor(outLen), (_, start, end) -> {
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
                : Math.clamp(Runtime.getRuntime().availableProcessors() * 2L, 2, MAX_PARALLEL_CHUNKS);
    }

    private static void forEachChunk(int length, int numChunks, ChunkConsumer action) {
        if (numChunks <= 1) {
            action.accept(0, 0, length);
            return;
        }
        int chunkSize = (length + numChunks - 1) / numChunks;
        IntStream.range(0, numChunks).parallel().forEach(chunkIdx -> {
            int start = chunkIdx * chunkSize;
            int end = Math.min(length, start + chunkSize);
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
        int i = 0;
        while (i < outLen) {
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
            float va = keyArrays[k][a];
            float vb = keyArrays[k][b];
            boolean aNaN = Float.isNaN(va);
            boolean bNaN = Float.isNaN(vb);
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

    private static void addFloatFilter(List<FloatFilter> out, float[] col, Double min, Double max) {
        boolean hasMin = min != null && Double.isFinite(min);
        boolean hasMax = max != null && Double.isFinite(max);
        if (hasMin || hasMax) {
            out.add(new FloatFilter(col, hasMin, hasMin ? min : 0.0, hasMax, hasMax ? max : 0.0));
        }
    }

    private static final class RowBuffer {
        final int maxCap;
        int[] rows;
        float[] content;
        float[] mod;
        float[] diff;
        float[] classifier;
        float[] finalScore;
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
                int cap = Math.min(maxCap, rows.length << 1);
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
        Set<String> requested = normalizedModSet(requestedMods);
        Set<String> gameplayReq = new HashSet<>(requested);
        gameplayReq.remove("NM");
        Set<String> excluded = normalizedModSet(excludedMods);
        Set<String> gameplayExcl = new HashSet<>(excluded);
        gameplayExcl.remove("NM");

        boolean[] mask = new boolean[modNames.length];
        for (int i = 0; i < modNames.length; i++) {
            mask[i] = isModAllowed(modNames[i], requested, gameplayReq, exactMods, excluded, gameplayExcl);
        }
        return mask;
    }

    private static boolean isModAllowed(
            String mods, Set<String> requested, Set<String> gameplayReq,
            boolean exactMods, Set<String> excluded, Set<String> gameplayExcl
    ) {
        if (mods == null) {
            return false;
        }
        boolean isNm = "NM".equals(mods);
        Set<String> variantMods = isNm ? Set.of() : new HashSet<>(Mods.parseModString(mods));
        if (!matchesRequestedMods(isNm, variantMods, requested, gameplayReq, exactMods)) {
            return false;
        }
        if (isNm && excluded.contains("NM")) {
            return false;
        }
        return gameplayExcl.isEmpty() || variantMods.stream().noneMatch(gameplayExcl::contains);
    }

    private static boolean matchesRequestedMods(
            boolean isNm, Set<String> variantMods, Set<String> requested, Set<String> gameplayReq, boolean exactMods
    ) {
        if (requested.isEmpty()) {
            return true;
        }
        if (exactMods) {
            return variantMods.equals(gameplayReq);
        }
        return isNm ? requested.contains("NM") : gameplayReq.containsAll(variantMods);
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
