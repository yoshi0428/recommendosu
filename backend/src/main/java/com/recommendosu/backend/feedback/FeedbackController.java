package com.recommendosu.backend.feedback;

import com.recommendosu.backend.auth.CurrentPlayer;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.shared.dto.DismissedCountResponse;
import com.recommendosu.shared.dto.ErrorResponse;
import com.recommendosu.shared.dto.FeedbackEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated web endpoints for logging implicit/explicit feedback and managing dismissed beatmaps. */
@Tag(name = "Feedback", description = "Authenticated web endpoints for interaction telemetry and dismissed beatmaps")
@SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
@RestController
@RequestMapping("/api/v1")
public class FeedbackController {
    private final FeedbackService feedbackService;

    public FeedbackController(FeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    /**
     * Records a user interaction ({@code details}, {@code preview}, {@code open}, {@code dismiss}, or {@code undo_dismiss})
     * against a recommended beatmap variant.
     *
     * @param event validated feedback event payload
     * @param playerId authenticated player ID
     * @return {@code 204 No Content} once stored
     */
    @Operation(summary = "Log feedback", description = "Records a user interaction (details, preview, open, dismiss, or undo_dismiss) with a recommended beatmap variant.")
    @ApiResponse(responseCode = "204", description = "Feedback event recorded")
    @ApiResponse(responseCode = "400", description = "Invalid feedback payload", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Referenced variant_id does not exist in the catalog", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @PostMapping("/feedback")
    public ResponseEntity<Void> feedback(@CurrentPlayer long playerId, @RequestBody FeedbackEvent event) {
        feedbackService.logEvent(playerId, event);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Get dismissed beatmap count", description = "Returns the number of beatmaps currently dismissed by the authenticated player.")
    @ApiResponse(responseCode = "200", description = "Dismissed count returned")
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @GetMapping("/dismissed")
    public DismissedCountResponse dismissedCount(@CurrentPlayer long playerId) {
        return new DismissedCountResponse(feedbackService.countDismissed(playerId));
    }

    @Operation(summary = "Clear dismissed beatmaps", description = "Removes all persisted beatmap dismissals for the authenticated player.")
    @ApiResponse(responseCode = "204", description = "Dismissed beatmaps cleared")
    @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @DeleteMapping("/dismissed")
    public ResponseEntity<Void> clearDismissed(@CurrentPlayer long playerId) {
        feedbackService.clearDismissed(playerId);
        return ResponseEntity.noContent().build();
    }
}
