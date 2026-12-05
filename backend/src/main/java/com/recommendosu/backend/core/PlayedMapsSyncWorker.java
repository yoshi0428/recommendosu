package com.recommendosu.backend.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.OsuApiClientFactory;
import com.recommendosu.backend.store.PlayedBeatmapRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Supplier;

/**
 * Low-priority background worker that fetches {@code /users/{id}/beatmapsets/most_played}
 * for logged-in and linked users at most once every 24 hours.
 */
@Service
public class PlayedMapsSyncWorker {
    private static final Logger log = LoggerFactory.getLogger(PlayedMapsSyncWorker.class);
    public static final int PAGE_SIZE = 100;
    public static final Duration RESYNC_INTERVAL = Duration.ofDays(1);

    private enum WorkerState { STOPPED, RUNNING }

    public sealed interface SyncOutcome permits SyncOutcome.Skipped, SyncOutcome.Synced {
        record Skipped() implements SyncOutcome {}
        record Synced(int beatmapCount) implements SyncOutcome {}
    }

    private final PlayedBeatmapRepository playedBeatmaps;
    private final Supplier<OsuApiClient> apiSupplier;
    private final boolean autoStart;
    private final BlockingQueue<Long> queue = new LinkedBlockingQueue<>();
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private volatile WorkerState state = WorkerState.STOPPED;
    private Thread workerThread;

    @Autowired
    public PlayedMapsSyncWorker(
            RecommendOsuProperties props, PlayedBeatmapRepository playedBeatmaps, OsuApiClientFactory apiClientFactory
    ) {
        this(playedBeatmaps, apiClientFactory::forBackground, props.isPlayedMapsSyncEnabled() && props.hasClientCredentials());
    }

    public PlayedMapsSyncWorker(PlayedBeatmapRepository playedBeatmaps, Supplier<OsuApiClient> apiSupplier) {
        this(playedBeatmaps, apiSupplier, false);
    }

    private PlayedMapsSyncWorker(PlayedBeatmapRepository playedBeatmaps, Supplier<OsuApiClient> apiSupplier, boolean autoStart) {
        this.playedBeatmaps = playedBeatmaps;
        this.apiSupplier = apiSupplier;
        this.autoStart = autoStart;
    }

    @PostConstruct
    void init() {
        if (autoStart) {
            start();
        }
    }

    public synchronized void start() {
        if (state == WorkerState.RUNNING) {
            return;
        }
        state = WorkerState.RUNNING;
        workerThread = new Thread(this::runLoop, "played-maps-sync");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    @PreDestroy
    public synchronized void stop() {
        if (state == WorkerState.STOPPED) {
            return;
        }
        state = WorkerState.STOPPED;
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
    }

    public void requestSync(long playerId) {
        if (state == WorkerState.RUNNING && queued.add(playerId)) {
            queue.offer(playerId);
        }
    }

    public SyncOutcome syncPlayer(OsuApiClient api, long playerId) {
        Instant now = Instant.now();
        Optional<Instant> last = playedBeatmaps.getPlayedBeatmapsSyncedAt(playerId);
        if (last.isPresent() && Duration.between(last.get(), now).compareTo(RESYNC_INTERVAL) < 0) {
            return new SyncOutcome.Skipped();
        }
        Map<String, Integer> played = fetchPlayedBeatmaps(api, playerId);
        playedBeatmaps.replacePlayedBeatmaps(playerId, played, now);
        log.info("Player {}: stored {} played beatmaps.", playerId, played.size());
        return new SyncOutcome.Synced(played.size());
    }

    public static Map<String, Integer> fetchPlayedBeatmaps(OsuApiClient api, long playerId) {
        Map<String, Integer> played = new HashMap<>();
        int offset = 0;
        while (true) {
            JsonNode page = api.get("/users/" + playerId + "/beatmapsets/most_played",
                    Map.of("limit", String.valueOf(PAGE_SIZE), "offset", String.valueOf(offset)));
            if (page == null || !page.isArray()) {
                return played;
            }
            for (JsonNode entry : page) {
                JsonNode beatmap = entry.get("beatmap");
                String mode = (beatmap != null && beatmap.hasNonNull("mode")) ? beatmap.get("mode").asText() : "osu";
                if ("osu".equals(mode) && entry.hasNonNull("beatmap_id")) {
                    played.put(entry.get("beatmap_id").asText(), entry.hasNonNull("count") ? entry.get("count").asInt() : 0);
                }
            }
            offset += page.size();
            if (page.size() < PAGE_SIZE) {
                return played;
            }
        }
    }

    private void runLoop() {
        OsuApiClient api = null;
        while (!Thread.currentThread().isInterrupted()) {
            long playerId;
            try {
                playerId = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                if (api == null) {
                    api = apiSupplier.get();
                }
                syncPlayer(api, playerId);
            } catch (OsuApiClient.OsuApiNotFoundException e) {
                log.info("Player {}: not found on osu!. Did not fetch played beatmaps.", playerId);
            } catch (Exception e) {
                log.error("Player {}: fetching played beatmaps failed.", playerId, e);
            } finally {
                queued.remove(playerId);
            }
        }
    }
}
