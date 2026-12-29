package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;

import com.recommendosu.backend.player.ScoreRepository;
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
     * Pre-extracted NM1-NM5 preference weights allowing zero-allocation inline per-beatmap
     * classifier scoring inside {@link VariantRanking} without materializing {@code double[beatmapCount]}.
     */
    public static final class PreparedPreferences {
        public static final PreparedPreferences INACTIVE = new PreparedPreferences(false, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0);

        private final boolean active;
        private final double w0;
        private final double w1;
        private final double w2;
        private final double w3;
        private final double w4;
        private final double maxPref;

        private PreparedPreferences(
                boolean active, double w0, double w1, double w2, double w3, double w4, double maxPref
        ) {
            this.active = active;
            this.w0 = w0;
            this.w1 = w1;
            this.w2 = w2;
            this.w3 = w3;
            this.w4 = w4;
            this.maxPref = maxPref;
        }

        /** Prepares inline scoring weights from a player's NM1-NM5 preference map. */
        public static PreparedPreferences prepare(Map<String, Double> preferences) {
            if (preferences == null || preferences.isEmpty()) {
                return INACTIVE;
            }
            double w0 = preferences.getOrDefault(Mods.NM_LABELS.get(0), 0.0);
            double w1 = preferences.getOrDefault(Mods.NM_LABELS.get(1), 0.0);
            double w2 = preferences.getOrDefault(Mods.NM_LABELS.get(2), 0.0);
            double w3 = preferences.getOrDefault(Mods.NM_LABELS.get(3), 0.0);
            double w4 = preferences.getOrDefault(Mods.NM_LABELS.get(4), 0.0);
            double maxPref = Math.max(w0, Math.max(w1, Math.max(w2, Math.max(w3, w4))));
            if (maxPref <= 0.0) {
                return INACTIVE;
            }
            return new PreparedPreferences(true, w0, w1, w2, w3, w4, maxPref);
        }

        /** @return {@code true} when this scorer produces non-zero classifier alignment scores */
        public boolean isActive() {
            return active;
        }

        /** Computes the normalized NM1-NM5 classifier dot product in {@code [0, 1]} for a single beatmap. */
        public double scoreBeatmap(VariantTable table, int bmCode) {
            if (!active || !table.hasNmPrediction[bmCode]) {
                return 0.0;
            }
            float[] preds = table.nmPredictions;
            int base = bmCode * NM_COUNT;
            double dot = preds[base] * w0
                    + preds[base + 1] * w1
                    + preds[base + 2] * w2
                    + preds[base + 3] * w3
                    + preds[base + 4] * w4;
            return Math.clamp(dot / maxPref, 0.0, 1.0);
        }
    }

    /** Estimates normalized NM1-NM5 skill preference shares across a player's classified non-failed plays. */
    public static Map<String, Double> getPlayerCategoryPreferences(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores,
            double recencyHalfLifeDays, double abilityTopWeight, double abilityRecentWeight, double abilityPpWeight
    ) {
        if (playerScores.isEmpty()) {
            return Map.of();
        }
        double[] totals = new double[NM_COUNT];
        for (ScoreRepository.PlayerScore score : playerScores) {
            int code = (score.isFail() || score.beatmapId() == null) ? -1 : table.beatmapCodeOf(score.beatmapId());
            // Preference estimation requires all 5 NM probabilities so partial rows do not skew shares.
            if (code < 0 || !table.hasCompleteNmPrediction[code]) {
                continue;
            }
            double weight = AbilityMath.getAbilityScoreWeight(
                    score.source(), score.pp(), score.createdAt(),
                    recencyHalfLifeDays, abilityTopWeight, abilityRecentWeight, abilityPpWeight);
            int base = code * NM_COUNT;
            for (int i = 0; i < NM_COUNT; i++) {
                totals[i] += weight * table.nmPredictions[base + i];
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
}
