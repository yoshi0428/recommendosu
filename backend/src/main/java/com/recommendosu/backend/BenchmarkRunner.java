package com.recommendosu.backend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.catalog.VariantTableScaler;
import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.recommend.RecommenderService;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Unified offline benchmark and load simulator measuring cold SQLite load, optional catalog scaling,
 * search index build, reference scaling, {@code .jcache} v6 save/warm load, typical/worst-case queries,
 * fuzzy search, concurrent bursts, heap usage, and OS RSS in one run.
 */
public final class BenchmarkRunner {
    private static final Logger log = LoggerFactory.getLogger(BenchmarkRunner.class);
    private static final int TIMED_RUNS = 3;
    private static final String SAMPLE_QUERY = "freedm";
    private static final String DEFAULT_DB = "catalog/recommender.db";
    private static final String DEFAULT_APP_DB = "catalog/app.db";
    private static final String DEFAULT_STATE_DB = "catalog/store/ingest_state.db";

    private BenchmarkRunner() {}

    /** Interactive benchmark configuration. */
    public record Config(
            Path dbPath, Path appDbPath, Path stateDbPath,
            int scale, int concurrency, boolean testJcache
    ) {}

    private record TimedQuery(VariantTable.VariantRows rows, double bestMs) {}

    private record CacheMetrics(double saveSec, long cacheMb, double warm1Sec, double warm2Sec) {}

    private record LoadMetrics(
            VariantTable table, double loadSec, double scaleSec,
            double searchIdxSec, double refScaleSec, CacheMetrics cache
    ) {}

    private record BurstMetrics(double wallMs, long cachedMb) {}

    private record QuerySuite(
            TimedQuery ranked, TimedQuery all, double searchMs, int searchHits,
            TimedQuery worst, BurstMetrics burst
    ) {}

