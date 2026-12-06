package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.recommendosu.shared.ScoringDefaults;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Composite score blending weights and tie-breaking sort order for recommendation ranking.
 */
@Schema(description = "Composite scoring weights and tie-breaking sort keys")
@JsonIgnoreProperties(ignoreUnknown = true)
public final class RecommendationConfig {
    @Schema(description = "Weights for content, mod_preference, difficulty, and classifier score components")
    @JsonProperty("weights")
    public Map<String, Double> weights = new LinkedHashMap<>(ScoringDefaults.RECOMMENDATION_WEIGHTS);

    @Schema(description = "Ordered descending sort keys used to rank candidates and break ties")
    @JsonProperty("sort_keys")
    public List<String> sortKeys = new ArrayList<>(ScoringDefaults.SORT_KEYS);

    /** Creates a config initialized with {@link ScoringDefaults#RECOMMENDATION_WEIGHTS} and {@link ScoringDefaults#SORT_KEYS}. */
    public RecommendationConfig() {}

    /**
     * Creates a config copying the given weights and sort keys, falling back to {@link ScoringDefaults} for {@code null} arguments.
     *
     * @param weights optional component weight overrides
     * @param sortKeys optional descending sort-key sequence
     */
    public RecommendationConfig(Map<String, Double> weights, List<String> sortKeys) {
        this.weights = weights != null
                ? new LinkedHashMap<>(weights)
                : new LinkedHashMap<>(ScoringDefaults.RECOMMENDATION_WEIGHTS);
        this.sortKeys = sortKeys != null
                ? new ArrayList<>(sortKeys)
                : new ArrayList<>(ScoringDefaults.SORT_KEYS);
    }

    /**
     * Resolves the effective weight for a score component, falling back to {@link ScoringDefaults#RECOMMENDATION_WEIGHTS}
     * or {@code 0.0} if unspecified.
     *
     * @param key component name (e.g. {@code content}, {@code mod_preference}, {@code difficulty}, {@code classifier})
     * @return effective component weight
     */
    public double weight(String key) {
        Double configured = weights != null ? weights.get(key) : null;
        return configured != null ? configured : ScoringDefaults.RECOMMENDATION_WEIGHTS.getOrDefault(key, 0.0);
    }
}
