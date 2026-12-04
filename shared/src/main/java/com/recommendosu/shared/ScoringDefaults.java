package com.recommendosu.shared;

import java.util.List;
import java.util.Map;

/**
 * Default scoring, similarity, and ranking constants shared across backend, bot, and tests.
 */
public final class ScoringDefaults {
    private ScoringDefaults() {}

    public static final Map<String, Double> DIFFICULTY_STD_FLOORS = Map.of(
            "star_rating", 0.35,
            "ar", 0.50,
            "od", 0.50,
            "bpm", 15.0
    );

    public static final Map<String, Double> DIFFICULTY_FEATURE_WEIGHTS = Map.of(
            "star_rating", 4.0,
            "ar", 1.5,
            "od", 1.0,
            "bpm", 0.5
    );

    public static final Map<String, Double> SIMILARITY_FEATURE_WEIGHTS = Map.of(
            "star_rating", 3.0,
            "bpm", 1.0,
            "length_seconds", 0.5,
            "object_count", 0.5,
            "ar", 1.0,
            "od", 1.0,
            "circle_size", 1.0,
            "pp_aim", 1.5,
            "pp_speed", 1.5,
            "pp_acc", 1.5
    );

    public static final double TOP_WEIGHT = 3.0;
    public static final double RECENT_WEIGHT = 1.0;
    public static final double PP_WEIGHT = 0.25;

    public static final double ABILITY_TOP_WEIGHT = 1.0;
    public static final double ABILITY_RECENT_WEIGHT = 2.0;
    public static final double ABILITY_PP_WEIGHT = 0.05;
    public static final double RECENCY_HALF_LIFE_DAYS = 30.0;
    public static final double DIFFICULTY_STAR_STD_MULTIPLIER = 1.00;

    public static final Map<String, Double> RECOMMENDATION_WEIGHTS = Map.of(
            "content", 0.50,
            "mod_preference", 0.05,
            "difficulty", 0.25,
            "classifier", 0.20
    );

    public static final List<String> SORT_KEYS = List.of(
            "final_score",
            "content_similarity",
            "difficulty_score",
            "classifier_score"
    );
}
