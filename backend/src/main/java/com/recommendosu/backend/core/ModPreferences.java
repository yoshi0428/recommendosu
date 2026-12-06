package com.recommendosu.backend.core;

import com.recommendosu.backend.store.ScoreRepository;
import com.recommendosu.shared.Mods;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Player mod affinity calculation from top and recent osu! scores.
 *
 * <p>See {@code docs/SCORING_MATH.md} for the exact weighting and {@code log1p} normalization equations.
 */
public final class ModPreferences {
    private static final Logger log = LoggerFactory.getLogger(ModPreferences.class);

    private ModPreferences() {}

    /**
     * Computes a single score's contribution to mod affinity based on its source (top vs recent) and pp.
     *
     * @param source score source tag ({@code top}, {@code recent}, or {@code top,recent})
     * @param pp awarded pp (nullable)
     * @param topWeight multiplier for top plays
     * @param recentWeight multiplier for recent-only plays
     * @param ppWeight pp scaling weight passed to {@link AbilityMath#ppWeightFactor}
     * @return non-negative score weight
     */
    public static double getScoreWeight(String source, Double pp, double topWeight, double recentWeight, double ppWeight) {
        return (AbilityMath.isTopSource(source) ? topWeight : recentWeight) * AbilityMath.ppWeightFactor(pp, ppWeight);
    }

    /**
     * Aggregates raw unnormalized mod affinity totals per canonical mod combination across all non-failed scores.
     * Unsupported mod strings are logged and skipped rather than failing the request.
     *
     * @param playerId osu! numeric user ID (used for warning logs)
     * @param playerScores player's stored scores
     * @param topWeight multiplier for top plays
     * @param recentWeight multiplier for recent-only plays
     * @param ppWeight pp scaling weight
     * @return map of canonical mod combination (e.g. {@code NM}, {@code HDDT}) to summed raw weight
     */
    public static Map<String, Double> getPlayerModPreferences(
            long playerId, List<ScoreRepository.PlayerScore> playerScores,
            double topWeight, double recentWeight, double ppWeight
    ) {
        Map<String, Double> preferences = new HashMap<>();
        for (ScoreRepository.PlayerScore score : playerScores) {
            if (score.isFail()) {
                continue;
            }
            try {
                String canonical = Mods.canonicalizeMods(score.mods());
                preferences.merge(canonical, getScoreWeight(score.source(), score.pp(), topWeight, recentWeight, ppWeight), Double::sum);
            } catch (IllegalArgumentException e) {
                log.warn("Ignoring unsupported mod combination '{}' for player {}", score.mods(), playerId);
            }
        }
        return preferences;
    }

    /**
     * Compresses raw mod totals with {@code log(1 + raw)} and divides by the maximum so the player's
     * dominant mod scores {@code 1.0} while secondary mods retain non-trivial weight.
     *
     * @param rawPreferences map of canonical mod combination to raw weight total
     * @return descending-ordered map of canonical mod combinations to normalized scores in {@code [0, 1]}
     */
    public static Map<String, Double> normalizeModPreferences(Map<String, Double> rawPreferences) {
        if (rawPreferences.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> transformed = new HashMap<>(rawPreferences.size());
        double maxPref = 0.0;
        for (Map.Entry<String, Double> entry : rawPreferences.entrySet()) {
            double v = Math.log1p(entry.getValue());
            transformed.put(entry.getKey(), v);
            maxPref = Math.max(maxPref, v);
        }
        Map<String, Double> normalized = new LinkedHashMap<>();
        if (maxPref <= 0.0) {
            transformed.keySet().forEach(mod -> normalized.put(mod, 0.0));
            return normalized;
        }
        final double maxLogPref = maxPref;
        transformed.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .forEach(entry -> normalized.put(entry.getKey(), entry.getValue() / maxLogPref));
        return normalized;
    }

    /**
     * Computes normalized mod affinities in {@code [0, 1]} for all mod combinations played by {@code playerId}.
     *
     * @param playerId osu! numeric user ID
     * @param playerScores player's stored scores
     * @param topWeight multiplier for top plays
     * @param recentWeight multiplier for recent-only plays
     * @param ppWeight pp scaling weight
     * @return descending-ordered map of canonical mods to normalized affinities
     */
    public static Map<String, Double> getPreferredMods(
            long playerId, List<ScoreRepository.PlayerScore> playerScores,
            double topWeight, double recentWeight, double ppWeight
    ) {
        return getPreferredMods(playerId, playerScores, topWeight, recentWeight, ppWeight, 0.0);
    }

    /**
     * Computes normalized mod affinities in {@code [0, 1]} and optionally filters out mods below {@code minPreference}.
     *
     * @param playerId osu! numeric user ID
     * @param playerScores player's stored scores
     * @param topWeight multiplier for top plays
     * @param recentWeight multiplier for recent-only plays
     * @param ppWeight pp scaling weight
     * @param minPreference inclusive minimum normalized score to keep ({@code <= 0} keeps all)
     * @return descending-ordered map of canonical mods meeting {@code minPreference}
     */
    public static Map<String, Double> getPreferredMods(
            long playerId, List<ScoreRepository.PlayerScore> playerScores,
            double topWeight, double recentWeight, double ppWeight, double minPreference
    ) {
        Map<String, Double> normalized = normalizeModPreferences(
                getPlayerModPreferences(playerId, playerScores, topWeight, recentWeight, ppWeight));
        if (minPreference <= 0.0) {
            return normalized;
        }
        Map<String, Double> filtered = new LinkedHashMap<>();
        normalized.forEach((mod, value) -> {
            if (value >= minPreference) {
                filtered.put(mod, value);
            }
        });
        return filtered;
    }
}
