package com.recommendosu.backend.feedback;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreCollector;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.shared.dto.FeedbackEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

/** Website feedback logging and hourly Spring-scheduled play verification. */
@Service
public class FeedbackService {
    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

    /** Window after a feedback interaction during which a play counts as follow-through (7 days). */
    public static final Duration PLAY_WINDOW = Duration.ofDays(7);
    /** Minimum wait before running the one-time background recent-scores fetch (20 hours). */
    public static final Duration CHECK_DELAY = Duration.ofHours(20);
    /** Lookback horizon matching osu!'s 24-hour `/scores/recent` retention window. */
    public static final Duration RECENT_SCORES_WINDOW = Duration.ofHours(24);
    public static final int RECENT_SCORES_LIMIT = 1000;
    public static final long CHECK_INTERVAL_MS = 3_600_000L; // 1 hour (compile-time constant for @Scheduled)

    private final FeedbackRepository feedbackRepo;
    private final VariantTable catalog;
    private final ScoreCollector scoreCollector;
    private final Supplier<OsuApiClient> backgroundApiSupplier;
    private final boolean scheduledCheckEnabled;

    /**
     * Spring constructor wiring scheduled checks when both {@code FEEDBACK_CHECK} and osu! client credentials are enabled.
     *
     * @param props application configuration
     * @param feedbackRepo feedback persistence repository
     * @param catalog read-only variant catalog used to resolve {@code variant_id}
     * @param scoreCollector collector persisting fetched recent scores
     * @param apiClientFactory factory supplying the low-priority background osu! API client
     */
    @Autowired
    public FeedbackService(
            RecommendOsuProperties props, FeedbackRepository feedbackRepo, VariantTable catalog,
            ScoreCollector scoreCollector, OsuApiClientFactory apiClientFactory
    ) {
        this(feedbackRepo, catalog, scoreCollector, apiClientFactory::forBackground,
                props.isFeedbackCheckEnabled() && props.hasClientCredentials());
    }

    /**
     * Test constructor with scheduled background polling disabled.
     *
     * @param feedbackRepo feedback persistence repository
     * @param catalog read-only variant catalog
     * @param scoreCollector collector persisting fetched recent scores
     * @param backgroundApiSupplier supplier for the osu! API client used by {@link #checkPlays(Instant)}
     */
    public FeedbackService(
            FeedbackRepository feedbackRepo, VariantTable catalog, ScoreCollector scoreCollector,
            Supplier<OsuApiClient> backgroundApiSupplier
    ) {
        this(feedbackRepo, catalog, scoreCollector, backgroundApiSupplier, false);
    }

    private FeedbackService(
            FeedbackRepository feedbackRepo, VariantTable catalog, ScoreCollector scoreCollector,
            Supplier<OsuApiClient> backgroundApiSupplier, boolean scheduledCheckEnabled
    ) {
        this.feedbackRepo = feedbackRepo;
        this.catalog = catalog;
        this.scoreCollector = scoreCollector;
        this.backgroundApiSupplier = backgroundApiSupplier;
        this.scheduledCheckEnabled = scheduledCheckEnabled;
    }

    /**
     * Validates and persists an implicit user feedback interaction against a catalog variant.
     *
     * @param playerId authenticated osu! user ID performing the interaction
     * @param event feedback payload from the frontend
     * @throws IllegalArgumentException if {@code event} fails validation
     * @throws NoSuchElementException if {@code event.variantId()} does not exist in {@link VariantTable}
     */
    public void logEvent(long playerId, FeedbackEvent event) {
        event.validate();
        VariantTable.VariantIdentity identity = catalog.findVariant(event.variantId());
        if (identity == null) {
            throw new NoSuchElementException("Variant " + event.variantId() + " was not found.");
        }
        Instant now = Instant.now();
        feedbackRepo.logFeedbackEvent(playerId, identity.beatmapId(), identity.mods(), event, now);
        if (event.forPlayerId() == playerId) {
            if ("dismiss".equals(event.eventType())) {
                feedbackRepo.dismissBeatmap(playerId, identity.beatmapId(), now);
            } else if ("undo_dismiss".equals(event.eventType())) {
                feedbackRepo.undoDismissBeatmap(playerId, identity.beatmapId());
            }
        }
    }

    /** Returns how many beatmaps {@code playerId} currently has dismissed. */
    public int countDismissed(long playerId) {
        return feedbackRepo.countDismissedBeatmaps(playerId);
    }

    /** Clears all persisted beatmap dismissals for {@code playerId}. */
    public void clearDismissed(long playerId) {
        feedbackRepo.clearDismissedBeatmaps(playerId);
    }

    /**
     * Fetches 24-hour recent scores for players whose feedback events reached the 20-hour check window,
     * marks those events checked, and matches any pending events against stored plays within {@link #PLAY_WINDOW}.
     *
     * @param now current reference timestamp
     */
    public void checkPlays(Instant now) {
        // Polling between 20h and 24h captures plays before osu!'s 24h /scores/recent endpoint expires them.
        Instant windowStart = now.minus(RECENT_SCORES_WINDOW);
        Instant windowEnd = now.minus(CHECK_DELAY);
        List<Long> duePlayers = feedbackRepo.findDueFeedbackPlayers(windowStart, windowEnd);
        if (!duePlayers.isEmpty()) {
            OsuApiClient api = backgroundApiSupplier.get();
            for (long playerId : duePlayers) {
                try {
                    List<JsonNode> recent = ScoreCollector.fetchPaginated(
                            api, "/users/" + playerId + "/scores/recent", RECENT_SCORES_LIMIT);
                    scoreCollector.storePlayerScores(List.of(), recent);
                    feedbackRepo.markFeedbackChecked(playerId, now, windowStart, windowEnd);
                } catch (Exception e) {
                    log.error("Player {}: fetch of recent scores for feedback check failed.", playerId, e);
                }
            }
        }
        feedbackRepo.updateFeedbackPlays(now, PLAY_WINDOW);
    }

    @Scheduled(fixedDelay = CHECK_INTERVAL_MS)
    void scheduledCheckPlays() {
        if (!scheduledCheckEnabled) {
            return;
        }
        try {
            checkPlays(Instant.now());
        } catch (Exception e) {
            log.error("Feedback check failed.", e);
        }
    }
}