    public static void main() throws IOException, SQLException, InterruptedException, ExecutionException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        run(promptConfig(reader));
    }

    /** Prompts interactively on {@code in} for benchmark parameters, using defaults on blank input. */
    public static Config promptConfig(BufferedReader in) throws IOException {
        Path db = resolveDbPath(promptString(in, "Catalog DB path", DEFAULT_DB));
        Path appDb = resolveDbPath(promptString(in, "App DB path", DEFAULT_APP_DB));
        int scale = promptInt(in, "Catalog scale factor (1 = actual DB, e.g. 10 = 10x load)", 1, 1);
        Path stateDb = null;
        if (scale > 1) {
            String stateRaw = promptString(in, "Ingest state DB path ('none' to skip real metadata)", DEFAULT_STATE_DB);
            stateDb = "none".equalsIgnoreCase(stateRaw) ? null : Path.of(stateRaw);
        }
        int concurrency = promptInt(in, "Concurrent Typical-ALL workers (0 to skip)", 4, 0);
        boolean testJcache = promptBoolean(in, "Benchmark .jcache v6 save & warm load?", true);
        return new Config(db, appDb, stateDb, scale, concurrency, testJcache);
    }

    /** Runs the full benchmark suite for {@code cfg} and logs a consolidated summary. */
    public static void run(Config cfg) throws IOException, SQLException, InterruptedException, ExecutionException {
        long maxMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        log.info("=== BenchmarkRunner (scale={}x, CPUs={}, Xmx={} MB, concurrency={}) ===",
                cfg.scale(), Runtime.getRuntime().availableProcessors(), maxMb, cfg.concurrency());

        LoadMetrics load = loadAndCacheCatalog(cfg);
        VariantTable table = load.table();

        SqliteStore store = new SqliteStore(cfg.appDbPath());
        long playerId = selectTopPlayer(store);
        if (playerId < 0) {
            log.info("No player scores found in {}", cfg.appDbPath());
            return;
        }

        RecommenderService service = RecommenderService.offline(
                table, new ScoreRepository(store), new PlayedBeatmapRepository(store));
        RecommendationSettings typRanked = settingsFor(playerId, List.of("ranked"), List.of("EZ", "HT", "FL"), null);
        RecommendationSettings typAll = settingsFor(playerId, com.recommendosu.shared.Mods.BEATMAP_STATUSES, List.of("EZ", "HT", "FL"), null);
        RecommendationSettings worstAll = settingsFor(playerId, com.recommendosu.shared.Mods.BEATMAP_STATUSES, null, 0.0);

        // Warmup JIT
        service.recommendPlayerFromStoredScores(typRanked, null);
        service.recommendPlayerFromStoredScores(typAll, null);

        TimedQuery rankedRes = benchmarkQuery(service, typRanked, TIMED_RUNS);
        TimedQuery allRes = benchmarkQuery(service, typAll, TIMED_RUNS);

        long searchStart = System.nanoTime();
        int[] searchPositions = table.searchIndex().filterPositions(allRes.rows(), SAMPLE_QUERY);
        double searchMs = (System.nanoTime() - searchStart) / 1e6;

        TimedQuery worstRes = benchmarkQuery(service, worstAll, 2);
        BurstMetrics burst = cfg.concurrency() > 0
                ? benchmarkConcurrentBurst(service, typAll, cfg.concurrency())
                : null;

        logSummary(cfg, load, new QuerySuite(rankedRes, allRes, searchMs, searchPositions.length, worstRes, burst));
    }

    private static LoadMetrics loadAndCacheCatalog(Config cfg) throws IOException, SQLException {
        long t0 = System.nanoTime();
        VariantTable base = VariantTable.loadFromSqlite(cfg.dbPath());
        double loadSec = (System.nanoTime() - t0) / 1e9;

        double scaleSec = 0.0;
        VariantTable table = base;
        if (cfg.scale() > 1) {
            long ts = System.nanoTime();
            table = VariantTableScaler.scale(base, cfg.scale(), cfg.stateDbPath());
            scaleSec = (System.nanoTime() - ts) / 1e9;
        }

        long tIdx = System.nanoTime();
        table.searchIndex();
        double searchIdxSec = (System.nanoTime() - tIdx) / 1e9;

        long tRef = System.nanoTime();
        table.referenceScaling();
        double refScaleSec = (System.nanoTime() - tRef) / 1e9;

        if (!cfg.testJcache()) {
            return new LoadMetrics(table, loadSec, scaleSec, searchIdxSec, refScaleSec, null);
        }
        return benchmarkJcache(cfg, new LoadMetrics(table, loadSec, scaleSec, searchIdxSec, refScaleSec, null));
    }

    private static LoadMetrics benchmarkJcache(Config cfg, LoadMetrics cold) throws IOException, SQLException {
        boolean useTemp = cfg.scale() > 1;
        Path tmpDir = useTemp ? createPrivateTempDir(cfg.dbPath().getParent()) : null;
        Path targetDb = useTemp ? tmpDir.resolve("sim_" + cfg.scale() + "x.db") : cfg.dbPath();
        Path cachePath = VariantTable.cachePathFor(targetDb);
        try {
            if (useTemp) {
                Files.writeString(targetDb, "sim");
            }
            long tSave = System.nanoTime();
            cold.table().saveCache(targetDb);
            double saveSec = (System.nanoTime() - tSave) / 1e9;
            long cacheMb = Files.exists(cachePath) ? Files.size(cachePath) / (1024L * 1024L) : 0;

            long w1 = System.nanoTime();
            VariantTable warm = VariantTable.loadCached(targetDb, true);
            double warm1Sec = (System.nanoTime() - w1) / 1e9;
            if (!warm.loadedFromCache) {
                throw new IllegalStateException("Expected VariantTable.loadCached to load from sidecar cache");
            }
            long w2 = System.nanoTime();
            warm = VariantTable.loadCached(targetDb, true);
            double warm2Sec = (System.nanoTime() - w2) / 1e9;

            return new LoadMetrics(warm, cold.loadSec(), cold.scaleSec(), cold.searchIdxSec(), cold.refScaleSec(),
                    new CacheMetrics(saveSec, cacheMb, warm1Sec, warm2Sec));
        } finally {
            if (useTemp) {
                Files.deleteIfExists(cachePath);
                Files.deleteIfExists(targetDb);
                Files.deleteIfExists(tmpDir);
            }
        }
    }

    private static TimedQuery benchmarkQuery(RecommenderService service, RecommendationSettings settings, int runs) {
        VariantTable.VariantRows rows = null;
        double bestMs = Double.POSITIVE_INFINITY;
        for (int i = 0; i < runs; i++) {
            long start = System.nanoTime();
            rows = service.recommendPlayerFromStoredScores(settings, null);
            bestMs = Math.min(bestMs, (System.nanoTime() - start) / 1e6);
        }
        return new TimedQuery(rows, bestMs);
    }

    private static BurstMetrics benchmarkConcurrentBurst(
            RecommenderService service, RecommendationSettings settings, int concurrency
    ) throws InterruptedException, ExecutionException {
        try (ExecutorService pool = Executors.newFixedThreadPool(concurrency)) {
            long t0 = System.nanoTime();
            List<Future<VariantTable.VariantRows>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> service.recommendPlayerFromStoredScores(settings, null)));
            }
            long cachedBytes = 0L;
            for (Future<VariantTable.VariantRows> f : futures) {
                cachedBytes += f.get().estimatedBytes();
            }
            return new BurstMetrics((System.nanoTime() - t0) / 1e6, cachedBytes / (1024L * 1024L));
        }
    }

    private static void logSummary(Config cfg, LoadMetrics load, QuerySuite q) {
        if (!log.isInfoEnabled()) {
            return;
        }
        VariantTable table = load.table();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, """
                        Catalog:            %,d variants (%,d beatmaps, %,d search words, scale=%dx)
                        Cold SQLite load:   %.2fs""",
                table.rowCount, table.beatmapCount, table.searchIndex().wordCount(), cfg.scale(), load.loadSec()));
        if (cfg.scale() > 1) {
            sb.append(String.format(Locale.US, "%nScale (%dx) build:   %.2fs", cfg.scale(), load.scaleSec()));
        }
        sb.append(String.format(Locale.US, """
                        %nSearch index:       %.2fs
                        Ref scaling:        %.2fs""", load.searchIdxSec(), load.refScaleSec()));
        if (load.cache() != null) {
            CacheMetrics c = load.cache();
            sb.append(String.format(Locale.US, """
                            %nCache save (.jcache): %.2fs (%d MB)
                            Warm cache load:    %.3fs (1st: %.3fs, 2nd: %.3fs)""",
                    c.saveSec(), c.cacheMb(), Math.min(c.warm1Sec(), c.warm2Sec()), c.warm1Sec(), c.warm2Sec()));
        }
        sb.append(String.format(Locale.US, """
                        %nTypical Ranked:     %.1f ms (%,d rows, %.1f MB)
                        Typical ALL:        %.1f ms (%,d rows, %.1f MB)
                        Fuzzy search:       %.1f ms (%,d hits for '%s')
                        Worst-case ALL 0*:  %.1f ms (%,d rows, %.1f MB)""",
                q.ranked().bestMs(), q.ranked().rows().size(), q.ranked().rows().estimatedBytes() / 1e6,
                q.all().bestMs(), q.all().rows().size(), q.all().rows().estimatedBytes() / 1e6,
                q.searchMs(), q.searchHits(), SAMPLE_QUERY,
                q.worst().bestMs(), q.worst().rows().size(), q.worst().rows().estimatedBytes() / 1e6));
        if (q.burst() != null) {
            sb.append(String.format(Locale.US, "%n%dx Concurrent ALL:  %.1f ms wall (cached=%d MB)",
                    cfg.concurrency(), q.burst().wallMs(), q.burst().cachedMb()));
        }
        sb.append(String.format(Locale.US, "%nMemory:             heap=%d MB | %s", usedHeapMb(), procMemLine()));

        log.info("{}", sb);
        log.info("Top 3 Typical ALL recommendations:");
        for (Recommendation rec : q.all().rows().slice(0, 3)) {
            log.info("  {} - {} [{}] +{} ({}*, score={})",
                    rec.artist(), rec.title(), rec.version(), rec.mods(),
                    String.format(Locale.US, "%.2f", rec.starRating()),
                    String.format(Locale.US, "%.4f", rec.finalScore()));
        }
    }

    private static Path createPrivateTempDir(Path parentDir) throws IOException {
        Path baseDir = parentDir != null && Files.isWritable(parentDir)
                ? parentDir
                : Path.of("").toAbsolutePath().normalize();
        try {
            return Files.createTempDirectory(
                    baseDir,
                    ".recommendosu-bench-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            );
        } catch (UnsupportedOperationException _) {
            return Files.createTempDirectory(baseDir, ".recommendosu-bench-");
        }
    }

    private static Path resolveDbPath(String rawPath) {
        Path normalized = Path.of(rawPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("Database file does not exist: " + normalized);
        }
        return normalized;
    }

    private static RecommendationSettings settingsFor(
            long playerId, List<String> statuses, List<String> excludedMods, Double minStars
    ) {
        RecommendationSettings s = new RecommendationSettings();
        s.playerId = playerId;
        s.beatmapStatuses = new ArrayList<>(statuses);
        s.excludedMods = excludedMods;
        s.minStars = minStars;
        return s;
    }

    private static long selectTopPlayer(SqliteStore store) {
        return store.queryOneReadOnly(
                "SELECT player_id, COUNT(*) FROM scores GROUP BY player_id ORDER BY 2 DESC LIMIT 1",
                rs -> {
                    long playerId = rs.getLong(1);
                    log.info("Selected player {} ({} stored scores)", playerId, rs.getInt(2));
                    return playerId;
                }
        ).orElse(-1L);
    }

    private static String promptString(BufferedReader in, String label, String defaultValue) throws IOException {
        log.info("{} [{}]:", label, defaultValue);
        String line = in.readLine();
        return (line == null || line.isBlank()) ? defaultValue : line.trim();
    }

    private static int promptInt(BufferedReader in, String label, int defaultValue, int minValue) throws IOException {
        while (true) {
            log.info("{} [{}]:", label, defaultValue);
            String line = in.readLine();
            if (line == null || line.isBlank()) {
                return defaultValue;
            }
            try {
                int parsed = Integer.parseInt(line.trim());
                if (parsed >= minValue) {
                    return parsed;
                }
                log.warn("Value must be >= {} (got {}).", minValue, parsed);
            } catch (NumberFormatException _) {
                log.warn("Invalid integer: '{}'. Please try again.", line.trim());
            }
        }
    }

    private static boolean promptBoolean(BufferedReader in, String label, boolean defaultValue) throws IOException {
        String hint = defaultValue ? "Y/n" : "y/N";
        log.info("{} [{}]:", label, hint);
        String line = in.readLine();
        if (line == null || line.isBlank()) {
            return defaultValue;
        }
        String trimmed = line.trim().toLowerCase(Locale.ROOT);
        return "y".equals(trimmed) || "yes".equals(trimmed) || "true".equals(trimmed);
    }

    private static long usedHeapMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
    }

    private static String procMemLine() {
        Path status = Path.of("/proc/self/status");
        if (!Files.isReadable(status)) {
            return "n/a";
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("VmRSS:") || line.startsWith("VmHWM:")) {
                    if (!sb.isEmpty()) {
                        sb.append(", ");
                    }
                    sb.append(line.trim().replaceAll("\\s+", " "));
                }
            }
            return sb.isEmpty() ? "n/a" : sb.toString();
        } catch (IOException _) {
            return "n/a";
        }
    }
}
