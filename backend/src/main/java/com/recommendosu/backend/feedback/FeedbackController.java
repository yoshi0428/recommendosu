package com.recommendosu.backend.feedback;

import com.recommendosu.backend.auth.CurrentPlayer;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.shared.dto.DismissedCountResponse;
import com.recommendosu.shared.dto.FeedbackEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated web endpoints for interaction feedback and dismissed beatmaps. */
@Tag(name = "Feedback")
@SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
@RestController
@RequestMapping("/api/v1")
public class FeedbackController {
    private final FeedbackService feedbackService;

    public FeedbackController(FeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    @Operation(summary = "Log feedback")
    @PostMapping("/feedback")
    public ResponseEntity<Void> feedback(@CurrentPlayer long playerId, @RequestBody FeedbackEvent event) {
        feedbackService.logEvent(playerId, event);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Get dismissed beatmap count")
    @GetMapping("/dismissed")
    public DismissedCountResponse dismissedCount(@CurrentPlayer long playerId) {
        return new DismissedCountResponse(feedbackService.countDismissed(playerId));
    }

    @Operation(summary = "Clear dismissed beatmaps")
    @DeleteMapping("/dismissed")
    public ResponseEntity<Void> clearDismissed(@CurrentPlayer long playerId) {
        feedbackService.clearDismissed(playerId);
        return ResponseEntity.noContent().build();
    }
}
