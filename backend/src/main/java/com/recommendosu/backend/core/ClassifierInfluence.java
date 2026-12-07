package com.recommendosu.backend.core;

import com.recommendosu.backend.store.ScoreRepository;
import com.recommendosu.shared.Mods;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * NM1-NM5 tournament classifier preference estimation and per-beatmap scoring.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the exact preference and normalized dot-product equations.
 */
public final class ClassifierInfluence {
    private static final int NM_COUNT = Mods.NM_LABELS.size();

    private ClassifierInfluence() {}

    /**
     * Estimates a player's normalized NM1-NM5 skill preference distribution by weighting each non-failed
     * play's precomputed beatmap probabilities with {@link AbilityMath#getAbilityScoreWeight}.
     *
     * @param table catalog table providing per-beatmap NM1-NM5 predictions
     * @param playerScores player's stored scores
     * @param recencyHalfLifeDays recency decay half-life in days
     * @param abilityTopWeight weight multiplier for top plays
     * @param abilityRecentWeight weight multiplier for recent-only plays
     * @param abilityPpWeight pp scaling coefficient
     * @return map of {@code NM1}..{@code NM5} shares summing to {@code 1.0}, or an empty map if no classified scores exist
     */
    public static Map<String, Double> getPlayerCategoryPreferences(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores,
            double recencyHalfLifeDays, double abilityTopWeight, double abilityRecentWeight, double abilityPpWeight
    ) {
        if (playerScores.isEmpty()) {
            return Map.of();
        }
        double[] totals = new double[NM_COUNT];
        for (ScoreRepository.PlayerScore score : playerScores) {
            if (score.isFail() || score.beatmapId() == null) {
                continue;
            }
            int code = table.beatmapCode(score.beatmapId());
            // Preference estimation requires all 5 NM probabilities so partial rows do not skew shares.
            if (code < 0 || !table.hasCompleteNmPrediction[code]) {
                continue;
            }
            double weight = AbilityMath.getAbilityScoreWeight(
                    score.source(), score.pp(), score.createdAt(),
                    recencyHalfLifeDays, abilityTopWeight, abilityRecentWeight, abilityPpWeight);
            for (int i = 0; i < NM_COUNT; i++) {
                totals[i] += weight * table.nmPrediction(code, i);
            }
        }

        double total = 0.0;
        for (double v : totals) {
            total += v;
        }
        if (total <= 0.0) {
            return Map.of();
        }
        Map<String, Double> result = new LinkedHashMap<>();
        for (int i = 0; i < NM_COUNT; i++) {
            result.put(Mods.NM_LABELS.get(i), totals[i] / total);
        }
        return result;
    }

    /**
     * Scores every catalog beatmap in {@code [0, 1]} via the normalized dot product between the beatmap's
     * NM1-NM5 probabilities and the player's category preferences (dividing by {@code max(preferences)} so
     * a pure map in the player's favorite slot reaches {@code 1.0}).
     *
     * @param table catalog table providing per-beatmap NM predictions
     * @param preferences player's NM1-NM5 preference map (may be {@code null} or empty)
     * @return array indexed by beatmap code with scores in {@code [0, 1]} ({@code 0.0} when unclassified)
     */
    public static double[] calculateClassifierScores(VariantTable table, Map<String, Double> preferences) {
        double[] scores = new double[table.beatmapCount];
        if (preferences == null || preferences.isEmpty()) {
            return scores;
        }
        double[] weights = new double[NM_COUNT];
        double maxPref = 0.0;
        for (int i = 0; i < NM_COUNT; i++) {
            weights[i] = preferences.getOrDefault(Mods.NM_LABELS.get(i), 0.0);
            maxPref = Math.max(maxPref, weights[i]);
        }
        if (maxPref <= 0.0) {
            return scores;
        }
        float[] preds = table.nmPredictions;
        for (int bm = 0; bm < table.beatmapCount; bm++) {
            if (!table.hasNmPrediction[bm]) {
                continue;
            }
            int base = bm * NM_COUNT;
            double dot = preds[base] * weights[0] + preds[base + 1] * weights[1] + preds[base + 2] * weights[2]
                    + preds[base + 3] * weights[3] + preds[base + 4] * weights[4];
            scores[bm] = Math.clamp(dot / maxPref, 0.0, 1.0);
        }
        return scores;
    }
}
