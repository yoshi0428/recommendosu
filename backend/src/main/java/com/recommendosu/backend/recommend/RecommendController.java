package com.recommendosu.backend.recommend;

import com.recommendosu.backend.auth.AuthenticatedPlayer;
import com.recommendosu.backend.auth.CurrentPlayer;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.web.ApiHttpException;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.shared.dto.CancelResponse;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import com.recommendosu.shared.dto.RecommendationSettings;
import io.swagger.v3.oas.annotations.Operation;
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

import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Authenticated web endpoints for generating, paging, searching, cancelling, and resolving matched scores for recommendations. */
@Tag(name = "Recommendations", description = "Authenticated web recommender, pagination/search, cancellation, and score redirect endpoints")
@SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
@RestController
@RequestMapping("/api/v1")
public class RecommendController {
    public static final int DEFAULT_PAGE_SIZE = 250;
    public static final int MAX_PAGE_SIZE = 5000;
    private static final int MAX_SEARCH_QUERY_LENGTH = 200;
    private static final int MAX_SCORE_CACHE_ENTRIES = 4096;
    private static final Pattern NUMERIC_ID = Pattern.compile("^\\d{1,20}$");
    private static final String HEADER_RECOMMENDATION_ID = "X-Recommendation-Id";
    private static final String HEADER_RECOMMENDATION_CANCELLED = "X-Recommendation-Cancelled";

    private final RecommenderService recommenderService;
    private final ResultCache resultCache;
    private final OsuApiClientFactory apiClientFactory;
    private final boolean updateScoresOnline;
    private final ConcurrentHashMap<String, Boolean> scoreAvailabilityCache = new ConcurrentHashMap<>();

    public RecommendController(
            RecommenderService recommenderService, ResultCache resultCache,
            OsuApiClientFactory apiClientFactory, RecommendOsuProperties properties
    ) {
        this.recommenderService = recommenderService;
        this.resultCache = resultCache;
        this.apiClientFactory = apiClientFactory;
        this.updateScoresOnline = properties.updateScoresOnline();
    }

    @Operation(summary = "Generate recommendations")
    @PostMapping("/recommend")
    public ResponseEntity<RecommendationResponse> recommend(
            @CurrentPlayer AuthenticatedPlayer player,
            @RequestBody(required = false) RecommendationSettings body,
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
        RecommenderService.RecommendationRun run;
        try {
            run = recommenderService.recommendPlayerWithProfile(
                    settings, player.sessionId(), player.playerId(), updateScoresOnline, cancelFlag,
                    Objects.equals(settings.playerId, player.playerId())
            );
        } catch (ContentSimilarity.CancellationException _) {
            run = null;
        } finally {
            recommenderService.removeCancellation(recommendationId);
        }
        if (run == null || run.rows() == null) {
            return ResponseEntity.noContent()
                    .header(HEADER_RECOMMENDATION_CANCELLED, "true")
                    .header(HEADER_RECOMMENDATION_ID, recommendationId)
                    .build();
        }
        VariantTable.VariantRows rows = run.rows();
        resultCache.store(recommendationId, Long.toString(player.playerId()), rows);
        return ResponseEntity.ok(new RecommendationResponse(
                recommendationId, settings.playerId, rows.size(), 0, rows.slice(0, DEFAULT_PAGE_SIZE), run.profile()));
    }

    @Operation(summary = "Fetch cached recommendation page")
    @GetMapping("/recommend/{recommendationId}/page")
    public RecommendationPageResponse recommendPage(
            @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer long playerId,
            @RequestParam(name = "offset", defaultValue = "0") int offset,
            @RequestParam(name = "limit", defaultValue = "250") int limit,
            @RequestParam(name = "q", required = false) String query
    ) {
        validatePageRequest(offset, limit, MAX_PAGE_SIZE);
        if (query != null && query.length() > MAX_SEARCH_QUERY_LENGTH) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_CONTENT, "Search query exceeds " + MAX_SEARCH_QUERY_LENGTH + " characters.");
        }
        ResultCache.PageResult page = resultCache.getPage(recommendationId, Long.toString(playerId), query, offset, limit);
        if (page == null) {
            throw new ApiHttpException(HttpStatus.NOT_FOUND, "Recommendation result expired or not found. Run the recommender again.");
        }
        return new RecommendationPageResponse(recommendationId, page.totalCount(), offset, page.recommendations(), page.positions());
    }

    @Operation(summary = "Cancel in-flight recommendation")
    @PostMapping("/recommend/{recommendationId}/cancel")
    public CancelResponse cancel(
            @PathVariable("recommendationId") String recommendationId,
            @CurrentPlayer @SuppressWarnings("unused") long playerId
    ) {
        return new CancelResponse(recommendationId, recommenderService.cancel(recommendationId));
    }

    @Operation(summary = "Redirect to matched osu! score or beatmap fallback")
    @GetMapping("/scores/{scoreId}/redirect")
    public ResponseEntity<Void> redirectToScore(
            @PathVariable("scoreId") String scoreId,
            @RequestParam(name = "beatmap_id") String beatmapId,
            @CurrentPlayer @SuppressWarnings("unused") long playerId
    ) {
        if (!NUMERIC_ID.matcher(scoreId).matches() || !NUMERIC_ID.matcher(beatmapId).matches()) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "scoreId and beatmap_id must be numeric.");
        }
        URI target = URI.create(isScoreAvailable(scoreId)
                ? "https://osu.ppy.sh/scores/" + scoreId
                : "https://osu.ppy.sh/b/" + beatmapId);
        return ResponseEntity.status(HttpStatus.FOUND).location(target).build();
    }

    private boolean isScoreAvailable(String scoreId) {
        Boolean cached = scoreAvailabilityCache.get(scoreId);
        if (cached != null) {
            return cached;
        }
        boolean available;
        try {
            available = apiClientFactory.forApplication().get("/scores/" + scoreId, Map.of()) != null;
        } catch (OsuApiClient.OsuApiNotFoundException _) {
            available = false;
        } catch (RuntimeException _) {
            // Transient API error or missing credentials: fall back to the beatmap page without caching.
            return false;
        }
        if (scoreAvailabilityCache.size() >= MAX_SCORE_CACHE_ENTRIES) {
            scoreAvailabilityCache.clear();
        }
        scoreAvailabilityCache.put(scoreId, available);
        return available;
    }

    public static void validatePageRequest(int offset, int limit, int maxPageSize) {
        if (offset < 0) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_CONTENT, "offset must be >= 0");
        }
        if (limit < 1 || limit > maxPageSize) {
            throw new ApiHttpException(HttpStatus.UNPROCESSABLE_CONTENT, "limit must be between 1 and " + maxPageSize);
        }
    }
}
