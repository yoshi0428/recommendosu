package com.recommendosu.backend.web;

import com.recommendosu.backend.cache.ResultCache;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.core.ContentSimilarity;
import com.recommendosu.backend.core.FeedbackService;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.shared.dto.CancelResponse;
import com.recommendosu.shared.dto.FeedbackEvent;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/v1")
public class RecommendController {
    public static final int DEFAULT_PAGE_SIZE = 1000;
    public static final int MAX_PAGE_SIZE = 5000;
    private static final int MAX_SEARCH_QUERY_LENGTH = 200;
    private static final String HEADER_RECOMMENDATION_ID = "X-Recommendation-Id";
    private static final String HEADER_RECOMMENDATION_CANCELLED = "X-Recommendation-Cancelled";

    private final RecommenderService recommenderService;
    private final FeedbackService feedbackService;
    private final ResultCache resultCache;
    private final boolean updateScoresOnline;

    public RecommendController(
            RecommenderService recommenderService, FeedbackService feedbackService,
            ResultCache resultCache, RecommendOsuProperties properties) {
        this.recommenderService = recommenderService;
        this.feedbackService = feedbackService;
        this.resultCache = resultCache;
        this.updateScoresOnline = properties.updateScoresOnline();
    }

    @PostMapping("/recommend")
    public ResponseEntity<RecommendationResponse> recommend(
            @RequestBody(required = false) RecommendationSettings body,
            @CurrentPlayer AuthenticatedPlayer player,
            @RequestHeader(name = HEADER_RECOMMENDATION_ID, required = false) String recommendationId) {
        if (recommendationId == null || recommendationId.isBlank()) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Missing " + HEADER_RECOMMENDATION_ID + " header.");
        }
        RecommendationSettings settings = body != null ? body : new RecommendationSettings();
        if (settings.playerId == null) {
            settings.playerId = player.playerId();
        }
        AtomicBoolean cancelFlag = recommenderService.registerCancellation(recommendationId);
        VariantTable.VariantRows rows;
        try {
            rows = recommenderService.recommendPlayer(
                    settings, player.sessionId(), player.playerId(), updateScoresOnline, cancelFlag,
                    Objects.equals(settings.playerId, player.playerId()));
        } catch (ContentSimilarity.CancellationException cancelled) {
            return ResponseEntity.noContent()
                    .header(HEADER_RECOMMENDATION_CANCELLED, "true")
                    .header(HEADER_RECOMMENDATION_ID, recommendationId)
                    .build();
        } finally {
            recommenderService.removeCancellation(recommendationId);
        }
        resultCache.store(recommendationId, Long.toString(player.playerId()), rows);
        return ResponseEntity.ok(new RecommendationResponse(
                recommendationId, settings.playerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE)));
    }

    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer long playerId,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "1000") int limit,
            @RequestParam(name = "q", required = false) String query) {
        validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        if (query != null && query.length() > MAX_SEARCH_QUERY_LENGTH) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Search query exceeds " + MAX_SEARCH_QUERY_LENGTH + " characters.");
        }
        ResultCache.PageResult page = resultCache.getPage(recommendationId, Long.toString(playerId), query, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND,
                    "Recommendation result expired or not found. Run the recommender again.");
        }
        return new RecommendationPageResponse(
                recommendationId, page.totalCount(), offset, page.recommendations(), page.positions());
    }

    @PostMapping("/recommend/{recommendationId}/cancel")
    public CancelResponse cancel(
            @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer long playerId /* enforces session auth */) {
        return new CancelResponse(recommendationId, recommenderService.cancel(recommendationId));
    }

    @PostMapping("/feedback")
    public ResponseEntity<Void> feedback(@RequestBody FeedbackEvent event, @CurrentPlayer long playerId) {
        feedbackService.logEvent(playerId, event);
        return ResponseEntity.noContent().build();
    }

    static void validatePageRequest(int offset, int limit, int maxPageSize) {
        if (offset < 0) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY, "offset must be >= 0");
        }
        if (limit < 1 || limit > maxPageSize) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY, "limit must be between 1 and " + maxPageSize);
        }
    }
}
