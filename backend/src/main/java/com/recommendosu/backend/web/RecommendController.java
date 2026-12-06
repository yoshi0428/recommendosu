package com.recommendosu.backend.web;

import com.recommendosu.backend.cache.ResultCache;
import com.recommendosu.backend.config.OpenApiConfig;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.core.ContentSimilarity;
import com.recommendosu.backend.core.FeedbackService;
import com.recommendosu.backend.core.RecommenderService;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.shared.dto.CancelResponse;
import com.recommendosu.shared.dto.ErrorResponse;
import com.recommendosu.shared.dto.FeedbackEvent;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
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

/** Authenticated web endpoints for generating, paging, searching, cancelling, and logging feedback on recommendations. */
@Tag(name = "Recommendations", description = "Authenticated web recommender, pagination/search, cancellation, and implicit feedback endpoints")
@SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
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

    /**
     * Creates the recommendation controller.
     *
     * @param recommenderService core recommendation pipeline service
     * @param feedbackService implicit feedback logging service
     * @param resultCache per-owner in-memory cache backing pagination and fuzzy search
     * @param properties application settings controlling online score refreshes
     */
    public RecommendController(
            RecommenderService recommenderService, FeedbackService feedbackService,
            ResultCache resultCache, RecommendOsuProperties properties
    ) {
        this.recommenderService = recommenderService;
        this.feedbackService = feedbackService;
        this.resultCache = resultCache;
        this.updateScoresOnline = properties.updateScoresOnline();
    }

    /**
     * Computes ranked beatmap recommendations for the target player (defaulting to the logged-in user),
     * stores the full result set in {@link ResultCache}, and returns the first page.
     *
     * @param body optional recommendation filter and scoring settings
     * @param player authenticated browser session identity
     * @param recommendationId client-generated request ID used for cancellation and subsequent page fetches
     * @return {@code 200 OK} with the first page, or {@code 204 No Content} with {@code X-Recommendation-Cancelled: true} if cancelled
     * @throws ApiHttpException with {@code 400 Bad Request} when {@code X-Recommendation-Id} is missing
     */
    @Operation(
            summary = "Generate recommendations",
            description = "Runs the recommendation pipeline for the target player (defaulting to the signed-in user), caches the full ranked list, and returns the first 1,000 results. Returns 204 if cancelled mid-flight."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Recommendations generated and cached"),
            @ApiResponse(responseCode = "204", description = "Request was cancelled via /cancel before completion"),
            @ApiResponse(responseCode = "400", description = "Missing X-Recommendation-Id header or invalid settings", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Missing/expired session or revoked osu! OAuth token", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Target osu! player not found", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "502", description = "Failed to communicate with osu!", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
    @PostMapping("/recommend")
    public ResponseEntity<RecommendationResponse> recommend(
            @RequestBody(required = false) RecommendationSettings body,
            @CurrentPlayer AuthenticatedPlayer player,
            @Parameter(description = "Client-generated unique ID used for cancellation and pagination", required = true)
            @RequestHeader(name = HEADER_RECOMMENDATION_ID, required = false) String recommendationId
    ) {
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
                    Objects.equals(settings.playerId, player.playerId())
            );
        } catch (ContentSimilarity.CancellationException cancelled) {
            return ResponseEntity.noContent()
                    .header(HEADER_RECOMMENDATION_CANCELLED, "true")
                    .header(HEADER_RECOMMENDATION_ID, recommendationId)
                    .build();
        } finally {
            recommenderService.removeCancellation(recommendationId);
        }
        resultCache.store(recommendationId, Long.toString(player.playerId()), rows);
        return ResponseEntity.ok(new RecommendationResponse(recommendationId, settings.playerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE)));
    }

    /**
     * Fetches a page from a cached recommendation run, optionally filtered by a fuzzy metadata query.
     *
     * @param recommendationId identifier originally passed in {@code X-Recommendation-Id}
     * @param playerId authenticated owner's osu! player ID
     * @param offset 0-based starting row offset
     * @param limit maximum number of rows to return ({@code 1..5000})
     * @param query optional fuzzy search string over title, artist, mapper, and difficulty name (max 200 chars)
     * @return slice of matching recommendations and, when {@code query} is non-empty, their original 0-based rank positions
     * @throws ApiHttpException with {@code 422 Unprocessable Entity} on invalid bounds/query length, or {@code 404 Not Found} if expired/not owned
     */
    @Operation(
            summary = "Fetch cached recommendation page",
            description = "Returns a paginated slice of a cached recommendation run, optionally filtered by a fuzzy beatmap metadata search query."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Page returned"),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Recommendation expired or owned by another player", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "422", description = "Invalid offset, limit, or query exceeding 200 characters", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @Parameter(description = "Recommendation run ID") @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer long playerId,
            @Parameter(description = "0-based starting row index") @RequestParam(name = "offset", defaultValue = "0") int offset,
            @Parameter(description = "Number of rows to return (1..5000)") @RequestParam(name = "limit", defaultValue = "1000") int limit,
            @Parameter(description = "Optional fuzzy search query (max 200 characters)") @RequestParam(name = "q", required = false) String query
    ) {
        validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        if (query != null && query.length() > MAX_SEARCH_QUERY_LENGTH) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_ENTITY, "Search query exceeds " + MAX_SEARCH_QUERY_LENGTH + " characters.");
        }
        ResultCache.PageResult page = resultCache.getPage(recommendationId, Long.toString(playerId), query, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "Recommendation result expired or not found. Run the recommender again.");
        }
        return new RecommendationPageResponse(recommendationId, page.totalCount(), offset, page.recommendations(), page.positions());
    }

    /**
     * Signals cooperative cancellation for an in-flight recommendation request.
     *
     * @param recommendationId identifier of the in-flight request to cancel
     * @param playerId authenticated player ID (required only to enforce session auth)
     * @return cancellation acknowledgement indicating whether an active request was found
     */
    @Operation(summary = "Cancel in-flight recommendation", description = "Marks an active recommendation request as cancelled so its scoring loop aborts early.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Cancellation status returned"),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
    @PostMapping("/recommend/{recommendationId}/cancel")
    public CancelResponse cancel(
            @Parameter(description = "ID of the in-flight recommendation request") @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer long playerId /* enforces session auth */
    ) {
        return new CancelResponse(recommendationId, recommenderService.cancel(recommendationId));
    }

    /**
     * Records an implicit user interaction ({@code details}, {@code preview}, or {@code open})
     * against a recommended beatmap variant.
     *
     * @param event validated feedback event payload
     * @param playerId authenticated player ID
     * @return {@code 204 No Content} once stored
     */
    @Operation(summary = "Log implicit feedback", description = "Records a user interaction (details, preview, or open) with a recommended beatmap variant.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Feedback event recorded"),
            @ApiResponse(responseCode = "400", description = "Invalid feedback payload", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "401", description = "Not authenticated", content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @ApiResponse(responseCode = "404", description = "Referenced variant_id does not exist in the catalog", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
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
