package com.recommendosu.backend.recommend;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

/** Recency decay, ability score weighting, and weighted mean/std helpers (see {@code docs/SCORING_MATH.md}). */
public final class AbilityMath {
    private static final double MILLIS_PER_DAY = 86_400_000.0;
    private static final double PP_SQRT_DIVISOR = 10.0;

    private AbilityMath() {}

    public static boolean isTopSource(String source) {
        if (source == null) {
            return false;
        }
        String s = source.toLowerCase(Locale.ROOT);
        return "top".equals(s) || "top,recent".equals(s);
    }

    public static double ppWeightFactor(Double pp, double ppWeight) {
        return (pp != null && Double.isFinite(pp) && pp > 0.0)
                ? 1.0 + ppWeight * Math.sqrt(pp) / PP_SQRT_DIVISOR
                : 1.0;
    }

    public static double getRecencyWeight(String createdAt, double recencyHalfLifeDays) {
        return getRecencyWeight(createdAt, recencyHalfLifeDays, Instant.now());
    }

    public static double getRecencyWeight(String createdAt, double recencyHalfLifeDays, Instant now) {
        if (createdAt == null || createdAt.isBlank()) {
            return 1.0;
        }
        try {
            Instant playedAt = parseIsoInstant(createdAt);
            double ageDays = Math.max(0.0, (now.toEpochMilli() - playedAt.toEpochMilli()) / MILLIS_PER_DAY);
            return Math.pow(0.5, ageDays / recencyHalfLifeDays);
        } catch (Exception _) {
            return 1.0;
        }
    }

    public static double getAbilityScoreWeight(
            String source, Double pp, String createdAt, double recencyHalfLifeDays,
            double abilityTopWeight, double abilityRecentWeight, double abilityPpWeight
    ) {
        double weight = getRecencyWeight(createdAt, recencyHalfLifeDays);
        if (isTopSource(source)) {
            weight *= abilityTopWeight;
        } else if ("recent".equals(source)) {
            weight *= abilityRecentWeight;
        }
        return weight * ppWeightFactor(pp, abilityPpWeight);
    }

    public record MeanStd(double mean, double std) {}

    /** Computes weighted mean and population standard deviation (falling back to uniform weights if total <= 0). */
    public static MeanStd weightedMeanAndStd(List<Double> values, List<Double> weights) {
        int n = values.size();
        if (n == 0) {
            return new MeanStd(0.0, 0.0);
        }
        double totalWeight = 0.0;
        for (int i = 0; i < n; i++) {
            totalWeight += weights.get(i);
        }
        boolean unweighted = totalWeight <= 0.0;
        double denom = unweighted ? n : totalWeight;

        double weightedSum = 0.0;
        for (int i = 0; i < n; i++) {
            weightedSum += (unweighted ? 1.0 : weights.get(i)) * values.get(i);
        }
        double mean = weightedSum / denom;

        double weightedSq = 0.0;
        for (int i = 0; i < n; i++) {
            double diff = values.get(i) - mean;
            weightedSq += (unweighted ? 1.0 : weights.get(i)) * diff * diff;
        }
        return new MeanStd(mean, Math.sqrt(Math.max(weightedSq / denom, 0.0)));
    }

    private static Instant parseIsoInstant(String raw) {
        try {
            return Instant.parse(raw);
        } catch (Exception _) {
            return OffsetDateTime.parse(raw).toInstant();
        }
    }
}
