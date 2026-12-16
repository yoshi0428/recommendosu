package com.recommendosu.shared;

import java.util.List;
import java.util.Map;

/**
 * Default scoring, similarity, and ranking constants shared across backend, bot, and tests.
 * Kept in sync with {@code frontend/src/utils/recommendation.js} via {@code SharedConstantsAndFrontendContractTest}.
 */
public final class ScoringDefaults {
    private ScoringDefaults() {}

    private static final String STAR_RATING = "star_rating";

    /** Minimum standard-deviation floors preventing overly narrow Gaussian penalties for specialized players. */
    public static final Map<String, Double> DIFFICULTY_STD_FLOORS = Map.of(
            STAR_RATING, 0.35,
            "ar", 0.50,
            "od", 0.50,
            "bpm", 15.0
    );

    /** Per-feature weights in the Gaussian difficulty match score. */
    public static final Map<String, Double> DIFFICULTY_FEATURE_WEIGHTS = Map.of(
            STAR_RATING, 4.0,
            "ar", 1.5,
            "od", 1.0,
            "bpm", 0.5
    );

    /** Per-feature weights in the 10-feature Euclidean content similarity calculation. */
    public static final Map<String, Double> SIMILARITY_FEATURE_WEIGHTS = Map.of(
            STAR_RATING, 3.0,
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

    /** Mod-preference weight multiplier for top plays. */
    public static final double TOP_WEIGHT = 3.0;
    /** Mod-preference weight multiplier for recent plays. */
    public static final double RECENT_WEIGHT = 1.0;
    /** Mod-preference pp scaling weight. */
    public static final double PP_WEIGHT = 0.25;

    /** Ability-profile and classifier weight multiplier for top plays. */
    public static final double ABILITY_TOP_WEIGHT = 1.0;
    /** Ability-profile and classifier weight multiplier for recent plays. */
    public static final double ABILITY_RECENT_WEIGHT = 2.0;
    /** Ability-profile and classifier pp scaling weight. */
    public static final double ABILITY_PP_WEIGHT = 0.05;
    /** Half-life (in days) for exponential recency decay in ability and classifier profiling. */
    public static final double RECENCY_HALF_LIFE_DAYS = 30.0;
    /** Multiplier on {@code star_rating_std} defining the automatic candidate star-rating window. */
    public static final double DIFFICULTY_STAR_STD_MULTIPLIER = 1.00;

    /** Default composite blending weights summing to {@code 1.0}. */
    public static final Map<String, Double> RECOMMENDATION_WEIGHTS = Map.of(
            "content", 0.50,
            "mod_preference", 0.05,
            "difficulty", 0.25,
            "classifier", 0.20
    );

    /** Default descending sort-key sequence used to rank candidates and break ties. */
    public static final List<String> SORT_KEYS = List.of(
            "final_score",
            "content_similarity",
            "difficulty_score",
            "classifier_score"
    );
}
