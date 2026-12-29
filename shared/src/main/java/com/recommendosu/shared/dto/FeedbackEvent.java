package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Set;

/** Implicit user feedback event submitted to {@code POST /api/v1/feedback}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FeedbackEvent(
        @JsonProperty("event_type") String eventType,
        @JsonProperty("recommendation_id") String recommendationId,
        @JsonProperty("variant_id") long variantId,
        @JsonProperty("position") long position,
        @JsonProperty("for_player_id") long forPlayerId,
        @JsonProperty("final_score") Double finalScore
) {
    private static final Set<String> VALID_EVENT_TYPES = Set.of(
            "details", "preview", "open", "dismiss", "undo_dismiss"
    );
    private static final int MAX_RECOMMENDATION_ID_LENGTH = 64;

    public void validate() {
        if (eventType == null || !VALID_EVENT_TYPES.contains(eventType)) {
            throw new IllegalArgumentException("event_type must be one of details, preview, open, dismiss, undo_dismiss");
        }
        if (recommendationId == null || recommendationId.isEmpty() || recommendationId.length() > MAX_RECOMMENDATION_ID_LENGTH) {
            throw new IllegalArgumentException("recommendation_id must be 1.." + MAX_RECOMMENDATION_ID_LENGTH + " characters");
        }
        if (variantId < 1) {
            throw new IllegalArgumentException("variant_id must be >= 1");
        }
        if (position < 0) {
            throw new IllegalArgumentException("position must be >= 0");
        }
        if (forPlayerId < 1) {
            throw new IllegalArgumentException("for_player_id must be >= 1");
        }
        if (finalScore != null && !Double.isFinite(finalScore)) {
            throw new IllegalArgumentException("final_score must be finite");
        }
    }
}
