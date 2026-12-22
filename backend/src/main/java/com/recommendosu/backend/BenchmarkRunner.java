package com.recommendosu.backend;

import com.recommendosu.backend.catalog.BeatmapSearchIndex;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Offline CLI benchmark measuring cold SQLite load, {@code .jcache} save/warm load, recommendation queries, and fuzzy search. */
public final class BenchmarkRunner {
    private static final Logger log = LoggerFactory.getLogger(BenchmarkRunner.class);
    private static final int TIMED_RUNS = 3;
    private static final String SAMPLE_QUERY = "freedm";

    private record TimedQuery(VariantTable.VariantRows rows, double bestMs) {}

    private record ColdLoadMetrics(
            double loadSec, double searchIdxSec, double scaleSec, double saveSec, long cacheMb
    ) {}

    private static Path resolveDbPath(String rawPath) {
        Path normalized = Path.of(rawPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("Database file does not exist: " + normalized);
        }
        return normalized;
    }

    private static ColdLoadMetrics benchmarkColdLoad(Path dbPath, Path cachePath) throws IOException, SQLException {
        long t0 = System.nanoTime();
        VariantTable cold = VariantTable.loadFromSqlite(dbPath);
        long tLoad = System.nanoTime();
        cold.searchIndex();
        long tSearchIdx = System.nanoTime();
        cold.referenceScaling();
        long tScale = System.nanoTime();
        cold.saveCache(dbPath);
        long tSave = System.nanoTime();
        long cacheMb = Files.exists(cachePath) ? Files.size(cachePath) / (1024L * 1024L) : 0;
        return new ColdLoadMetrics(
                (tLoad - t0) / 1e9, (tSearchIdx - tLoad) / 1e9,
                (tScale - tSearchIdx) / 1e9, (tSave - tScale) / 1e9, cacheMb);
    }

    /**
     * Runs the full offline benchmark against the catalog and runtime SQLite databases and prints timing metrics.
     *
     * @param args optional positional overrides: {@code args[0]} = catalog DB path (default {@code catalog/recommender.db}),
     *             {@code args[1]} = app DB path (default {@code catalog/app.db})
     * @throws IOException if cache file I/O fails
     * @throws SQLException if database loading or SQL queries fail
     */
    public static void main(String[] args) throws IOException, SQLException {
        Path dbPath = resolveDbPath(args.length > 0 ? args[0] : "catalog/recommender.db");
        Path appDbPath = resolveDbPath(args.length > 1 ? args[1] : "catalog/app.db");
        Path cachePath = VariantTable.cachePathFor(dbPath);

        ColdLoadMetrics coldMetrics = benchmarkColdLoad(dbPath, cachePath);

        long w1 = System.nanoTime();
        VariantTable table = VariantTable.loadCached(dbPath, true);
        double warm1Sec = (System.nanoTime() - w1) / 1e9;
        if (!table.loadedFromCache) {
            throw new IllegalStateException("Expected VariantTable.loadCached to load from sidecar cache");
        }
        long w2 = System.nanoTime();
        table = VariantTable.loadCached(dbPath, true);
        double warm2Sec = (System.nanoTime() - w2) / 1e9;

        SqliteStore store = new SqliteStore(appDbPath);
        long playerId;
        try (Connection conn = store.connect(true);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT player_id, COUNT(*) FROM scores GROUP BY player_id ORDER BY 2 DESC LIMIT 1")) {
            if (!rs.next()) {
                log.info("No player scores found in {}", appDbPath);
                return;
            }
            playerId = rs.getLong(1);
            log.info("Selected player {} ({} stored scores)", playerId, rs.getInt(2));
        }

        RecommenderService service = RecommenderService.offline(table, new ScoreRepository(store), new PlayedBeatmapRepository(store));
        RecommendationSettings typical = new RecommendationSettings();
        typical.playerId = playerId;
        typical.excludedMods = List.of("EZ", "HT", "FL");

        RecommendationSettings worst = new RecommendationSettings();
        worst.playerId = playerId;
        worst.minStars = 0.0;

        // Warmup JIT
        service.recommendPlayerFromStoredScores(typical, null);
        service.recommendPlayerFromStoredScores(worst, null);

        TimedQuery typRes = benchmarkQuery(service, typical);
        TimedQuery worstRes = benchmarkQuery(service, worst);
        long searchStart = System.nanoTime();
        BeatmapSearchIndex.FilterResult searchRes = table.searchIndex().filterRows(typRes.rows(), SAMPLE_QUERY);
        double searchMs = (System.nanoTime() - searchStart) / 1e6;

        Runtime rt = Runtime.getRuntime();
        long heapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        if (log.isInfoEnabled()) {
            String summary = String.format(Locale.US, """
                            Catalog: %,d variants (%,d beatmaps, %,d search words)
                            Cold SQLite load:  %.2fs
                            Search index:      %.2fs
                            Ref scaling:       %.2fs
                            Cache save:        %.2fs (%d MB at %s)
                            Warm cache load:   %.3fs (1st: %.3fs, 2nd: %.3fs)
                            Typical query:     %.1fms (%,d results)
                            Worst-case query:  %.1fms (%,d results)
                            Fuzzy search:      %.1fms (%,d hits for '%s')
                            JVM heap used:     %d MB""",
                    table.rowCount, table.beatmapCount, table.searchIndex().wordCount(),
                    coldMetrics.loadSec(), coldMetrics.searchIdxSec(), coldMetrics.scaleSec(),
                    coldMetrics.saveSec(), coldMetrics.cacheMb(), cachePath.getFileName(),
                    Math.min(warm1Sec, warm2Sec), warm1Sec, warm2Sec,
                    typRes.bestMs(), typRes.rows().size(), worstRes.bestMs(), worstRes.rows().size(),
                    searchMs, searchRes.rows().size(), SAMPLE_QUERY, heapMb);
            log.info("{}", summary);
            log.info("Top 3 typical recommendations:");
            for (Recommendation rec : typRes.rows().slice(0, 3)) {
                String line = String.format(
                        Locale.US,
                        "  %s - %s [%s] +%s (%.2f*, score=%.4f)",
                        rec.artist(), rec.title(), rec.version(), rec.mods(), rec.starRating(), rec.finalScore()
                );
                log.info("{}", line);
            }
        }
    }

    private static TimedQuery benchmarkQuery(RecommenderService service, RecommendationSettings settings) {
        VariantTable.VariantRows rows = null;
        double bestMs = Double.POSITIVE_INFINITY;
        for (int i = 0; i < TIMED_RUNS; i++) {
            long start = System.nanoTime();
            rows = service.recommendPlayerFromStoredScores(settings, null);
            bestMs = Math.min(bestMs, (System.nanoTime() - start) / 1e6);
        }
        return new TimedQuery(rows, bestMs);
    }
}
