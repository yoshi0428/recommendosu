package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.PlayedMapsSyncWorker;
import com.recommendosu.backend.player.ScoreCollector;

import com.recommendosu.backend.auth.OsuOAuthService;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.feedback.FeedbackRepository;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates recommendation requests with bounded CPU compute concurrency (default 2),
 * cooperative cancellation, osu! score refreshes (executed outside the compute semaphore),
 * background played-maps syncing, and all scoring stages.
 */
@Service
public class RecommenderService {
    private static final Logger log = LoggerFactory.getLogger(RecommenderService.class);
    /** Default cap on concurrent CPU/memory-intensive recommendation runs to prevent heap spikes under burst load. */
    public static final int RECOMMENDATION_CONCURRENCY = 2;

    private final VariantTable catalog;
    private final ScoreRepository scores;
    private final PlayedBeatmapRepository playedBeatmaps;
    private final FeedbackRepository feedbackRepository;
    private final ScoreCollector scoreCollector;
    private final OsuOAuthService oauthService;
    private final OsuApiClientFactory apiClientFactory;
    private final PlayedMapsSyncWorker playedMapsSyncWorker;

    private final Semaphore concurrency;
    private final Map<String, AtomicBoolean> activeCancellations = new ConcurrentHashMap<>();

    @Autowired
    public RecommenderService(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps,
            FeedbackRepository feedbackRepository, ScoreCollector scoreCollector, OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory, PlayedMapsSyncWorker playedMapsSyncWorker
    ) {
        this(catalog, scores, playedBeatmaps, feedbackRepository, scoreCollector, oauthService,
                apiClientFactory, playedMapsSyncWorker, resolveDefaultConcurrency());
    }

    public RecommenderService(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps,
            ScoreCollector scoreCollector, OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory, PlayedMapsSyncWorker playedMapsSyncWorker
    ) {
        this(catalog, scores, playedBeatmaps, null, scoreCollector, oauthService,
                apiClientFactory, playedMapsSyncWorker, resolveDefaultConcurrency());
    }

    public RecommenderService(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps,
            FeedbackRepository feedbackRepository, ScoreCollector scoreCollector, OsuOAuthService oauthService,
            OsuApiClientFactory apiClientFactory, PlayedMapsSyncWorker playedMapsSyncWorker, int maxConcurrency
    ) {
        this.catalog = catalog;
        this.scores = scores;
        this.playedBeatmaps = playedBeatmaps;
        this.feedbackRepository = feedbackRepository;
        this.scoreCollector = scoreCollector;
        this.oauthService = oauthService;
        this.apiClientFactory = apiClientFactory;
        this.playedMapsSyncWorker = playedMapsSyncWorker;
        this.concurrency = new Semaphore(Math.max(1, maxConcurrency));
    }

