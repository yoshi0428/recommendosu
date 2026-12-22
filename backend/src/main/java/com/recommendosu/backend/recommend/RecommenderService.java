package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.PlayedMapsSyncWorker;
import com.recommendosu.backend.player.ScoreCollector;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates recommendation requests with bounded concurrency (4), cooperative cancellation,
 * osu! score refreshes, background played-maps syncing, and all scoring stages.
 */
@Service
public class RecommenderService {
    private static final Logger log = LoggerFactory.getLogger(RecommenderService.class);
    /** Caps concurrent CPU/memory-intensive recommendation runs to prevent heap spikes under burst load. */
    public static final int RECOMMENDATION_CONCURRENCY = 4;

    private final VariantTable catalog;
    private final ScoreRepository scores;
    private final PlayedBeatmapRepository playedBeatmaps;
    private final ScoreCollector scoreCollector;
    private final OsuOAuthService oauthService;
    private final OsuApiClientFactory apiClientFactory;
    private final PlayedMapsSyncWorker playedMapsSyncWorker;

    private final Semaphore concurrency = new Semaphore(RECOMMENDATION_CONCURRENCY);
    private final Map<String, AtomicBoolean> activeCancellations = new ConcurrentHashMap<>();

    /**
     * Creates the fully wired recommendation service.
     *
     * @param catalog immutable in-memory beatmap variant catalog
     * @param scores player score repository
     * @param playedBeatmaps play-history repository
     * @param scoreCollector osu! API score fetcher and normalizer
     * @param oauthService OAuth token provider (nullable in offline mode)
     * @param apiClientFactory osu! API client factory (nullable in offline mode)
     * @param playedMapsSyncWorker background play-history sync worker (nullable in offline mode)
     */
    @Autowired
    public RecommenderService(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps,
            ScoreCollector scoreCollector, OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory, PlayedMapsSyncWorker playedMapsSyncWorker
    ) {
        this.catalog = catalog;
        this.scores = scores;
        this.playedBeatmaps = playedBeatmaps;
        this.scoreCollector = scoreCollector;
        this.oauthService = oauthService;
        this.apiClientFactory = apiClientFactory;
        this.playedMapsSyncWorker = playedMapsSyncWorker;
    }

    /**
     * Creates an offline instance backed only by local SQLite data (used by {@code BenchmarkRunner} and tests).
     *
     * @param catalog loaded beatmap variant catalog
     * @param scores stored player scores repository
     * @param playedBeatmaps stored play-history repository
     * @return offline {@link RecommenderService}
     */
    public static RecommenderService offline(VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps) {
        return new RecommenderService(catalog, scores, playedBeatmaps, new ScoreCollector(scores, catalog), null, null, null);
    }

    /**
     * Registers a cooperative cancellation flag for an in-flight recommendation run.
     *
     * @param recommendationId client-supplied request identifier
     * @return newly created cancellation flag initially set to {@code false}
     */
    public AtomicBoolean registerCancellation(String recommendationId) {
        AtomicBoolean token = new AtomicBoolean(false);
        activeCancellations.put(recommendationId, token);
        return token;
    }

    /**
     * Flags an in-flight recommendation run for early abort.
     *
     * @param recommendationId request identifier to cancel
     * @return {@code true} if an active request matched the ID; {@code false} otherwise
     */
    public boolean cancel(String recommendationId) {
        AtomicBoolean token = activeCancellations.get(recommendationId);
        if (token == null) {
            return false;
        }
        token.set(true);
        return true;
    }

    /**
     * Removes a completed or aborted request's cancellation handle from the active registry.
     *
     * @param recommendationId request identifier to unregister
     */
    public void removeCancellation(String recommendationId) {
        activeCancellations.remove(recommendationId);
    }

    /**
     * Convenience entrypoint for Discord bot requests (always uses the application osu! token, no user session).
     *
     * @param settings recommendation filters and target {@code playerId}
     * @param updateScores whether to refresh top/recent scores from osu! API v2 if stale
     * @param syncPlayHistory whether to enqueue a background played-maps sync for the target player
     * @return ranked compact {@link VariantTable.VariantRows}
     * @throws IllegalArgumentException if {@code settings} are invalid or lack {@code playerId}
     * @throws ScoreCollector.PlayerNotFoundException if osu! returns 404 for the target player
     */
    public VariantTable.VariantRows recommendForBot(RecommendationSettings settings, boolean updateScores, boolean syncPlayHistory) {
        return recommendPlayer(settings, null, null, updateScores, null, syncPlayHistory);
    }

