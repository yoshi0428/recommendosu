package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;

import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import com.recommendosu.shared.dto.Recommendation;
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
 * Difficulty profiling, beatmap-first parallel candidate filtering + inline classifier scoring,
 * and 8-byte/row packed {@code long[]} sorting with top-{@code limit} materialization.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the ability-profile, Gaussian difficulty match,
 * star-window, and composite ranking equations.
 */
public final class VariantRanking {
    private static final Logger log = LoggerFactory.getLogger(VariantRanking.class);
    private static final int PARALLEL_THRESHOLD = 32_768;
    private static final int MAX_PARALLEL_CHUNKS = 32;
    private static final int BM_CANCEL_CHECK_MASK = 1_023;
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

    private static final class SimilaritySource {
        final double[] byBm;
        final ContentSimilarity.SingleVariantScorer perVariant;

        SimilaritySource(double[] byBm, ContentSimilarity.SingleVariantScorer perVariant) {
            this.byBm = byBm;
            this.perVariant = perVariant;
        }
    }

    private enum FilterColumn {
        STAR_RATING, PP, BPM, AR, OD, LENGTH, CS
    }

    private record FloatFilter(FilterColumn column, boolean hasMin, double min, boolean hasMax, double max) {
        float valueAt(VariantTable table, int row, int bmCode, int modCode) {
            return switch (column) {
                case STAR_RATING -> table.starRating[row];
                case PP -> table.pp[row];
                case BPM -> table.bpmFor(bmCode, modCode);
                case AR -> table.arFor(bmCode, modCode);
                case OD -> table.odFor(bmCode, modCode);
                case LENGTH -> table.lengthSecondsFor(bmCode, modCode);
                case CS -> table.circleSizeFor(bmCode, modCode);
            };
        }
    }

    private enum SortKeyKind {
        FINAL_SCORE, CONTENT_SIMILARITY, MOD_PREFERENCE, DIFFICULTY_SCORE, CLASSIFIER_SCORE, TABLE_COLUMN
    }

    private record ResolvedSortKey(SortKeyKind kind, String columnName) {
        static ResolvedSortKey of(String key) {
            return switch (key) {
                case "final_score" -> new ResolvedSortKey(SortKeyKind.FINAL_SCORE, key);
                case "content_similarity" -> new ResolvedSortKey(SortKeyKind.CONTENT_SIMILARITY, key);
                case "mod_preference" -> new ResolvedSortKey(SortKeyKind.MOD_PREFERENCE, key);
                case "difficulty_score" -> new ResolvedSortKey(SortKeyKind.DIFFICULTY_SCORE, key);
                case "classifier_score" -> new ResolvedSortKey(SortKeyKind.CLASSIFIER_SCORE, key);
                default -> new ResolvedSortKey(SortKeyKind.TABLE_COLUMN, key);
            };
        }
    }

    private static final class DifficultyParams {
        final boolean hasAny;
        final float[] means;
        final float[] invStds;
        final float[] weights;
        final boolean[] active;

        DifficultyParams(boolean hasAny, float[] means, float[] invStds, float[] weights, boolean[] active) {
            this.hasAny = hasAny;
            this.means = means;
            this.invStds = invStds;
            this.weights = weights;
            this.active = active;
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
        final boolean hasMinDate;
        final int minDateYmd;
        final boolean hasMaxDate;
        final int maxDateYmd;

        CandidateFilters(boolean[] allowedMod, boolean[] allowedStatus, FloatFilter[] floatFilters, RecommendationSettings s) {
            this.allowedMod = allowedMod;
            this.allowedStatus = allowedStatus;
            this.floatFilters = floatFilters;
            this.hasMinCombo = s.minCombo != null;
            this.minCombo = this.hasMinCombo ? s.minCombo : 0.0;
            this.hasMaxCombo = s.maxCombo != null;
            this.maxCombo = this.hasMaxCombo ? s.maxCombo : 0.0;
            Integer resolvedMin = s.resolvedMinDateYmd();
            Integer resolvedMax = s.resolvedMaxDateYmd();
            this.hasMinDate = resolvedMin != null;
            this.minDateYmd = this.hasMinDate ? resolvedMin : 0;
            this.hasMaxDate = resolvedMax != null;
            this.maxDateYmd = this.hasMaxDate ? resolvedMax : 0;
        }
    }

