package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Complete recommendation request payload shared between frontend, backend, and Discord bot.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class RecommendationSettings {
    public static final int MAX_LIMIT = 10_000_000;
    private static final Set<String> VALID_BEATMAP_STATUSES = Set.of("ranked", "loved", "all");

    @JsonProperty("limit")
    public int limit = MAX_LIMIT;

    @JsonProperty("neighbors_k")
    public Integer neighborsK = null;

    @JsonProperty("player_id")
    public Long playerId = null;

    @JsonProperty("min_year")
    public Integer minYear = null;

    @JsonProperty("max_year")
    public Integer maxYear = null;

    @JsonProperty("mods")
    public List<String> mods = null;

    @JsonProperty("excluded_mods")
    public List<String> excludedMods = null;

    @JsonProperty("exclude_already_played")
    public boolean excludeAlreadyPlayed = true;

    @JsonProperty("exclude_recent_plays")
    public boolean excludeRecentPlays = false;

    @JsonProperty("beatmap_status")
    public String beatmapStatus = "all";

    @JsonProperty("exact_mods")
    public boolean exactMods = false;

    @JsonProperty("difficulty_star_std_multiplier")
    public double difficultyStarStdMultiplier = ScoringDefaults.DIFFICULTY_STAR_STD_MULTIPLIER;

    @JsonProperty("min_stars")
    public Double minStars = null;

    @JsonProperty("max_stars")
    public Double maxStars = null;

    @JsonProperty("min_bpm")
    public Double minBpm = null;

    @JsonProperty("max_bpm")
    public Double maxBpm = null;

    @JsonProperty("min_pp")
    public Double minPp = null;

    @JsonProperty("max_pp")
    public Double maxPp = null;

    @JsonProperty("min_ar")
    public Double minAr = null;

    @JsonProperty("max_ar")
    public Double maxAr = null;

    @JsonProperty("min_od")
    public Double minOd = null;

    @JsonProperty("max_od")
    public Double maxOd = null;

    @JsonProperty("min_length")
    public Double minLength = null;

    @JsonProperty("max_length")
    public Double maxLength = null;

    @JsonProperty("min_combo")
    public Double minCombo = null;

    @JsonProperty("max_combo")
    public Double maxCombo = null;

    @JsonProperty("min_cs")
    public Double minCs = null;

    @JsonProperty("max_cs")
    public Double maxCs = null;

    @JsonProperty("difficulty_std_floors")
    public Map<String, Double> difficultyStdFloors = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_STD_FLOORS);

    @JsonProperty("difficulty_feature_weights")
    public Map<String, Double> difficultyFeatureWeights = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_FEATURE_WEIGHTS);

    @JsonProperty("similarity_feature_weights")
    public Map<String, Double> similarityFeatureWeights = new LinkedHashMap<>(ScoringDefaults.SIMILARITY_FEATURE_WEIGHTS);

    @JsonProperty("top_weight")
    public double topWeight = ScoringDefaults.TOP_WEIGHT;

    @JsonProperty("recent_weight")
    public double recentWeight = ScoringDefaults.RECENT_WEIGHT;

    @JsonProperty("pp_weight")
    public double ppWeight = ScoringDefaults.PP_WEIGHT;

    @JsonProperty("ability_top_weight")
    public double abilityTopWeight = ScoringDefaults.ABILITY_TOP_WEIGHT;

    @JsonProperty("ability_recent_weight")
    public double abilityRecentWeight = ScoringDefaults.ABILITY_RECENT_WEIGHT;

    @JsonProperty("ability_pp_weight")
    public double abilityPpWeight = ScoringDefaults.ABILITY_PP_WEIGHT;

    @JsonProperty("recency_half_life_days")
    public double recencyHalfLifeDays = ScoringDefaults.RECENCY_HALF_LIFE_DAYS;

    @JsonProperty("recommendation_config")
    public RecommendationConfig recommendationConfig = new RecommendationConfig();

    public void normalizeAndValidate() {
        applyDefaults();
        validate();
    }

    private void applyDefaults() {
        if (beatmapStatus == null) {
            beatmapStatus = "all";
        }
        if (mods != null) {
            mods = normalizeModList(mods);
        }
        if (excludedMods != null) {
            excludedMods = normalizeModList(excludedMods);
        }
        if (difficultyStdFloors == null) {
            difficultyStdFloors = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_STD_FLOORS);
        }
        if (difficultyFeatureWeights == null) {
            difficultyFeatureWeights = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_FEATURE_WEIGHTS);
        }
        if (similarityFeatureWeights == null) {
            similarityFeatureWeights = new LinkedHashMap<>(ScoringDefaults.SIMILARITY_FEATURE_WEIGHTS);
        }
        if (recommendationConfig == null) {
            recommendationConfig = new RecommendationConfig();
        }
    }

    private void validate() {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        if (neighborsK != null && neighborsK < 1) {
            throw new IllegalArgumentException("neighbors_k must be >= 1");
        }
        validateYear("min_year", minYear);
        validateYear("max_year", maxYear);
        if (!VALID_BEATMAP_STATUSES.contains(beatmapStatus)) {
            throw new IllegalArgumentException("beatmap_status must be one of ranked, loved, all");
        }
        if (difficultyStarStdMultiplier < 0.0 || !Double.isFinite(difficultyStarStdMultiplier)) {
            throw new IllegalArgumentException("difficulty_star_std_multiplier must be >= 0");
        }
    }

    private static void validateYear(String fieldName, Integer year) {
        if (year != null && (year < Mods.MIN_BEATMAP_YEAR || year > Mods.MAX_BEATMAP_YEAR)) {
            throw new IllegalArgumentException(
                    fieldName + " must be between " + Mods.MIN_BEATMAP_YEAR + " and " + Mods.MAX_BEATMAP_YEAR);
        }
    }

    private static List<String> normalizeModList(List<String> input) {
        List<String> normalized = new ArrayList<>(input.size());
        for (String mod : input) {
            if (mod != null) {
                normalized.add(mod.trim().toUpperCase(Locale.ROOT));
            }
        }
        return normalized;
    }
}
