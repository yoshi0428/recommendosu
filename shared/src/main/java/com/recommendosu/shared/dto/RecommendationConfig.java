package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.recommendosu.shared.ScoringDefaults;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class RecommendationConfig {
    @JsonProperty("weights")
    public Map<String, Double> weights = new LinkedHashMap<>(ScoringDefaults.RECOMMENDATION_WEIGHTS);

    @JsonProperty("sort_keys")
    public List<String> sortKeys = new ArrayList<>(ScoringDefaults.SORT_KEYS);

    public RecommendationConfig() {}

    public RecommendationConfig(Map<String, Double> weights, List<String> sortKeys) {
        this.weights = weights != null
                ? new LinkedHashMap<>(weights)
                : new LinkedHashMap<>(ScoringDefaults.RECOMMENDATION_WEIGHTS);
        this.sortKeys = sortKeys != null
                ? new ArrayList<>(sortKeys)
                : new ArrayList<>(ScoringDefaults.SORT_KEYS);
    }

    public double weight(String key) {
        Double configured = weights != null ? weights.get(key) : null;
        return configured != null ? configured : ScoringDefaults.RECOMMENDATION_WEIGHTS.getOrDefault(key, 0.0);
    }
}