    private static final class ScoringInputs implements VariantTable.RowScorer {
        final VariantTable table;
        final double[] similarityByBm;
        final ContentSimilarity.SingleVariantScorer variantScorer;
        final double[] modScoreByCode;
        final ClassifierInfluence.PreparedPreferences classifier;
        final DifficultyParams diff;
        final double wContent;
        final double wMod;
        final double wDiff;
        final double wClass;

        ScoringInputs(
                VariantTable table, SimilaritySource similarity, double[] modScoreByCode,
                ClassifierInfluence.PreparedPreferences classifier, DifficultyParams diff, RecommendationConfig cfg
        ) {
            this.table = table;
            this.similarityByBm = similarity.byBm;
            this.variantScorer = similarity.perVariant;
            this.modScoreByCode = modScoreByCode;
            this.classifier = classifier;
            this.diff = diff;
            this.wContent = cfg.weight("content");
            this.wMod = cfg.weight("mod_preference");
            this.wDiff = cfg.weight("difficulty");
            this.wClass = cfg.weight("classifier");
        }

        double contentSimFor(int row, int bmCode) {
            return variantScorer != null ? variantScorer.scoreRow(table, row) : similarityByBm[bmCode];
        }

        @Override
        public Recommendation materialize(int row, ContentSimilarity.MatchedPlay match) {
            int bmCode = table.beatmapCode(row);
            int modCode = Byte.toUnsignedInt(table.modCodes[row]);
            double contentSim = contentSimFor(row, bmCode);
            double diffScore = computeDifficultyScore(table, diff, row, bmCode, modCode);
            double modScore = modScoreByCode[modCode];
            double classScore = classifier.scoreBeatmap(table, bmCode);
            double finalScore = wContent * contentSim + wMod * modScore + wDiff * diffScore + wClass * classScore;
            return table.materialize(
                    row, (float) contentSim, (float) modScore, (float) diffScore, (float) classScore,
                    (float) finalScore, match);
        }

        @Override
        public long estimatedBytes() {
            return (similarityByBm != null ? similarityByBm.length * 8L : 0L)
                    + modScoreByCode.length * 8L + 256L;
        }

        float computeSortKey(int r, int bmCode, int modCode, double contentSim, double classScore, ResolvedSortKey key) {
            return switch (key.kind()) {
                case FINAL_SCORE -> {
                    double diffScore = computeDifficultyScore(table, diff, r, bmCode, modCode);
                    yield (float) (wContent * contentSim + wMod * modScoreByCode[modCode]
                            + wDiff * diffScore + wClass * classScore);
                }
                case CONTENT_SIMILARITY -> (float) contentSim;
                case MOD_PREFERENCE -> (float) modScoreByCode[modCode];
                case DIFFICULTY_SCORE -> (float) computeDifficultyScore(table, diff, r, bmCode, modCode);
                case CLASSIFIER_SCORE -> (float) classScore;
                case TABLE_COLUMN -> (float) table.featureAsDouble(r, key.columnName());
            };
        }
    }

    private static final class RankingContext {
        final CandidateFilters filters;
        final ScoringInputs scoring;
        final ResolvedSortKey primaryKey;

        RankingContext(CandidateFilters filters, ScoringInputs scoring, ResolvedSortKey primaryKey) {
            this.filters = filters;
            this.scoring = scoring;
            this.primaryKey = primaryKey;
        }
    }

    /** Catalog-matched mod variant joined with a player's non-failed score for ability profiling. */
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
                int code = table.beatmapCodeOf(score.beatmapId());
                if (code >= 0) {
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
        Map<VariantKey, VariantStats> byKey = HashMap.newHashMap(wantedCodes.size() * 4);
        for (int bmCode : wantedCodes) {
            String bmId = table.beatmapId(bmCode);
            for (int r = table.bmRowStart(bmCode), end = table.bmRowEnd(bmCode); r < end; r++) {
                addVariantStats(table, r, bmCode, bmId, byKey);
            }
        }
        return byKey;
    }

