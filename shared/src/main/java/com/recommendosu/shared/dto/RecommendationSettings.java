package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Complete recommendation request payload shared between frontend, backend, and Discord bot.
 */
@Schema(description = "Filter, ability-profile, and scoring settings for a recommendation request")
@JsonIgnoreProperties(ignoreUnknown = true)
public final class RecommendationSettings {
    public static final int MAX_LIMIT = 10_000_000;
    private static final Set<String> VALID_BEATMAP_STATUSES = Set.of("ranked", "loved", "all");

    @Schema(description = "Maximum number of ranked variants to retain in the cache", defaultValue = "10000000", minimum = "1", maximum = "10000000")
    @JsonProperty("limit")
    public int limit = MAX_LIMIT;

    @Schema(description = "Optional per-seed nearest-neighbor cap during content similarity scan (null scans all candidates)", nullable = true, minimum = "1")
    @JsonProperty("neighbors_k")
    public Integer neighborsK = null;

    @Schema(description = "Target osu! numeric user ID (defaults to the signed-in player on web requests; required on bot requests unless seed_beatmap_id is set)", nullable = true)
    @JsonProperty("player_id")
    public Long playerId = null;

    @Schema(description = "Optional single catalog beatmap ID to find similar maps to (bypasses player play history as seeds)", nullable = true)
    @JsonProperty("seed_beatmap_id")
    public String seedBeatmapId = null;

    @Schema(description = "Optional canonical mod combination of the seed beatmap (e.g. \"HDDT\", defaults to \"NM\")", nullable = true)
    @JsonProperty("seed_mods")
    public String seedMods = null;

    @Schema(description = "Minimum ranked/loved beatmap year (inclusive, 2007 to current UTC year)", nullable = true, minimum = "2007")
    @JsonProperty("min_year")
    public Integer minYear = null;

    @Schema(description = "Maximum ranked/loved beatmap year (inclusive, 2007 to current UTC year)", nullable = true, minimum = "2007")
    @JsonProperty("max_year")
    public Integer maxYear = null;

    @Schema(description = "Allowed individual mod acronyms (e.g. [\"HD\", \"DT\"]); empty/null allows all non-excluded mods", nullable = true)
    @JsonProperty("mods")
    public List<String> mods = null;

    @Schema(description = "Excluded individual mod acronyms (e.g. [\"EZ\", \"HT\", \"FL\"])", nullable = true)
    @JsonProperty("excluded_mods")
    public List<String> excludedMods = null;

    @Schema(description = "Exclude beatmaps already present in the player's scores or synced play history", defaultValue = "true")
    @JsonProperty("exclude_already_played")
    public boolean excludeAlreadyPlayed = true;

    @Schema(description = "Exclude beatmaps the player previously dismissed via 'Not interested'", defaultValue = "true")
    @JsonProperty("exclude_dismissed")
    public boolean excludeDismissed = true;

    @Schema(description = "Ignore recent-only plays when computing the player's difficulty profile", defaultValue = "false")
    @JsonProperty("exclude_recent_plays")
    public boolean excludeRecentPlays = false;

    @Schema(description = "Beatmap leaderboard status filter", allowableValues = {"all", "ranked", "loved"}, defaultValue = "all")
    @JsonProperty("beatmap_status")
    public String beatmapStatus = "all";

    @Schema(description = "When true, match only the exact combination in mods rather than subsets", defaultValue = "false")
    @JsonProperty("exact_mods")
    public boolean exactMods = false;

    @Schema(description = "Standard-deviation multiplier defining the automatic star-rating window when min_stars/max_stars are omitted", defaultValue = "1.0", minimum = "0")
    @JsonProperty("difficulty_star_std_multiplier")
    public double difficultyStarStdMultiplier = ScoringDefaults.DIFFICULTY_STAR_STD_MULTIPLIER;

    @Schema(description = "Minimum mod-adjusted star rating (inclusive)", nullable = true)
    @JsonProperty("min_stars")
    public Double minStars = null;

    @Schema(description = "Maximum mod-adjusted star rating (inclusive)", nullable = true)
    @JsonProperty("max_stars")
    public Double maxStars = null;

    @Schema(description = "Minimum mod-adjusted BPM (inclusive)", nullable = true)
    @JsonProperty("min_bpm")
    public Double minBpm = null;

    @Schema(description = "Maximum mod-adjusted BPM (inclusive)", nullable = true)
    @JsonProperty("max_bpm")
    public Double maxBpm = null;

    @Schema(description = "Minimum mod-adjusted SS pp (inclusive)", nullable = true)
    @JsonProperty("min_pp")
    public Double minPp = null;

    @Schema(description = "Maximum mod-adjusted SS pp (inclusive)", nullable = true)
    @JsonProperty("max_pp")
    public Double maxPp = null;

    @Schema(description = "Minimum mod-adjusted approach rate (inclusive)", nullable = true)
    @JsonProperty("min_ar")
    public Double minAr = null;

