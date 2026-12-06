package com.recommendosu.backend.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.store.ScoreRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Fetches, normalizes, and caches player top + recent osu! scores. */
@Service
public class ScoreCollector {
    private static final Logger log = LoggerFactory.getLogger(ScoreCollector.class);
    public static final int API_PAGE_SIZE = 100;
    public static final int DEFAULT_LIMIT = 200;
    /** Cooldown during which repeated requests for the same player reuse stored scores instead of hitting osu! API v2. */
    public static final Duration SCORE_REFRESH_INTERVAL = Duration.ofSeconds(120);

    private final ScoreRepository scores;
    private final VariantTable catalog;
    private final Map<Long, Long> lastRefreshedNanos = new ConcurrentHashMap<>();

    /**
     * Creates the score collector.
     *
     * @param scores persistence repository for normalized scores
     * @param catalog immutable catalog used to drop scores for beatmaps outside the ranked/loved dataset
     */
    public ScoreCollector(ScoreRepository scores, VariantTable catalog) {
        this.scores = scores;
        this.catalog = catalog;
    }

    /**
     * Checks whether {@code playerId}'s scores were refreshed within {@link #SCORE_REFRESH_INTERVAL}.
     *
     * @param playerId osu! numeric user ID
     * @return {@code true} if stored scores are still fresh and online fetching can be skipped
     */
    public boolean scoresRefreshedRecently(long playerId) {
        Long refreshedAt = lastRefreshedNanos.get(playerId);
        return refreshedAt != null && (System.nanoTime() - refreshedAt) < SCORE_REFRESH_INTERVAL.toNanos();
    }

    private void markRefreshed(long playerId) {
        long now = System.nanoTime(), ttl = SCORE_REFRESH_INTERVAL.toNanos();
        lastRefreshedNanos.put(playerId, now);
        lastRefreshedNanos.entrySet().removeIf(e -> (now - e.getValue()) >= ttl);
    }

    /**
     * Raw JSON score lists returned concurrently from osu! API v2.
     *
     * @param topScores JSON nodes from {@code /scores/best}
     * @param recentScores JSON nodes from {@code /scores/recent}
     */
    public record FetchedScores(List<JsonNode> topScores, List<JsonNode> recentScores) {}

