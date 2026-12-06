package com.recommendosu.backend.core;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

/**
 * Recency decay, ability score weighting, and weighted mean/standard deviation helpers.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the symbolic equations implemented by this class.
 */
public final class AbilityMath {
    private static final double MILLIS_PER_DAY = 86_400_000.0;
    private static final double PP_SQRT_DIVISOR = 10.0;

    private AbilityMath() {}

    /**
     * Checks whether a score's {@code source} tag includes top plays ({@code "top"} or {@code "top,recent"}).
     *
     * @param source score source column value (may be {@code null})
     * @return {@code true} if the score originated from the player's top plays
     */
    public static boolean isTopSource(String source) {
        if (source == null) {
            return false;
        }
        String s = source.toLowerCase(Locale.ROOT);
        return "top".equals(s) || "top,recent".equals(s);
    }

    /**
     * Computes the sublinear pp weight multiplier {@code 1 + ppWeight * sqrt(pp) / 10}, defaulting to {@code 1.0}
     * when {@code pp} is absent, non-finite, or non-positive.
     *
     * @param pp awarded performance points (nullable)
     * @param ppWeight scaling weight from {@code RecommendationSettings}
     * @return multiplicative pp factor ({@code >= 1.0} for non-negative {@code ppWeight})
     */
    public static double ppWeightFactor(Double pp, double ppWeight) {
        return (pp != null && Double.isFinite(pp) && pp > 0.0)
                ? 1.0 + ppWeight * Math.sqrt(pp) / PP_SQRT_DIVISOR
                : 1.0;
    }

    /**
     * Computes exponential recency decay {@code 0.5^(ageDays / recencyHalfLifeDays)} relative to {@link Instant#now()}.
     *
     * @param createdAt ISO-8601 play timestamp (blank/unparseable defaults to {@code 1.0})
     * @param recencyHalfLifeDays decay half-life in days
     * @return recency weight in {@code (0, 1]}
     */
    public static double getRecencyWeight(String createdAt, double recencyHalfLifeDays) {
        return getRecencyWeight(createdAt, recencyHalfLifeDays, Instant.now());
    }

    /**
     * Computes exponential recency decay {@code 0.5^(ageDays / recencyHalfLifeDays)} relative to an explicit reference instant.
     *
     * @param createdAt ISO-8601 play timestamp (blank/unparseable defaults to {@code 1.0})
     * @param recencyHalfLifeDays decay half-life in days
     * @param now reference timestamp used to compute age
     * @return recency weight in {@code (0, 1]}
     */
    public static double getRecencyWeight(String createdAt, double recencyHalfLifeDays, Instant now) {
        if (createdAt == null || createdAt.isBlank()) {
            return 1.0;
        }
        try {
            Instant playedAt = parseIsoInstant(createdAt);
            double ageDays = Math.max(0.0, (now.toEpochMilli() - playedAt.toEpochMilli()) / MILLIS_PER_DAY);
            return Math.pow(0.5, ageDays / recencyHalfLifeDays);
        } catch (Exception e) {
            return 1.0;
        }
    }

    /**
     * Combines recency decay, source weight (top vs recent), and pp factor into a single score weight
     * used for ability profiling and NM1-NM5 preference estimation.
     *
     * @param source score source tag ({@code top}, {@code recent}, or {@code top,recent})
     * @param pp awarded pp (nullable)
     * @param createdAt ISO-8601 play timestamp (nullable)
     * @param recencyHalfLifeDays exponential recency half-life in days
     * @param abilityTopWeight multiplier applied to top plays
     * @param abilityRecentWeight multiplier applied to recent-only plays
     * @param abilityPpWeight pp scaling coefficient
     * @return composite ability weight for the score
     */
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

    /**
     * Weighted mean and population standard deviation pair.
     *
     * @param mean weighted arithmetic mean
     * @param std weighted population standard deviation ({@code >= 0})
     */
    public record MeanStd(double mean, double std) {}

    /**
     * Computes the weighted mean and weighted population standard deviation of {@code values}.
     * Falls back to uniform weights if {@code sum(weights) <= 0}.
     *
     * @param values finite observations
     * @param weights non-negative weights aligned with {@code values}
     * @return {@link MeanStd} (or {@code (0, 0)} when {@code values} is empty)
     */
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
        } catch (Exception ignored) {
            return OffsetDateTime.parse(raw).toInstant();
        }
    }
}