    @Schema(description = "Maximum mod-adjusted approach rate (inclusive)", nullable = true)
    @JsonProperty("max_ar")
    public Double maxAr = null;

    @Schema(description = "Minimum mod-adjusted overall difficulty (inclusive)", nullable = true)
    @JsonProperty("min_od")
    public Double minOd = null;

    @Schema(description = "Maximum mod-adjusted overall difficulty (inclusive)", nullable = true)
    @JsonProperty("max_od")
    public Double maxOd = null;

    @Schema(description = "Minimum mod-adjusted beatmap length in seconds (inclusive)", nullable = true)
    @JsonProperty("min_length")
    public Double minLength = null;

    @Schema(description = "Maximum mod-adjusted beatmap length in seconds (inclusive)", nullable = true)
    @JsonProperty("max_length")
    public Double maxLength = null;

    @Schema(description = "Minimum max combo (inclusive)", nullable = true)
    @JsonProperty("min_combo")
    public Double minCombo = null;

    @Schema(description = "Maximum max combo (inclusive)", nullable = true)
    @JsonProperty("max_combo")
    public Double maxCombo = null;

    @Schema(description = "Minimum mod-adjusted circle size (inclusive)", nullable = true)
    @JsonProperty("min_cs")
    public Double minCs = null;

    @Schema(description = "Maximum mod-adjusted circle size (inclusive)", nullable = true)
    @JsonProperty("max_cs")
    public Double maxCs = null;

    @Schema(description = "Minimum standard-deviation floors per difficulty-profile feature (star_rating, ar, od, bpm)")
    @JsonProperty("difficulty_std_floors")
    public Map<String, Double> difficultyStdFloors = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_STD_FLOORS);

    @Schema(description = "Per-feature weights used in the Gaussian difficulty match score")
    @JsonProperty("difficulty_feature_weights")
    public Map<String, Double> difficultyFeatureWeights = new LinkedHashMap<>(ScoringDefaults.DIFFICULTY_FEATURE_WEIGHTS);

    @Schema(description = "Per-feature weights used in the 10-feature content similarity distance")
    @JsonProperty("similarity_feature_weights")
    public Map<String, Double> similarityFeatureWeights = new LinkedHashMap<>(ScoringDefaults.SIMILARITY_FEATURE_WEIGHTS);

    @Schema(description = "Weight multiplier for top plays in mod preference estimation", defaultValue = "3.0")
    @JsonProperty("top_weight")
    public double topWeight = ScoringDefaults.TOP_WEIGHT;

    @Schema(description = "Weight multiplier for recent plays in mod preference estimation", defaultValue = "1.0")
    @JsonProperty("recent_weight")
    public double recentWeight = ScoringDefaults.RECENT_WEIGHT;

    @Schema(description = "PP scaling factor in mod preference estimation", defaultValue = "0.25")
    @JsonProperty("pp_weight")
    public double ppWeight = ScoringDefaults.PP_WEIGHT;

    @Schema(description = "Weight multiplier for top plays in ability and classifier profiling", defaultValue = "1.0")
    @JsonProperty("ability_top_weight")
    public double abilityTopWeight = ScoringDefaults.ABILITY_TOP_WEIGHT;

    @Schema(description = "Weight multiplier for recent plays in ability and classifier profiling", defaultValue = "2.0")
    @JsonProperty("ability_recent_weight")
    public double abilityRecentWeight = ScoringDefaults.ABILITY_RECENT_WEIGHT;

    @Schema(description = "PP scaling factor in ability and classifier profiling", defaultValue = "0.05")
    @JsonProperty("ability_pp_weight")
    public double abilityPpWeight = ScoringDefaults.ABILITY_PP_WEIGHT;

    @Schema(description = "Exponential half-life in days for recency decay in ability and classifier profiling", defaultValue = "30.0")
    @JsonProperty("recency_half_life_days")
    public double recencyHalfLifeDays = ScoringDefaults.RECENCY_HALF_LIFE_DAYS;

    @Schema(description = "Composite score blending weights and sort keys")
    @JsonProperty("recommendation_config")
    public RecommendationConfig recommendationConfig = new RecommendationConfig();

    /**
     * Populates default maps/lists for omitted fields, normalizes mod strings to trimmed uppercase,
     * and validates scalar constraints.
     *
     * @throws IllegalArgumentException if any setting is outside its allowed range or domain
     */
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
        if (seedBeatmapId != null && !seedBeatmapId.matches("^\\d{1,20}$")) {
            throw new IllegalArgumentException("seed_beatmap_id must be a numeric beatmap ID");
        }
    }

    private static void validateYear(String fieldName, Integer year) {
        int maxYear = Mods.maxBeatmapYear();
        if (year != null && (year < Mods.MIN_BEATMAP_YEAR || year > maxYear)) {
            throw new IllegalArgumentException(
                    fieldName + " must be between " + Mods.MIN_BEATMAP_YEAR + " and " + maxYear);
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
