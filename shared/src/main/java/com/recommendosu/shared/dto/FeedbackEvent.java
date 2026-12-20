package com.recommendosu.shared.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Set;

/**
 * Implicit user feedback event submitted by the web UI to {@code POST /api/v1/feedback}.
 *
 * @param eventType interaction kind ({@code details}, {@code preview}, {@code open}, {@code dismiss}, or {@code undo_dismiss})
 * @param recommendationId identifier of the recommendation run that produced this row (1..64 chars)
 * @param variantId catalog variant ID that the user interacted with ({@code >= 1})
 * @param position 0-based rank of the recommendation in the unfiltered result list ({@code >= 0})
 * @param forPlayerId osu! player ID that the recommendation run targeted ({@code >= 1})
 * @param finalScore composite recommendation score shown to the user (optional, must be finite if present)
 */
@Schema(description = "Implicit interaction event recorded when a signed-in user engages with a recommendation")
@JsonIgnoreProperties(ignoreUnknown = true)
public record FeedbackEvent(
        @Schema(description = "Interaction type", allowableValues = {"details", "preview", "open", "dismiss", "undo_dismiss"}, example = "open")
        @JsonProperty("event_type") String eventType,
        @Schema(description = "Recommendation run ID (1-64 characters)", maxLength = 64)
        @JsonProperty("recommendation_id") String recommendationId,
        @Schema(description = "Catalog beatmap variant ID", minimum = "1")
        @JsonProperty("variant_id") long variantId,
        @Schema(description = "Original 0-based rank in the unfiltered recommendation list", minimum = "0")
        @JsonProperty("position") long position,
        @Schema(description = "osu! player ID that the recommendations were generated for", minimum = "1")
        @JsonProperty("for_player_id") long forPlayerId,
        @Schema(description = "Composite recommendation score of the item", nullable = true)
        @JsonProperty("final_score") Double finalScore
) {
    private static final Set<String> VALID_EVENT_TYPES = Set.of(
            "details", "preview", "open", "dismiss", "undo_dismiss"
    );
    private static final int MAX_RECOMMENDATION_ID_LENGTH = 64;

    /**
     * Validates all field invariants before persisting the event.
     *
     * @throws IllegalArgumentException if any field violates its allowed domain or bounds
     */
    public void validate() {
        if (eventType == null || !VALID_EVENT_TYPES.contains(eventType)) {
            throw new IllegalArgumentException(
                    "event_type must be one of details, preview, open, dismiss, undo_dismiss"
            );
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
