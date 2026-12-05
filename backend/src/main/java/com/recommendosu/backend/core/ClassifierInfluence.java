package com.recommendosu.backend.core;

import com.recommendosu.backend.store.ScoreRepository;
import com.recommendosu.shared.Mods;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** NM1-NM5 tournament classifier preference estimation and per-beatmap scoring. */
public final class ClassifierInfluence {
    private static final int NM_COUNT = Mods.NM_LABELS.size();

    private ClassifierInfluence() {}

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
            Integer code = table.beatmapCodeById.get(score.beatmapId());
            // Preference estimation requires all 5 NM probabilities so partial rows do not skew shares.
            if (code == null || !table.hasCompleteNmPrediction[code]) {
                continue;
            }
            double weight = AbilityMath.getAbilityScoreWeight(
                    score.source(), score.pp(), score.createdAt(),
                    recencyHalfLifeDays, abilityTopWeight, abilityRecentWeight, abilityPpWeight);
            double[] probs = table.nmPredictions[code];
            for (int i = 0; i < NM_COUNT; i++) {
                totals[i] += weight * probs[i];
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
        for (int bm = 0; bm < table.beatmapCount; bm++) {
            if (!table.hasNmPrediction[bm]) {
                continue;
            }
            double[] p = table.nmPredictions[bm];
            double dot = p[0] * weights[0] + p[1] * weights[1] + p[2] * weights[2] + p[3] * weights[3] + p[4] * weights[4];
            scores[bm] = Math.clamp(dot / maxPref, 0.0, 1.0);
        }
        return scores;
    }
}