    static int resolveDefaultConcurrency() {
        String env = System.getenv("RECOMMENDATION_CONCURRENCY");
        if (env != null && !env.isBlank()) {
            try {
                int parsed = Integer.parseInt(env.trim());
                if (parsed >= 1) {
                    return parsed;
                }
            } catch (NumberFormatException _) {
                log.warn("Ignoring invalid RECOMMENDATION_CONCURRENCY value: {}", env);
            }
        }
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, RECOMMENDATION_CONCURRENCY);
    }

    public static RecommenderService offline(VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps) {
        return new RecommenderService(catalog, scores, playedBeatmaps, null, new ScoreCollector(scores, catalog), null, null, null);
    }

    public static RecommenderService offline(
            VariantTable catalog, ScoreRepository scores, PlayedBeatmapRepository playedBeatmaps, FeedbackRepository feedbackRepository
    ) {
        return new RecommenderService(catalog, scores, playedBeatmaps, feedbackRepository, new ScoreCollector(scores, catalog), null, null, null);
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

    public VariantTable.VariantRows recommendForBot(RecommendationSettings settings, boolean updateScores, boolean syncPlayHistory) {
        return recommendPlayer(settings, null, null, updateScores, null, syncPlayHistory);
    }

    public record RecommendationRun(VariantTable.VariantRows rows, PlayerProfile profile) {}

    private record ComputedProfile(
            List<ScoreRepository.PlayerScore> playerScores,
            Map<String, Double> modPrefs,
            Map<String, Double> diffProfile,
            Map<String, Double> categoryPrefs,
            PlayerProfile profile
    ) {}

    /** Runs the full recommendation flow (validation, optional score refresh outside semaphore, and scoring). */
    public VariantTable.VariantRows recommendPlayer(
            RecommendationSettings settings, String sessionId, Long sessionPlayerId,
            boolean updateScores, AtomicBoolean cancelToken, boolean syncPlayHistory
    ) {
        return recommendPlayerWithProfile(settings, sessionId, sessionPlayerId, updateScores, cancelToken, syncPlayHistory).rows();
    }

    public RecommendationRun recommendPlayerWithProfile(
            RecommendationSettings settings, String sessionId, Long sessionPlayerId,
            boolean updateScores, AtomicBoolean cancelToken, boolean syncPlayHistory
    ) {
        validateRequest(settings);
        ContentSimilarity.checkCancelled(cancelToken);
        boolean isSeedMode = settings.seedBeatmapId != null;
        if (!isSeedMode && syncPlayHistory && playedMapsSyncWorker != null && settings.playerId != null) {
            playedMapsSyncWorker.requestSync(settings.playerId);
        }
        // Perform osu! API v2 I/O outside the compute semaphore so slow network refreshes never starve CPU permits.
        if (!isSeedMode && updateScores) {
            refreshScoresIfStale(settings.playerId, sessionId, sessionPlayerId, cancelToken);
            ContentSimilarity.checkCancelled(cancelToken);
        }
        try {
            concurrency.acquire();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new ContentSimilarity.CancellationException();
        }
        try {
            ContentSimilarity.checkCancelled(cancelToken);
            if (isSeedMode) {
                return runSingleBeatmapPipeline(settings, cancelToken, syncPlayHistory);
            }
            return runLocalPipelineWithProfile(settings, cancelToken, syncPlayHistory);
        } finally {
            concurrency.release();
        }
    }

    /**
     * Computes only the player's inferred difficulty, mod, and NM1-NM5 skill profile without scanning the catalog.
     */
    public PlayerProfile computePlayerProfile(long playerId, boolean updateScores) {
        if (updateScores) {
            refreshScoresIfStale(playerId, null, null, null);
        }
        RecommendationSettings defaults = new RecommendationSettings();
        defaults.playerId = playerId;
        return computeProfile(playerId, defaults, null).profile();
    }

    private ComputedProfile computeProfile(long playerId, RecommendationSettings s, AtomicBoolean cancelToken) {
        ContentSimilarity.checkCancelled(cancelToken);
        List<ScoreRepository.PlayerScore> playerScores = scores.loadPlayerScores(playerId);
        Map<String, Double> modPrefs = ModPreferences.getPreferredMods(
                playerId, playerScores, s.topWeight, s.recentWeight, s.ppWeight);
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> diffProfile = VariantRanking.getPlayerDifficultyProfiles(
                catalog, playerScores, VariantRanking.AbilityWeightParams.fromSettings(s), s.excludeRecentPlays, cancelToken
        );
        ContentSimilarity.checkCancelled(cancelToken);

        Map<String, Double> categoryPrefs = ClassifierInfluence.getPlayerCategoryPreferences(
                catalog, playerScores, s.recencyHalfLifeDays, s.abilityTopWeight, s.abilityRecentWeight, s.abilityPpWeight
        );
        ContentSimilarity.checkCancelled(cancelToken);

        PlayerProfile profile = buildPlayerProfile(playerId, playerScores.size(), diffProfile, modPrefs, categoryPrefs);
        return new ComputedProfile(playerScores, modPrefs, diffProfile, categoryPrefs, profile);
    }

    private void refreshScoresIfStale(long playerId, String sessionId, Long sessionPlayerId, AtomicBoolean cancelToken) {
        if (scoreCollector.scoresRefreshedRecently(playerId)) {
            log.info("Player {}: scores refreshed recently, not fetching them again.", playerId);
            return;
        }
        if (oauthService == null || apiClientFactory == null) {
            throw new IllegalStateException("OAuth service is not configured for score updates.");
        }
        boolean queryingOwnAccount = Long.valueOf(playerId).equals(sessionPlayerId) && sessionId != null;
        OsuApiClient api = queryingOwnAccount
                ? apiClientFactory.forUserToken(oauthService.getAccessToken(sessionId))
                : apiClientFactory.forApplication();
        ContentSimilarity.checkCancelled(cancelToken);
        scoreCollector.updatePlayerScores(api, playerId);
    }

    /** Pure local recommendation pipeline using stored scores without calling osu! API v2. */
    public VariantTable.VariantRows recommendPlayerFromStoredScores(RecommendationSettings settings, AtomicBoolean cancelToken) {
        validateRequest(settings);
        if (settings.seedBeatmapId != null) {
            return runSingleBeatmapPipeline(settings, cancelToken, true).rows();
        }
        return runLocalPipelineWithProfile(settings, cancelToken, true).rows();
    }

    private Set<String> resolveExcludedIds(
            Long playerId, List<ScoreRepository.PlayerScore> preloadedScores,
            RecommendationSettings s, boolean applyDismissed
    ) {
        Set<String> excludedIds = new HashSet<>();
        if (playerId == null) {
            return excludedIds;
        }
        if (s.excludeAlreadyPlayed) {
            List<ScoreRepository.PlayerScore> playerScores = preloadedScores != null
                    ? preloadedScores
                    : scores.loadPlayerScores(playerId);
            excludedIds.addAll(playedBeatmaps.loadPlayedBeatmapIds(playerId, playerScores));
        }
        if (s.excludeDismissed && applyDismissed && feedbackRepository != null) {
            excludedIds.addAll(feedbackRepository.loadDismissedBeatmapIds(playerId));
        }
        return excludedIds;
    }

    private Map<String, Double> buildSeedDifficultyProfile(int seedRow) {
        Map<String, Double> diffProfile = new LinkedHashMap<>();
        if (seedRow < 0) {
            return diffProfile;
        }
        putSeedMetric(diffProfile, "star_rating", catalog.starRating[seedRow], 0.50);
        putSeedMetric(diffProfile, "ar", catalog.arAt(seedRow), 0.50);
        putSeedMetric(diffProfile, "od", catalog.odAt(seedRow), 0.50);
        putSeedMetric(diffProfile, "bpm", catalog.bpmAt(seedRow), 15.0);
        return diffProfile;
    }

    private static void putSeedMetric(Map<String, Double> profile, String key, float value, double std) {
        if (Float.isFinite(value)) {
            profile.put(key + "_mean", (double) value);
            profile.put(key + "_std", std);
        }
    }

    private Map<String, Double> buildSeedCategoryPrefs(int seedCode) {
        if (!catalog.hasCompleteNmPrediction[seedCode]) {
            return Map.of();
        }
        Map<String, Double> categoryPrefs = new LinkedHashMap<>();
        for (int i = 0; i < Mods.NM_LABELS.size(); i++) {
            categoryPrefs.put(Mods.NM_LABELS.get(i), catalog.nmPredictionAt(seedCode, i));
        }
        return categoryPrefs;
    }

    private RecommendationRun runSingleBeatmapPipeline(RecommendationSettings s, AtomicBoolean cancelToken, boolean applyDismissed) {
        ContentSimilarity.checkCancelled(cancelToken);
        Set<String> excludedIds = resolveExcludedIds(s.playerId, null, s, applyDismissed);

        String seedMods = (s.seedMods != null && !s.seedMods.isBlank()) ? s.seedMods : "NM";
        int seedCode = catalog.beatmapCodeOf(s.seedBeatmapId);
        if (seedCode < 0 || catalog.nmRowByBeatmapCode[seedCode] < 0) {
            throw new java.util.NoSuchElementException(
                    "Beatmap " + s.seedBeatmapId + " was not found in the osu!standard catalog.");
        }
        int seedRow = catalog.findVariantRow(seedCode, seedMods);

        Map<String, Double> diffProfile = buildSeedDifficultyProfile(seedRow);
        Map<String, Double> categoryPrefs = buildSeedCategoryPrefs(seedCode);

        // If the seed uses a default-excluded mod (EZ/HT/FL), allow it so matching variants aren't filtered out.
        if (!"NM".equals(seedMods) && s.excludedMods != null && !s.excludedMods.isEmpty()) {
            List<String> seedModParts = Mods.parseModString(seedMods);
            s.excludedMods = s.excludedMods.stream().filter(m -> !seedModParts.contains(m)).toList();
        }
        Map<String, Double> modPrefs = Map.of(seedMods, 1.0);

        ContentSimilarity.SingleVariantScorer variantScorer = new ContentSimilarity.SingleVariantScorer(
                catalog, seedRow, excludedIds, s.similarityFeatureWeights);
        ContentSimilarity.SeedAttribution attribution =
                ContentSimilarity.buildSingleSeedAttribution(catalog, seedCode, seedMods);

        VariantTable.VariantRows ranked = VariantRanking.rankVariantsForSeed(
                catalog, variantScorer, modPrefs, diffProfile, categoryPrefs, s, cancelToken
        ).deduplicateByBeatmap().withAttribution(attribution);
        log.info("Seed beatmap {} ({}): {} recommendations", s.seedBeatmapId, seedMods, ranked.size());
        return new RecommendationRun(ranked, null);
    }

    private RecommendationRun runLocalPipelineWithProfile(RecommendationSettings s, AtomicBoolean cancelToken, boolean applyDismissed) {
        long playerId = s.playerId;
        ComputedProfile computed = computeProfile(playerId, s, cancelToken);
        Set<String> excludedIds = resolveExcludedIds(playerId, computed.playerScores(), s, applyDismissed);

        boolean[] eligibleMask = VariantRanking.computeEligibleBeatmapMask(
                catalog, computed.diffProfile(), s, excludedIds, cancelToken);
        ContentSimilarity.SimilarityOptions simOptions = new ContentSimilarity.SimilarityOptions(
                s.similarityFeatureWeights,
                !excludedIds.isEmpty(), s.allowsAllStatuses() ? null : s.resolvedBeatmapStatuses()
        );
        ContentSimilarity.SeedSimilarityResult simResult = ContentSimilarity.buildSeedSimilarity(
                catalog, computed.playerScores(), excludedIds, simOptions, eligibleMask, cancelToken
        );
        double[] similarity = simResult.similarities();
        if (!hasAnyMatch(similarity)) {
            return new RecommendationRun(VariantTable.VariantRows.empty(catalog), computed.profile());
        }
        ContentSimilarity.checkCancelled(cancelToken);

        VariantTable.VariantRows ranked = VariantRanking.rankVariants(
                catalog, similarity, computed.modPrefs(), computed.diffProfile(), computed.categoryPrefs(), s, cancelToken
        ).withAttribution(simResult.attribution());
        log.info("Player {}: {} recommendations", playerId, ranked.size());
        return new RecommendationRun(ranked, computed.profile());
    }

    private static PlayerProfile buildPlayerProfile(
            long playerId, int scoreCount, Map<String, Double> diffProfile,
            Map<String, Double> modPrefs, Map<String, Double> categoryPrefs
    ) {
        Map<String, Double> topMods = new LinkedHashMap<>();
        if (modPrefs != null && !modPrefs.isEmpty()) {
            double total = modPrefs.values().stream().mapToDouble(Double::doubleValue).sum();
            modPrefs.entrySet().stream()
                    .filter(e -> e.getValue() != null && e.getValue() > 0.0)
                    .sorted(Map.Entry.comparingByValue(Comparator.reverseOrder()))
                    .limit(6)
                    .forEach(e -> {
                        double share = total > 0.0 ? e.getValue() / total : e.getValue();
                        if (share >= 0.01) {
                            topMods.put(e.getKey(), share);
                        }
                    });
        }
        Map<String, Double> skills = categoryPrefs != null ? new LinkedHashMap<>(categoryPrefs) : Map.of();
        return new PlayerProfile(
                playerId,
                scoreCount,
                diffProfile.get("star_rating_mean"),
                diffProfile.get("star_rating_std"),
                diffProfile.get("ar_mean"),
                diffProfile.get("ar_std"),
                diffProfile.get("od_mean"),
                diffProfile.get("od_std"),
                diffProfile.get("bpm_mean"),
                diffProfile.get("bpm_std"),
                diffProfile.get("pp_mean"),
                diffProfile.get("pp_std"),
                topMods,
                skills
        );
    }

    private static void validateRequest(RecommendationSettings settings) {
        settings.normalizeAndValidate();
        if (settings.playerId == null && settings.seedBeatmapId == null) {
            throw new IllegalArgumentException("player_id or seed_beatmap_id is required.");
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