    private static void addVariantStats(
            VariantTable table, int r, int bmCode, String bmId, Map<VariantKey, VariantStats> byKey
    ) {
        int modCode = Byte.toUnsignedInt(table.modCodes[r]);
        String canonical = Mods.canonicalizeMods(table.modNames[modCode]);
        byKey.putIfAbsent(new VariantKey(bmId, canonical), new VariantStats(
                table.variantIdAt(r), bmId, canonical,
                table.starRating[r], table.arFor(bmCode, modCode), table.odFor(bmCode, modCode), table.bpmFor(bmCode, modCode)));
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

    /** Weighting parameters governing how top plays, recent plays, pp, and recency contribute to ability estimates. */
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

    /** Estimates weighted mean and standard deviation for {@code star_rating}, {@code ar}, {@code od}, {@code bpm}, and {@code pp}. */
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

    /** Filters all catalog variants against user constraints, computes composite scores, and sorts descending. */
    public static VariantTable.VariantRows rankVariants(
            VariantTable table, double[] similarityByBm, Map<String, Double> modPreferences,
            Map<String, Double> difficultyProfile, Map<String, Double> categoryPreferences,
            RecommendationSettings settings, AtomicBoolean cancelled
    ) {
        ContentSimilarity.checkCancelled(cancelled);
        return rankVariantsInternal(
                table, new SimilaritySource(similarityByBm, null), modPreferences, difficultyProfile, categoryPreferences, settings, cancelled);
    }

    /** Ranks candidate variants using per-variant content similarity against a single seed variant row. */
    public static VariantTable.VariantRows rankVariantsForSeed(
            VariantTable table, ContentSimilarity.SingleVariantScorer variantScorer,
            Map<String, Double> modPreferences, Map<String, Double> difficultyProfile,
            Map<String, Double> categoryPreferences, RecommendationSettings settings, AtomicBoolean cancelled
    ) {
        return rankVariantsInternal(
                table, new SimilaritySource(null, variantScorer), modPreferences, difficultyProfile, categoryPreferences, settings, cancelled);
    }

    /**
     * Precomputes a beatmap-level eligibility mask indicating which beatmaps have at least one variant
     * satisfying all active request filters (status, mods, star window, combo, date, and stat bounds).
     */
    static boolean[] computeEligibleBeatmapMask(
            VariantTable table, Map<String, Double> difficultyProfile, RecommendationSettings settings,
            Set<String> excludedIds, AtomicBoolean cancelled
    ) {
        CandidateFilters filters = buildCandidateFilters(table, difficultyProfile, settings);
        boolean[] excludedMask = table.beatmapMaskForIds(excludedIds);
        boolean[] eligible = new boolean[table.beatmapCount];
        forEachChunk(table.beatmapCount, chunkCountFor(table.rowCount), (_, startBm, endBm) ->
                markEligibleBeatmapChunk(table, excludedMask, filters, eligible, startBm, endBm, cancelled));
        ContentSimilarity.checkCancelled(cancelled);
        return eligible;
    }

    private static void markEligibleBeatmapChunk(
            VariantTable table, boolean[] excludedMask, CandidateFilters filters,
            boolean[] eligible, int startBm, int endBm, AtomicBoolean cancelled
    ) {
        for (int bm = startBm; bm < endBm; bm++) {
            if ((bm & BM_CANCEL_CHECK_MASK) == 0 && ContentSimilarity.isCancelled(cancelled)) {
                return;
            }
            if (passesBeatmapEligibility(table, bm, excludedMask, filters)
                    && hasAnyMatchingVariant(table, bm, filters)) {
                eligible[bm] = true;
            }
        }
    }

    private static boolean passesBeatmapEligibility(
            VariantTable table, int bm, boolean[] excludedMask, CandidateFilters filters
    ) {
        return table.nmRowByBeatmapCode[bm] >= 0
                && !excludedMask[bm]
                && filters.allowedStatus[Byte.toUnsignedInt(table.statusCodes[bm])]
                && matchesComboAndDate(table, bm, filters);
    }

    private static boolean hasAnyMatchingVariant(VariantTable table, int bm, CandidateFilters filters) {
        for (int r = table.bmRowStart(bm), end = table.bmRowEnd(bm); r < end; r++) {
            int modCode = Byte.toUnsignedInt(table.modCodes[r]);
            if (filters.allowedMod[modCode] && matchesFloatFilters(table, r, bm, modCode, filters)) {
                return true;
            }
        }
        return false;
    }

    private static CandidateFilters buildCandidateFilters(
            VariantTable table, Map<String, Double> difficultyProfile, RecommendationSettings settings
    ) {
        settings.validateRanges();
        StarWindow starWindow = resolveStarWindow(settings, difficultyProfile);
        boolean[] allowedMod = buildModMask(table.modNames, settings.mods, settings.exactMods, settings.excludedMods);
        boolean[] allowedStatus = table.statusMaskFor(settings.resolvedBeatmapStatuses());
        FloatFilter[] activeFilters = buildActiveFloatFilters(settings, starWindow);
        return new CandidateFilters(allowedMod, allowedStatus, activeFilters, settings);
    }

    private static VariantTable.VariantRows rankVariantsInternal(
            VariantTable table, SimilaritySource similarity,
            Map<String, Double> modPreferences, Map<String, Double> difficultyProfile,
            Map<String, Double> categoryPreferences, RecommendationSettings settings, AtomicBoolean cancelled
    ) {
        long startNs = System.nanoTime();
        CandidateFilters filters = buildCandidateFilters(table, difficultyProfile, settings);

        RecommendationConfig config = settings.recommendationConfig;
        double[] modScoreByCode = new double[table.modNames.length];
        for (int i = 0; i < table.modNames.length; i++) {
            modScoreByCode[i] = modPreferences.getOrDefault(table.modNames[i], 0.0);
        }

        ClassifierInfluence.PreparedPreferences classifier = config.weight("classifier") > 0.0
                ? ClassifierInfluence.PreparedPreferences.prepare(categoryPreferences)
                : ClassifierInfluence.PreparedPreferences.INACTIVE;

        DifficultyParams diff = extractDifficultyParams(difficultyProfile, settings);
        ScoringInputs scoring = new ScoringInputs(table, similarity, modScoreByCode, classifier, diff, config);

        List<String> rawKeys = (config.sortKeys == null || config.sortKeys.isEmpty())
                ? ScoringDefaults.SORT_KEYS
                : config.sortKeys;
        ResolvedSortKey[] sortKeys = new ResolvedSortKey[rawKeys.size()];
        for (int k = 0; k < rawKeys.size(); k++) {
            sortKeys[k] = ResolvedSortKey.of(rawKeys.get(k));
        }

        long[] packed = filterAndPackCandidates(table, filters, scoring, sortKeys[0], cancelled);
        int matchedCount = packed.length;
        if (matchedCount == 0) {
            return VariantTable.VariantRows.empty(table);
        }
        ContentSimilarity.checkCancelled(cancelled);

        Arrays.parallelSort(packed);
        ContentSimilarity.checkCancelled(cancelled);

        int outLen = Math.min(matchedCount, settings.limit);
        if (sortKeys.length > 1) {
            resolveSecondaryTies(scoring, packed, matchedCount, outLen, sortKeys);
        }
        ContentSimilarity.checkCancelled(cancelled);

        VariantTable.VariantRows result = materializeTopRows(scoring, packed, outLen);
        if (log.isInfoEnabled()) {
            log.info("Rank variants ({} matched -> {} returned): {}ms",
                    matchedCount, outLen, String.format(Locale.US, "%.1f", (System.nanoTime() - startNs) / 1e6));
        }
        return result;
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
            Map<String, Double> profile, RecommendationSettings s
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
        return new DifficultyParams(any, means, invStds, weights, active);
    }

    private static FloatFilter[] buildActiveFloatFilters(
            RecommendationSettings s, StarWindow starWindow
    ) {
        List<FloatFilter> filters = new ArrayList<>(7);
        addFloatFilter(filters, FilterColumn.STAR_RATING, starWindow.minStars(), starWindow.maxStars());
        addFloatFilter(filters, FilterColumn.PP, s.minPp, s.maxPp);
        addFloatFilter(filters, FilterColumn.BPM, s.minBpm, s.maxBpm);
        addFloatFilter(filters, FilterColumn.AR, s.minAr, s.maxAr);
        addFloatFilter(filters, FilterColumn.OD, s.minOd, s.maxOd);
        addFloatFilter(filters, FilterColumn.LENGTH, s.minLength, s.maxLength);
        addFloatFilter(filters, FilterColumn.CS, s.minCs, s.maxCs);
        return filters.toArray(FloatFilter[]::new);
    }

    private static long[] filterAndPackCandidates(
            VariantTable table, CandidateFilters filters, ScoringInputs scoring,
            ResolvedSortKey primaryKey, AtomicBoolean cancelled
    ) {
        RankingContext ctx = new RankingContext(filters, scoring, primaryKey);
        int numChunks = chunkCountFor(table.rowCount);
        LongBuffer[] chunkBuffers = new LongBuffer[numChunks];
        forEachChunk(table.beatmapCount, numChunks, (chunkIdx, startBm, endBm) ->
                chunkBuffers[chunkIdx] = scoreBeatmapChunk(ctx, startBm, endBm, cancelled));
        ContentSimilarity.checkCancelled(cancelled);
        return mergeLongBuffers(chunkBuffers);
    }

    private static LongBuffer scoreBeatmapChunk(
            RankingContext ctx, int startBm, int endBm, AtomicBoolean cancelled
    ) {
        VariantTable table = ctx.scoring.table;
        int maxRows = table.bmRowEnd(endBm - 1) - table.bmRowStart(startBm);
        LongBuffer buf = new LongBuffer(Math.min(maxRows, 4096), maxRows);
        for (int bm = startBm; bm < endBm; bm++) {
            if ((bm & BM_CANCEL_CHECK_MASK) == 0 && ContentSimilarity.isCancelled(cancelled)) {
                return buf;
            }
            if (isBeatmapEligible(table, bm, ctx.filters, ctx.scoring)) {
                double bmSim = ctx.scoring.variantScorer == null ? ctx.scoring.similarityByBm[bm] : Double.NaN;
                double classScore = ctx.scoring.classifier.scoreBeatmap(table, bm);
                scoreBeatmapVariants(ctx, bm, bmSim, classScore, buf);
            }
        }
        return buf;
    }

    private static boolean isBeatmapEligible(
            VariantTable table, int bm, CandidateFilters filters, ScoringInputs scoring
    ) {
        if (!filters.allowedStatus[Byte.toUnsignedInt(table.statusCodes[bm])]
                || !matchesComboAndDate(table, bm, filters)) {
            return false;
        }
        return scoring.variantScorer != null
                ? !scoring.variantScorer.isExcluded(bm)
                : !Double.isNaN(scoring.similarityByBm[bm]);
    }

    private static void scoreBeatmapVariants(
            RankingContext ctx, int bm, double bmSim, double classScore, LongBuffer buf
    ) {
        VariantTable table = ctx.scoring.table;
        for (int r = table.bmRowStart(bm), end = table.bmRowEnd(bm); r < end; r++) {
            int modCode = Byte.toUnsignedInt(table.modCodes[r]);
            if (!ctx.filters.allowedMod[modCode] || !matchesFloatFilters(table, r, bm, modCode, ctx.filters)) {
                continue;
            }
            double contentSim = ctx.scoring.variantScorer != null ? ctx.scoring.variantScorer.scoreRow(table, r) : bmSim;
            float keyVal = ctx.scoring.computeSortKey(r, bm, modCode, contentSim, classScore, ctx.primaryKey);
            buf.add(packRow(keyVal, r));
        }
    }

    private static long packRow(float primaryKeyValue, int row) {
        return (((long) descendingFloatBits(primaryKeyValue)) << 32) | (row & 0xFFFFFFFFL);
    }

    private static long[] mergeLongBuffers(LongBuffer[] bufs) {
        int[] offsets = new int[bufs.length];
        int total = 0;
        for (int c = 0; c < bufs.length; c++) {
            offsets[c] = total;
            total += bufs[c].count;
        }
        if (total == 0) {
            return new long[0];
        }
        if (bufs.length == 1 && bufs[0].data.length == total) {
            return bufs[0].data;
        }
        long[] merged = new long[total];
        IntStream stream = (bufs.length > 1 && total >= PARALLEL_THRESHOLD)
                ? IntStream.range(0, bufs.length).parallel()
                : IntStream.range(0, bufs.length);
        stream.forEach(c -> {
            LongBuffer b = bufs[c];
            if (b.count > 0) {
                System.arraycopy(b.data, 0, merged, offsets[c], b.count);
            }
        });
        return merged;
    }

    private static final class TieBreakContext {
        final ScoringInputs scoring;
        final ResolvedSortKey[] sortKeys;
        final boolean needContent;
        final boolean needClassifier;

        TieBreakContext(ScoringInputs scoring, ResolvedSortKey[] sortKeys, boolean needContent, boolean needClassifier) {
            this.scoring = scoring;
            this.sortKeys = sortKeys;
            this.needContent = needContent;
            this.needClassifier = needClassifier;
        }
    }

    private static final class TieScratch {
        int[] rows = new int[32];
        float[] secValues = new float[32 * 4];
        int[] order = new int[32];

        void ensureCapacity(int runLen, int secCount) {
            if (rows.length < runLen) {
                rows = new int[runLen];
                order = new int[runLen];
            }
            int needed = runLen * secCount;
            if (secValues.length < needed) {
                secValues = new float[needed];
            }
        }
    }

    private static void resolveSecondaryTies(
            ScoringInputs scoring, long[] packed, int count, int outLen, ResolvedSortKey[] sortKeys
    ) {
        boolean needContent = false;
        boolean needClassifier = false;
        for (int k = 1; k < sortKeys.length; k++) {
            SortKeyKind kind = sortKeys[k].kind();
            needContent |= kind == SortKeyKind.CONTENT_SIMILARITY || kind == SortKeyKind.FINAL_SCORE;
            needClassifier |= kind == SortKeyKind.CLASSIFIER_SCORE || kind == SortKeyKind.FINAL_SCORE;
        }
        TieBreakContext ctx = new TieBreakContext(scoring, sortKeys, needContent, needClassifier);
        int numChunks = chunkCountFor(outLen);
        if (numChunks <= 1) {
            resolveTieRange(ctx, packed, count, 0, outLen);
            return;
        }
        int[] bounds = computeTieChunkBounds(packed, outLen, numChunks);
        IntStream.range(0, numChunks).parallel().forEach(c -> {
            if (bounds[c] < bounds[c + 1]) {
                resolveTieRange(ctx, packed, count, bounds[c], bounds[c + 1]);
            }
        });
    }

    private static int[] computeTieChunkBounds(long[] packed, int outLen, int numChunks) {
        int[] bounds = new int[numChunks + 1];
        bounds[numChunks] = outLen;
        int chunkSize = (outLen + numChunks - 1) / numChunks;
        for (int c = 1; c < numChunks; c++) {
            int pos = Math.clamp((long) c * chunkSize, bounds[c - 1], outLen);
            while (pos > 0 && pos < outLen && (packed[pos] >>> 32) == (packed[pos - 1] >>> 32)) {
                pos++;
            }
            bounds[c] = pos;
        }
        return bounds;
    }

    private static void resolveTieRange(TieBreakContext ctx, long[] packed, int count, int start, int end) {
        TieScratch scratch = new TieScratch();
        int i = start;
        while (i < end) {
            long primaryKeyBits = packed[i] >>> 32;
            int runEnd = i + 1;
            while (runEnd < count && (packed[runEnd] >>> 32) == primaryKeyBits) {
                runEnd++;
            }
            if (runEnd - i > 1) {
                sortTiedRun(ctx, scratch, packed, i, runEnd - i);
            }
            i = runEnd;
        }
    }

    private static void sortTiedRun(TieBreakContext ctx, TieScratch scratch, long[] packed, int start, int runLen) {
        ScoringInputs scoring = ctx.scoring;
        VariantTable table = scoring.table;
        int secCount = ctx.sortKeys.length - 1;
        scratch.ensureCapacity(runLen, secCount);
        int[] tiedRows = scratch.rows;
        float[] secValues = scratch.secValues;

        for (int idx = 0; idx < runLen; idx++) {
            int row = (int) packed[start + idx];
            tiedRows[idx] = row;
            int bmCode = table.beatmapCode(row);
            int modCode = Byte.toUnsignedInt(table.modCodes[row]);
            double contentSim = ctx.needContent ? scoring.contentSimFor(row, bmCode) : 0.0;
            double classScore = ctx.needClassifier ? scoring.classifier.scoreBeatmap(table, bmCode) : 0.0;
            int base = idx * secCount;
            for (int k = 0; k < secCount; k++) {
                secValues[base + k] = scoring.computeSortKey(row, bmCode, modCode, contentSim, classScore, ctx.sortKeys[k + 1]);
            }
        }
        sortTiedOrder(scratch, runLen, secCount);
        long highBits = packed[start] & 0xFFFFFFFF00000000L;
        for (int idx = 0; idx < runLen; idx++) {
            packed[start + idx] = highBits | (tiedRows[scratch.order[idx]] & 0xFFFFFFFFL);
        }
    }

    private static void sortTiedOrder(TieScratch scratch, int runLen, int secCount) {
        int[] order = scratch.order;
        if (runLen <= 32) {
            for (int i = 0; i < runLen; i++) {
                int j = i;
                while (j > 0 && compareSecondaryKeys(i, order[j - 1], scratch, secCount) < 0) {
                    order[j] = order[j - 1];
                    j--;
                }
                order[j] = i;
            }
            return;
        }
        Integer[] boxed = new Integer[runLen];
        for (int i = 0; i < runLen; i++) {
            boxed[i] = i;
        }
        Arrays.sort(boxed, (a, b) -> compareSecondaryKeys(a, b, scratch, secCount));
        for (int i = 0; i < runLen; i++) {
            order[i] = boxed[i];
        }
    }

    private static int compareSecondaryKeys(int a, int b, TieScratch scratch, int secCount) {
        float[] secValues = scratch.secValues;
        int baseA = a * secCount;
        int baseB = b * secCount;
        for (int k = 0; k < secCount; k++) {
            float va = secValues[baseA + k];
            float vb = secValues[baseB + k];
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
        return Integer.compare(scratch.rows[a], scratch.rows[b]);
    }

    private static VariantTable.VariantRows materializeTopRows(ScoringInputs scoring, long[] packed, int outLen) {
        VariantTable table = scoring.table;
        int[] outRows = new int[outLen];
        if (outLen * 20L > scoring.estimatedBytes()) {
            forEachChunk(outLen, chunkCountFor(outLen), (_, start, end) -> {
                for (int i = start; i < end; i++) {
                    outRows[i] = (int) packed[i];
                }
            });
            return VariantTable.VariantRows.lazy(table, outRows, scoring);
        }
        float[] outC = new float[outLen];
        float[] outM = new float[outLen];
        float[] outD = new float[outLen];
        float[] outCl = new float[outLen];
        float[] outF = new float[outLen];

        forEachChunk(outLen, chunkCountFor(outLen), (_, start, end) -> {
            for (int i = start; i < end; i++) {
                int r = (int) packed[i];
                int bmCode = table.beatmapCode(r);
                int modCode = Byte.toUnsignedInt(table.modCodes[r]);
                double contentSim = scoring.contentSimFor(r, bmCode);
                double diffScore = computeDifficultyScore(table, scoring.diff, r, bmCode, modCode);
                double modScore = scoring.modScoreByCode[modCode];
                double classScore = scoring.classifier.scoreBeatmap(table, bmCode);
                double finalScore = scoring.wContent * contentSim + scoring.wMod * modScore
                        + scoring.wDiff * diffScore + scoring.wClass * classScore;
                outRows[i] = r;
                outC[i] = (float) contentSim;
                outM[i] = (float) modScore;
                outD[i] = (float) diffScore;
                outCl[i] = (float) classScore;
                outF[i] = (float) finalScore;
            }
        });
        return new VariantTable.VariantRows(table, outRows, outC, outM, outD, outCl, outF);
    }

    private static boolean matchesFloatFilters(VariantTable table, int row, int bmCode, int modCode, CandidateFilters filters) {
        for (FloatFilter f : filters.floatFilters) {
            float v = f.valueAt(table, row, bmCode, modCode);
            if (Float.isNaN(v) || (f.hasMin() && v < f.min()) || (f.hasMax() && v > f.max())) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesComboAndDate(VariantTable table, int bmCode, CandidateFilters filters) {
        return matchesCombo(table, bmCode, filters) && matchesDate(table, bmCode, filters);
    }

    private static boolean matchesCombo(VariantTable table, int bmCode, CandidateFilters filters) {
        if (!filters.hasMinCombo && !filters.hasMaxCombo) {
            return true;
        }
        int combo = table.maxCombo[bmCode];
        return combo != VariantTable.NULL_INT
                && (!filters.hasMinCombo || combo >= filters.minCombo)
                && (!filters.hasMaxCombo || combo <= filters.maxCombo);
    }

    private static boolean matchesDate(VariantTable table, int bmCode, CandidateFilters filters) {
        if (!filters.hasMinDate && !filters.hasMaxDate) {
            return true;
        }
        int ymd = table.lastUpdatedDate[bmCode];
        if (ymd > 0) {
            return (!filters.hasMinDate || ymd >= filters.minDateYmd)
                    && (!filters.hasMaxDate || ymd <= filters.maxDateYmd);
        }
        // Fallback for legacy catalog DBs that only store integer `year`.
        short year = table.year[bmCode];
        return year > 0
                && (!filters.hasMinDate || year >= filters.minDateYmd / 10_000)
                && (!filters.hasMaxDate || year <= filters.maxDateYmd / 10_000);
    }

    private static double computeDifficultyScore(
            VariantTable table, DifficultyParams diff, int row, int bmCode, int modCode
    ) {
        if (!diff.hasAny) {
            return NEUTRAL_DIFF_SCORE;
        }
        float weightedSqSum = 0f;
        float totalWeight = 0f;
        for (int f = 0; f < diff.active.length; f++) {
            if (!diff.active[f]) {
                continue;
            }
            float val = switch (f) {
                case 0 -> table.starRating[row];
                case 1 -> table.arFor(bmCode, modCode);
                case 2 -> table.odFor(bmCode, modCode);
                case 3 -> table.bpmFor(bmCode, modCode);
                default -> Float.NaN;
            };
            if (Float.isFinite(val)) {
                float z = (val - diff.means[f]) * diff.invStds[f];
                weightedSqSum += (z * z) * diff.weights[f];
                totalWeight += diff.weights[f];
            }
        }
        return totalWeight > 0f ? (float) Math.exp(-0.5f * (weightedSqSum / totalWeight)) : NEUTRAL_DIFF_SCORE;
    }

    private static int chunkCountFor(int length) {
        return length < PARALLEL_THRESHOLD
                ? 1
                : Math.clamp(Runtime.getRuntime().availableProcessors() * 2L, 2, MAX_PARALLEL_CHUNKS);
    }

    private static void forEachChunk(int length, int numChunks, ChunkConsumer action) {
        if (length <= 0) {
            return;
        }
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

    private static void addFloatFilter(List<FloatFilter> out, FilterColumn column, Double min, Double max) {
        boolean hasMin = min != null && Double.isFinite(min);
        boolean hasMax = max != null && Double.isFinite(max);
        if (hasMin || hasMax) {
            out.add(new FloatFilter(column, hasMin, hasMin ? min : 0.0, hasMax, hasMax ? max : 0.0));
        }
    }

    /** Compact 8-byte/row growable primitive buffer collecting packed {@code (keyBits << 32 | row)} entries. */
    private static final class LongBuffer {
        final int maxCap;
        long[] data;
        int count = 0;

        LongBuffer(int initialCap, int maxCap) {
            int cap = Math.max(16, initialCap);
            this.maxCap = Math.max(cap, maxCap);
            this.data = new long[cap];
        }

        void add(long value) {
            if (count == data.length) {
                int cap = Math.min(maxCap, data.length << 1);
                if (cap <= data.length) {
                    cap = data.length + 1;
                }
                data = Arrays.copyOf(data, cap);
            }
            data[count++] = value;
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
}