    /**
     * Executes the full recommendation flow: validates settings, optionally enqueues play-history sync,
     * acquires a concurrency permit, refreshes stale scores from osu! API v2, and runs the local scoring pipeline.
     *
     * @param settings recommendation request settings (normalized in place)
     * @param sessionId caller's browser session ID (nullable for bot requests)
     * @param sessionPlayerId caller's authenticated osu! player ID (nullable for bot requests)
     * @param updateScores whether to refresh player scores online when outside the 2-minute refresh interval
     * @param cancelToken optional cooperative cancellation flag checked between stages and inside loops
     * @param syncPlayHistory whether to trigger a background played-maps sync for {@code settings.playerId}
     * @return ranked compact {@link VariantTable.VariantRows}
     * @throws IllegalArgumentException if {@code settings} fail validation or omit {@code playerId}
     * @throws IllegalStateException if {@code updateScores} is true without OAuth configuration
     * @throws ContentSimilarity.CancellationException if {@code cancelToken} is triggered or the thread is interrupted
     * @throws ScoreCollector.PlayerNotFoundException if the target player does not exist on osu!
     * @throws OsuOAuthService.OsuAuthorizationRevokedException if the user's OAuth refresh token was revoked
     */
    public VariantTable.VariantRows recommendPlayer(
            RecommendationSettings settings, String sessionId, Long sessionPlayerId,
            boolean updateScores, AtomicBoolean cancelToken, boolean syncPlayHistory
    ) {
        validateRequest(settings);
        if (syncPlayHistory && playedMapsSyncWorker != null) {
            playedMapsSyncWorker.requestSync(settings.playerId);
        }
        try {
            concurrency.acquire();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new ContentSimilarity.CancellationException();
        }
        try {
            ContentSimilarity.checkCancelled(cancelToken);
            if (updateScores) {
                if (scoreCollector.scoresRefreshedRecently(settings.playerId)) {
                    log.info("Player {}: scores refreshed recently, not fetching them again.", settings.playerId);
                } else {
                    if (oauthService == null || apiClientFactory == null) {
                        throw new IllegalStateException("OAuth service is not configured for score updates.");
                    }
                    // Use the user's OAuth token when fetching their own scores; use app credentials when querying another player.
                    boolean queryingOwnAccount = settings.playerId.equals(sessionPlayerId) && sessionId != null;
                    OsuApiClient api = queryingOwnAccount
                            ? apiClientFactory.forUserToken(oauthService.getAccessToken(sessionId))
                            : apiClientFactory.forApplication();
                    ContentSimilarity.checkCancelled(cancelToken);
                    scoreCollector.updatePlayerScores(api, settings.playerId);
                }
            }
            return runLocalPipeline(settings, cancelToken);
        } finally {
            concurrency.release();
        }
    }

    /**
     * Pure local recommendation pipeline using already-stored scores in {@code app.db} without calling osu! API v2.
     *
     * @param settings recommendation request settings (must include {@code playerId})
     * @param cancelToken optional cooperative cancellation flag
     * @return ranked compact {@link VariantTable.VariantRows}
     * @throws IllegalArgumentException if {@code settings} fail validation or omit {@code playerId}
     * @throws ContentSimilarity.CancellationException if cancelled
     */
    public VariantTable.VariantRows recommendPlayerFromStoredScores(RecommendationSettings settings, AtomicBoolean cancelToken) {
        validateRequest(settings);
        return runLocalPipeline(settings, cancelToken);
    }

    private VariantTable.VariantRows runLocalPipeline(RecommendationSettings s, AtomicBoolean cancelToken) {
        long playerId = s.playerId;
        ContentSimilarity.checkCancelled(cancelToken);
        List<ScoreRepository.PlayerScore> playerScores = scores.loadPlayerScores(playerId);
        Set<String> playedIds = s.excludeAlreadyPlayed
                ? playedBeatmaps.loadPlayedBeatmapIds(playerId, playerScores)
                : Set.of();

        ContentSimilarity.SimilarityOptions simOptions = new ContentSimilarity.SimilarityOptions(
                s.neighborsK, s.similarityFeatureWeights,
                s.excludeAlreadyPlayed, "all".equals(s.beatmapStatus) ? null : s.beatmapStatus
        );
        ContentSimilarity.SeedSimilarityResult simResult = ContentSimilarity.buildSeedSimilarity(
                catalog, playerScores, playedIds, simOptions, cancelToken
        );
        double[] similarity = simResult.similarities();
        if (!hasAnyMatch(similarity)) {
            return VariantTable.VariantRows.empty(catalog);
        }
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> modPrefs = ModPreferences.getPreferredMods(playerId, playerScores, s.topWeight, s.recentWeight, s.ppWeight);
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> diffProfile = VariantRanking.getPlayerDifficultyProfiles(
                catalog, playerScores, VariantRanking.AbilityWeightParams.fromSettings(s), s.excludeRecentPlays, cancelToken
        );
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> categoryPrefs = ClassifierInfluence.getPlayerCategoryPreferences(
                catalog, playerScores, s.recencyHalfLifeDays, s.abilityTopWeight, s.abilityRecentWeight, s.abilityPpWeight
        );
        ContentSimilarity.checkCancelled(cancelToken);

        VariantTable.VariantRows ranked = VariantRanking.rankVariants(
                catalog, similarity, modPrefs, diffProfile, categoryPrefs, s, cancelToken
        ).withAttribution(simResult.attribution());
        log.info("Player {}: {} recommendations", playerId, ranked.size());
        return ranked;
    }

    private static void validateRequest(RecommendationSettings settings) {
        settings.normalizeAndValidate();
        if (settings.playerId == null) {
            throw new IllegalArgumentException("player_id is required.");
        }
    }

    private static boolean hasAnyMatch(double[] similarity) {
        for (double v : similarity) {
            if (!Double.isNaN(v)) {
                return true;
            }
        }
        return false;
    }
}
