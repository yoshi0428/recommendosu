package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import tools.jackson.core.JacksonException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Recommendation request payload shared between frontend, backend, and Discord bot. */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class RecommendationSettings {
    public static final int MAX_LIMIT = 10_000_000;

    @JsonProperty("limit")
    public int limit = MAX_LIMIT;

    @JsonIgnore
    public String beatmapStatus = "all";

    @JsonIgnore
    public Integer neighborsK = null;

    @JsonProperty("player_id")
    public Long playerId = null;

    @JsonProperty("seed_beatmap_id")
    public String seedBeatmapId = null;

    @JsonProperty("seed_mods")
    public String seedMods = null;

    @JsonProperty("min_year")
    public Integer minYear = null;

    @JsonProperty("max_year")
    public Integer maxYear = null;

    @JsonProperty("min_date")
    public String minDate = null;

    @JsonProperty("max_date")
    public String maxDate = null;

    @JsonProperty("mods")
    public List<String> mods = null;

    @JsonProperty("excluded_mods")
    public List<String> excludedMods = null;

    @JsonProperty("exclude_already_played")
    public boolean excludeAlreadyPlayed = true;

    @JsonProperty("exclude_dismissed")
    public boolean excludeDismissed = true;

    @JsonProperty("exclude_recent_plays")
    public boolean excludeRecentPlays = false;

    @JsonProperty("beatmap_statuses")
    public List<String> beatmapStatuses = null;

    @JsonIgnore
    private String legacyBeatmapStatus = null;

    /** Backward-compatible deserializer for legacy {@code "beatmap_status"} single-string payloads. */
    @JsonSetter("beatmap_status")
    public void setLegacyBeatmapStatus(String status) {
        this.legacyBeatmapStatus = status;
    }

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

    /** Populates defaults, normalizes mods/dates/statuses, and validates all constraints. */
    public void normalizeAndValidate() {
        applyDefaults();
        validate();
    }

    private void applyDefaults() {
        if (beatmapStatuses == null) {
            beatmapStatuses = resolveLegacyStatus(legacyBeatmapStatus);
        } else {
            beatmapStatuses = normalizeStatusList(beatmapStatuses);
        }
        legacyBeatmapStatus = null;
        if (mods != null) {
            mods = normalizeModList(mods);
        }
        if (excludedMods != null) {
            excludedMods = normalizeModList(excludedMods);
        }
        if (seedBeatmapId != null) {
            seedBeatmapId = seedBeatmapId.trim();
            if (seedBeatmapId.isEmpty()) {
                seedBeatmapId = null;
            }
        }
        if (seedMods != null) {
            seedMods = seedMods.trim();
            seedMods = seedMods.isEmpty() ? null : Mods.canonicalizeMods(seedMods);
        }
        minDate = normalizeDateString(minDate);
        maxDate = normalizeDateString(maxDate);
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
        validateYear("min_year", minYear);
        validateYear("max_year", maxYear);
        validateRanges();
        validateStatuses();
        if (difficultyStarStdMultiplier < 0.0 || !Double.isFinite(difficultyStarStdMultiplier)) {
            throw new IllegalArgumentException("difficulty_star_std_multiplier must be >= 0");
        }
        if (seedBeatmapId != null && !seedBeatmapId.matches("^\\d{1,20}$")) {
            throw new IllegalArgumentException("seed_beatmap_id must be a numeric beatmap ID");
        }
    }

    /** Validates that every configured {@code min_*} bound is {@code <=} its matching {@code max_*} bound. */
    public void validateRanges() {
        validateRange("stars", minStars, maxStars);
        validateRange("bpm", minBpm, maxBpm);
        validateRange("pp", minPp, maxPp);
        validateRange("ar", minAr, maxAr);
        validateRange("od", minOd, maxOd);
        validateRange("length", minLength, maxLength);
        validateRange("combo", minCombo, maxCombo);
        validateRange("cs", minCs, maxCs);
        Integer minYmd = resolvedMinDateYmd();
        Integer maxYmd = resolvedMaxDateYmd();
        if (minYmd != null && maxYmd != null && minYmd > maxYmd) {
            throw new IllegalArgumentException("min_date must be <= max_date");
        }
    }

    private static void validateRange(String name, Double min, Double max) {
        if (min != null && max != null && min > max) {
            throw new IllegalArgumentException("min_" + name + " (" + min + ") cannot be greater than max_" + name + " (" + max + ")");
        }
    }

    /** Resolves inclusive lower date bound as packed {@code YYYYMMDD}, preferring {@link #minDate} over {@link #minYear}. */
    public Integer resolvedMinDateYmd() {
        String norm = normalizeDateString(minDate);
        if (norm != null) {
            return Mods.parseBeatmapDateYmd(norm, "min_date");
        }
        return minYear != null ? Mods.yearStartYmd(minYear) : null;
    }

    /** Resolves inclusive upper date bound as packed {@code YYYYMMDD}, preferring {@link #maxDate} over {@link #maxYear}. */
    public Integer resolvedMaxDateYmd() {
        String norm = normalizeDateString(maxDate);
        if (norm != null) {
            return Mods.parseBeatmapDateYmd(norm, "max_date");
        }
        return maxYear != null ? Mods.yearEndYmd(maxYear) : null;
    }

    private static String normalizeDateString(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void validateYear(String fieldName, Integer year) {
        int maxYear = Mods.maxBeatmapYear();
        if (year != null && (year < Mods.MIN_BEATMAP_YEAR || year > maxYear)) {
            throw new IllegalArgumentException(fieldName + " must be between " + Mods.MIN_BEATMAP_YEAR + " and " + maxYear);
        }
    }

    /** Returns an independent deep copy of this settings object via JSON round-trip. */
    public RecommendationSettings deepCopy() {
        try {
            String json = JsonSupport.MAPPER.writeValueAsString(this);
            return JsonSupport.MAPPER.readValue(json, RecommendationSettings.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid recommendation settings.", e);
        }
    }

    /** Returns the normalized set of allowed beatmap statuses. */
    public Set<String> resolvedBeatmapStatuses() {
        List<String> list = beatmapStatuses != null ? beatmapStatuses : resolveLegacyStatus(legacyBeatmapStatus);
        return Set.copyOf(list);
    }

    /** Returns {@code true} when every catalog beatmap status is allowed. */
    public boolean allowsAllStatuses() {
        return resolvedBeatmapStatuses().containsAll(Mods.VALID_BEATMAP_STATUSES);
    }

    private void validateStatuses() {
        if (beatmapStatuses == null || beatmapStatuses.isEmpty()) {
            throw new IllegalArgumentException("beatmap_statuses must include at least one status");
        }
        for (String status : beatmapStatuses) {
            if (!Mods.VALID_BEATMAP_STATUSES.contains(status)) {
                throw new IllegalArgumentException(
                        "beatmap_statuses entries must be one of " + String.join(", ", Mods.BEATMAP_STATUSES));
            }
        }
    }

    private static List<String> resolveLegacyStatus(String legacy) {
        if (legacy == null || legacy.isBlank()) {
            return new ArrayList<>(Mods.DEFAULT_BEATMAP_STATUSES);
        }
        String normalized = legacy.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(normalized)) {
            return new ArrayList<>(Mods.DEFAULT_BEATMAP_STATUSES);
        }
        return new ArrayList<>(List.of(normalized));
    }

    private static List<String> normalizeStatusList(List<String> input) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String status : input) {
            if (status != null && !status.isBlank()) {
                normalized.add(status.trim().toLowerCase(Locale.ROOT));
            }
        }
        return new ArrayList<>(normalized);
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
