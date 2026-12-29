package com.recommendosu.backend.recommend;

import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Player mod affinity calculation from top and recent osu! scores (see {@code docs/SCORING_MATH.md}). */
public final class ModPreferences {
    private static final Logger log = LoggerFactory.getLogger(ModPreferences.class);

    private ModPreferences() {}

    public static double getScoreWeight(String source, Double pp, double topWeight, double recentWeight, double ppWeight) {
        return (AbilityMath.isTopSource(source) ? topWeight : recentWeight) * AbilityMath.ppWeightFactor(pp, ppWeight);
    }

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
            } catch (IllegalArgumentException _) {
                log.warn("Ignoring unsupported mod combination '{}' for player {}", score.mods(), playerId);
            }
        }
        return preferences;
    }

    /** Compresses raw mod totals with {@code log(1 + raw)} and divides by max so the top mod scores {@code 1.0}. */
    public static Map<String, Double> normalizeModPreferences(Map<String, Double> rawPreferences) {
        if (rawPreferences.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> transformed = HashMap.newHashMap(rawPreferences.size());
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
                .sorted(Map.Entry.comparingByValue(Comparator.reverseOrder()))
                .forEach(entry -> normalized.put(entry.getKey(), entry.getValue() / maxLogPref));
        return normalized;
    }

    public static Map<String, Double> getPreferredMods(
            long playerId, List<ScoreRepository.PlayerScore> playerScores,
            double topWeight, double recentWeight, double ppWeight
    ) {
        return getPreferredMods(playerId, playerScores, topWeight, recentWeight, ppWeight, 0.0);
    }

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
