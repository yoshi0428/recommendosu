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
    public static final Duration SCORE_REFRESH_INTERVAL = Duration.ofSeconds(120);

    private final ScoreRepository scores;
    private final VariantTable catalog;
    private final Map<Long, Long> lastRefreshedNanos = new ConcurrentHashMap<>();

    public ScoreCollector(ScoreRepository scores, VariantTable catalog) {
        this.scores = scores;
        this.catalog = catalog;
    }

    public boolean scoresRefreshedRecently(long playerId) {
        Long refreshedAt = lastRefreshedNanos.get(playerId);
        return refreshedAt != null && (System.nanoTime() - refreshedAt) < SCORE_REFRESH_INTERVAL.toNanos();
    }

    private void markRefreshed(long playerId) {
        long now = System.nanoTime(), ttl = SCORE_REFRESH_INTERVAL.toNanos();
        lastRefreshedNanos.put(playerId, now);
        lastRefreshedNanos.entrySet().removeIf(e -> (now - e.getValue()) >= ttl);
    }

    public record FetchedScores(List<JsonNode> topScores, List<JsonNode> recentScores) {}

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

    public static ScoreRepository.ScoreRecord normalizeScore(JsonNode score, String source) {
        if (!score.hasNonNull("id")) {
            throw new IllegalArgumentException("Score is missing id");
        }
        JsonNode beatmap = score.get("beatmap");

        // TODO: This condition is way too long and needs to be split for readability
        Long playerId = score.hasNonNull("user_id")
                ? Long.valueOf(score.get("user_id").asLong())
                : (score.hasNonNull("user") && score.get("user").hasNonNull("id") ? Long.valueOf(score.get("user").get("id").asLong()) : null);

        if (playerId == null) {
            throw new IllegalArgumentException("Score " + score.get("id") + " is missing player_id");
        }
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

    public static final class PlayerNotFoundException extends RuntimeException {
        private final long playerId;

        public PlayerNotFoundException(long playerId, Throwable cause) {
            super("osu! player " + playerId + " was not found. The ID may be wrong, or the account may be restricted.", cause);
            this.playerId = playerId;
        }

        public long playerId() {
            return playerId;
        }
    }
}