    /**
     * Concurrently fetches up to {@code limit} top plays and {@code limit} recent plays (including fails)
     * on Java 25 virtual threads.
     *
     * @param api osu! API v2 client
     * @param playerId osu! numeric user ID
     * @param limit maximum scores to fetch per endpoint
     * @return {@link FetchedScores} containing both raw JSON lists
     * @throws PlayerNotFoundException if osu! returns HTTP 404 for {@code playerId}
     * @throws OsuApiClient.OsuApiException if an upstream API error occurs
     * @throws IllegalStateException if interrupted while awaiting virtual threads
     */
    public FetchedScores fetchPlayerScores(OsuApiClient api, long playerId, int limit) {
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<JsonNode>> top = exec.submit(() -> fetchPaginated(api, "/users/" + playerId + "/scores/best", limit));
            Future<List<JsonNode>> recent = exec.submit(() -> fetchPaginated(api, "/users/" + playerId + "/scores/recent", limit));
            return new FetchedScores(top.get(), recent.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while fetching player scores", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof OsuApiClient.OsuApiNotFoundException) {
                throw new PlayerNotFoundException(playerId, cause);
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
    }

    /**
     * Paginates an osu! API v2 score endpoint ({@code mode=osu}, {@code include_fails=1}) in chunks of {@link #API_PAGE_SIZE}.
     *
     * @param api osu! API v2 client
     * @param endpoint score endpoint path (e.g. {@code /users/123/scores/best})
     * @param limit maximum total score entries to collect
     * @return raw JSON score nodes returned across pages
     * @throws OsuApiClient.OsuApiException on upstream API errors
     */
    public static List<JsonNode> fetchPaginated(OsuApiClient api, String endpoint, int limit) {
        List<JsonNode> fetched = new ArrayList<>();
        while (fetched.size() < limit) {
            int pageSize = Math.min(API_PAGE_SIZE, limit - fetched.size());
            JsonNode page = api.get(endpoint, Map.of(
                    "limit", String.valueOf(pageSize), "offset", String.valueOf(fetched.size()),
                    "include_fails", "1", "mode", "osu"));
            if (page == null || !page.isArray()) {
                break;
            }
            page.forEach(fetched::add);
            if (page.size() < pageSize) {
                break;
            }
        }
        return fetched;
    }

    /**
     * Normalizes a raw osu! API v2 score JSON node into a {@link ScoreRepository.ScoreRecord},
     * supporting both legacy string mod arrays and lazer object mod entries ({@code {"acronym": "HD"}}).
     *
     * @param score raw JSON score object from osu! API v2
     * @param source origin tag ({@code "top"} or {@code "recent"})
     * @return normalized score record ready for SQLite upsert
     * @throws IllegalArgumentException if required {@code id}, player ID, or {@code beatmap.id} fields are missing
     */
    public static ScoreRepository.ScoreRecord normalizeScore(JsonNode score, String source) {
        if (!score.hasNonNull("id")) {
            throw new IllegalArgumentException("Score is missing id");
        }
        Long playerId = extractPlayerId(score);
        if (playerId == null) {
            throw new IllegalArgumentException("Score " + score.get("id") + " is missing player_id");
        }
        JsonNode beatmap = score.get("beatmap");
        if (beatmap == null || !beatmap.hasNonNull("id")) {
            throw new IllegalArgumentException("Score " + score.get("id") + " is missing beatmap_id");
        }

        StringBuilder modsJoined = new StringBuilder();
        JsonNode modsNode = score.get("mods");
        if (modsNode != null && modsNode.isArray()) {
            for (int i = 0; i < modsNode.size(); i++) {
                if (i > 0) {
                    modsJoined.append(',');
                }
                JsonNode m = modsNode.get(i);
                modsJoined.append(m.isObject() && m.has("acronym") ? m.get("acronym").asText() : m.asText());
            }
        }

        return new ScoreRepository.ScoreRecord(
                score.get("id").asText(), playerId, beatmap.get("id").asText(),
                textOrNull(beatmap, "status"), longOrNull(score, "score"), intOrNull(score, "max_combo"),
                doubleOrNull(score, "accuracy"), doubleOrNull(score, "pp"), textOrNull(score, "rank"),
                modsJoined.toString(), textOrNull(score, "created_at"), source);
    }

    private static Long extractPlayerId(JsonNode score) {
        if (score.hasNonNull("user_id")) {
            return score.get("user_id").asLong();
        }
        JsonNode user = score.get("user");
        if (user != null && user.hasNonNull("id")) {
            return user.get("id").asLong();
        }
        return null;
    }

    /**
     * Normalizes and upserts top and recent scores whose beatmap exists in the loaded catalog.
     *
     * @param topScores raw JSON top score nodes
     * @param recentScores raw JSON recent score nodes
     * @return count of catalog-matched score records upserted
     * @throws IllegalArgumentException if any score is missing required identifiers
     */
    public int storePlayerScores(List<JsonNode> topScores, List<JsonNode> recentScores) {
        List<ScoreRepository.ScoreRecord> toInsert = new ArrayList<>(topScores.size() + recentScores.size());
        collectCatalogScores(topScores, "top", toInsert);
        collectCatalogScores(recentScores, "recent", toInsert);
        scores.upsertScores(toInsert);
        int total = topScores.size() + recentScores.size();
        log.info("Stored: {}, Skipped: {}", toInsert.size(), total - toInsert.size());
        return toInsert.size();
    }

    private void collectCatalogScores(List<JsonNode> rawScores, String source, List<ScoreRepository.ScoreRecord> out) {
        for (JsonNode score : rawScores) {
            ScoreRepository.ScoreRecord rec = normalizeScore(score, source);
            if (catalog.hasBeatmap(rec.beatmapId())) {
                out.add(rec);
            }
        }
    }

    /**
     * Fetches up to {@link #DEFAULT_LIMIT} top and recent plays for {@code playerId}, persists those in
     * the catalog, and records the refresh timestamp.
     *
     * @param api osu! API v2 client
     * @param playerId osu! numeric user ID
     * @return count of catalog-matched score records upserted
     * @throws PlayerNotFoundException if osu! returns HTTP 404
     * @throws OsuApiClient.OsuApiException on upstream API errors
     */
    public int updatePlayerScores(OsuApiClient api, long playerId) {
        FetchedScores fetched = fetchPlayerScores(api, playerId, DEFAULT_LIMIT);
        int stored = storePlayerScores(fetched.topScores(), fetched.recentScores());
        markRefreshed(playerId);
        log.info("Player {}: {} top scores, {} recent scores, {} records processed.",
                playerId, fetched.topScores().size(), fetched.recentScores().size(), stored);
        return stored;
    }

    private static String textOrNull(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asText() : null; }
    private static Long longOrNull(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asLong() : null; }
    private static Integer intOrNull(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asInt() : null; }
    private static Double doubleOrNull(JsonNode n, String f) { return n.hasNonNull(f) ? n.get(f).asDouble() : null; }

    /** Raised when osu! API v2 returns HTTP 404 while fetching scores for a player ID. */
    public static final class PlayerNotFoundException extends RuntimeException {
        private final long playerId;

        /**
         * Creates a player-not-found exception.
         *
         * @param playerId missing or restricted osu! numeric user ID
         * @param cause underlying 404 exception
         */
        public PlayerNotFoundException(long playerId, Throwable cause) {
            super("osu! player " + playerId + " was not found. The ID may be wrong, or the account may be restricted.", cause);
            this.playerId = playerId;
        }

        /** @return osu! user ID that was not found */
        public long playerId() {
            return playerId;
        }
    }
}
