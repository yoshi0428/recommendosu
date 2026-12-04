package com.recommendosu.backend.core;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.store.PlayedBeatmapRepository;
import com.recommendosu.backend.store.ScoreRepository;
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

    @Autowired
    public RecommenderService(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps,
            ScoreCollector scoreCollector, OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory, PlayedMapsSyncWorker playedMapsSyncWorker) {
        this.catalog = catalog;
        this.scores = scores;
        this.playedBeatmaps = playedBeatmaps;
        this.scoreCollector = scoreCollector;
        this.oauthService = oauthService;
        this.apiClientFactory = apiClientFactory;
        this.playedMapsSyncWorker = playedMapsSyncWorker;
    }

    public static RecommenderService offline(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps) {
        return new RecommenderService(
                catalog, scores, playedBeatmaps, new ScoreCollector(scores, catalog), null, null, null);
    }

    public AtomicBoolean registerCancellation(String recommendationId) {
        AtomicBoolean token = new AtomicBoolean(false);
        activeCancellations.put(recommendationId, token);
        return token;
    }

    public boolean cancel(String recommendationId) {
        AtomicBoolean token = activeCancellations.get(recommendationId);
        if (token == null) {
            return false;
        }
        token.set(true);
        return true;
    }

    public void removeCancellation(String recommendationId) {
        activeCancellations.remove(recommendationId);
    }

    public VariantTable.VariantRows recommendForBot(
            RecommendationSettings settings, boolean updateScores, boolean syncPlayHistory) {
        return recommendPlayer(settings, null, null, updateScores, null, syncPlayHistory);
    }

    public VariantTable.VariantRows recommendPlayer(
            RecommendationSettings settings, String sessionId, Long sessionPlayerId,
            boolean updateScores, AtomicBoolean cancelToken, boolean syncPlayHistory) {
        validateRequest(settings);
        if (syncPlayHistory && playedMapsSyncWorker != null) {
            playedMapsSyncWorker.requestSync(settings.playerId);
        }
        try {
            concurrency.acquire();
        } catch (InterruptedException e) {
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
                    OsuApiClient api = (sessionPlayerId != null && settings.playerId.equals(sessionPlayerId) && sessionId != null)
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

    /** Pure local recommendation pipeline using already-stored scores in {@code app.db}. */
    public VariantTable.VariantRows recommendPlayerFromStoredScores(
            RecommendationSettings settings, AtomicBoolean cancelToken) {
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

        double[] similarity = ContentSimilarity.buildSeedSimilarityArray(
                catalog, playerScores, playedIds, s.neighborsK, s.similarityFeatureWeights,
                s.excludeAlreadyPlayed, "all".equals(s.beatmapStatus) ? null : s.beatmapStatus, cancelToken);
        if (!hasAnyMatch(similarity)) {
            return VariantTable.VariantRows.empty(catalog);
        }
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> modPrefs = ModPreferences.getPreferredMods(
                playerId, playerScores, s.topWeight, s.recentWeight, s.ppWeight);
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> diffProfile = VariantRanking.getPlayerDifficultyProfiles(
                catalog, playerScores, s.recencyHalfLifeDays, s.abilityTopWeight,
                s.abilityRecentWeight, s.abilityPpWeight, s.excludeRecentPlays, cancelToken);
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> categoryPrefs = ClassifierInfluence.getPlayerCategoryPreferences(
                catalog, playerScores, s.recencyHalfLifeDays, s.abilityTopWeight,
                s.abilityRecentWeight, s.abilityPpWeight);
        ContentSimilarity.checkCancelled(cancelToken);

        VariantTable.VariantRows ranked = VariantRanking.rankVariants(
                catalog, similarity, modPrefs, diffProfile, categoryPrefs, s, cancelToken);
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
