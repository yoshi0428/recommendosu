package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.ScoringDefaults;
import com.recommendosu.shared.dto.RecommendationConfig;
import com.recommendosu.shared.dto.RecommendationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reproducible offline temporal-holdout evaluator for the production recommendation engine.
 *
 * <p>Splits each eligible player's timestamped {@code top} plays chronologically (default 80/20),
 * shifts training timestamps to preserve 30-day recency decay at the split cutoff, evaluates
 * component ablations and SR-window sensitivity using the production scoring classes, and writes
 * a JSON report for notebook analysis.
 */
public final class RecommenderEvaluator {
    private static final Logger log = LoggerFactory.getLogger(RecommenderEvaluator.class);

    private static final String DEFAULT_DB = "catalog/recommender.db";
    private static final String DEFAULT_PUBLIC_APP_DB = "catalog/app.public.db";
    private static final String DEFAULT_FALLBACK_APP_DB = "catalog/app.db";
    private static final String DEFAULT_OUT = "catalog/recommender_eval_results.json";

    private static final String NAME_RANDOM = "Random (same pool)";
    private static final String NAME_DIFF_ONLY = "Difficulty-Only";
    private static final String NAME_CONTENT_ONLY = "Content-Only";
    private static final String NAME_NO_CLF = "Prod w/o Classifier";
    private static final String NAME_LEGACY = "Baseline (50/25/05/20)";
    private static final String NAME_DEFAULT = "Default (50/20/10/20)";
    private static final String NAME_MOD15 = "Mod 0.15 (45/20/15/20)";
    private static final String SCOPE_PROTOCOL_A = "Protocol A";
    private static final String SCOPE_PROTOCOL_B = "Protocol B";
    private static final String SCOPE_SR_SWEEP = "SR Sweep";
    private static final String SR_DEFAULT_LABEL = "1.00 * std";
    private static final String SR_UNBOUNDED_LABEL = "Unbounded";

    private static final Set<String> PROTOCOL_B_NAMES = Set.of(
            NAME_RANDOM, NAME_DIFF_ONLY, NAME_CONTENT_ONLY, NAME_NO_CLF, NAME_LEGACY, NAME_DEFAULT, NAME_MOD15);

    private enum Metric {
        HR20("hr20"), HR50("hr50"), HR100("hr100"),
        REC50("rec50"), REC100("rec100"), REC500("rec500"),
        NDCG100("ndcg100"), MRR("mrr"), MED_RANK_PCT("med_rank_pct"),
        EX_HR20("ex_hr20"), EX_HR50("ex_hr50"), EX_HR100("ex_hr100"),
        EX_REC100("ex_rec100"), EX_NDCG100("ex_ndcg100"), EX_MRR("ex_mrr"),
        REACHABILITY("reachability"), EXACT_REACHABILITY("exact_reachability"),
        AVG_POOL("avg_pool"), TOTAL_MS(null);

        final String jsonKey;

        Metric(String jsonKey) {
            this.jsonKey = jsonKey;
        }
    }

    private RecommenderEvaluator() {}

    /** CLI / programmatic configuration for an evaluation run. */
    public record RunConfig(
            Path dbPath, Path appDbPath, Path outPath,
            int minTopScores, double trainFraction, boolean useCache
    ) {}

    private record RawScore(String beatmapId, String mods, double pp, Instant createdAt, String rank) {}

    private record PlayerSplit(
            long playerId, List<ScoreRepository.PlayerScore> trainScores,
            Set<String> trainBeatmapIds, Set<String> testBeatmapIds, Set<String> testExactKeys
    ) {}

    private record EvalSpec(String name, Map<String, Double> weights, List<String> sortKeys, boolean isRandom) {}

    private static final class PreparedPlayer {
        final PlayerSplit split;
        final RecommendationSettings base;
        final Map<String, Double> modPrefs;
        final Map<String, Double> diffProfile;
        final Map<String, Double> categoryPrefs;
        final double[] similarity;
        final double simMs;

        PreparedPlayer(
                PlayerSplit split, RecommendationSettings base, Map<String, Double> modPrefs,
                Map<String, Double> diffProfile, Map<String, Double> categoryPrefs, double[] similarity, double simMs
        ) {
            this.split = split;
            this.base = base;
            this.modPrefs = modPrefs;
            this.diffProfile = diffProfile;
            this.categoryPrefs = categoryPrefs;
            this.similarity = similarity;
            this.simMs = simMs;
        }
    }

    private static final class RankAccumulator {
        final Set<String> seenBm = new HashSet<>();
        final Set<String> seenEx = new HashSet<>();
        final int[] bmHits = new int[4];
        final int[] exHits = new int[3];
        final List<Double> rankPcts = new ArrayList<>();
        double dcg;
        double exDcg;
        double mrr;
        double exMrr;

        void recordBeatmap(String bm, int rank1, int poolSize) {
            if (seenBm.add(bm)) {
                rankPcts.add((double) rank1 / poolSize);
                if (mrr == 0.0) {
                    mrr = 1.0 / rank1;
                }
                dcg += accumulateHits(rank1, bmHits, true);
            }
        }

        void recordExact(String exKey, Set<String> testEx, int rank1) {
            if (testEx.contains(exKey) && seenEx.add(exKey)) {
                if (exMrr == 0.0) {
                    exMrr = 1.0 / rank1;
                }
                exDcg += accumulateHits(rank1, exHits, false);
            }
        }

        private static double accumulateHits(int rank1, int[] hits, boolean track500) {
            if (rank1 <= 20) hits[0]++;
            if (rank1 <= 50) hits[1]++;
            if (track500 && rank1 <= 500) hits[3]++;
            if (rank1 <= 100) {
                hits[2]++;
                return 1.0 / (Math.log(rank1 + 1.0) / Math.log(2.0));
            }
            return 0.0;
        }
    }

    public static void main(String[] args) throws IOException, SQLException {
        RunConfig cfg = parseArgs(args);
        Map<String, Object> report = evaluate(cfg);
        if (cfg.outPath() != null) {
            Path parent = cfg.outPath().toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            JsonSupport.MAPPER.writerWithDefaultPrettyPrinter().writeValue(cfg.outPath().toFile(), report);
            log.info("Wrote recommender evaluation report to {}", cfg.outPath());
        }
    }

    /** Parses command-line flags with repository defaults. */
    public static RunConfig parseArgs(String[] args) {
        Path db = Path.of(DEFAULT_DB);
        Path appDb = Path.of(Files.isRegularFile(Path.of(DEFAULT_PUBLIC_APP_DB))
                ? DEFAULT_PUBLIC_APP_DB : DEFAULT_FALLBACK_APP_DB);
        Path out = Path.of(DEFAULT_OUT);
        int minScores = 30;
        double trainFrac = 0.80;
        boolean useCache = true;

        int i = 0;
        while (i < args.length) {
            String flag = args[i];
            if ("--no-cache".equals(flag)) {
                useCache = false;
                i++;
            } else if (i + 1 < args.length) {
                String val = args[i + 1];
                switch (flag) {
                    case "--db" -> db = Path.of(val);
                    case "--app-db" -> appDb = Path.of(val);
                    case "--out" -> out = Path.of(val);
                    case "--min-scores" -> minScores = Integer.parseInt(val);
                    case "--train-frac" -> trainFrac = Double.parseDouble(val);
                    default -> throw new IllegalArgumentException("Unknown flag: " + flag);
                }
                i += 2;
            } else {
                i++;
            }
        }
        return new RunConfig(db, appDb, out, minScores, trainFrac, useCache);
    }

    /** Runs the full temporal-holdout evaluation suite and returns a JSON-serializable report map. */
    public static Map<String, Object> evaluate(RunConfig cfg) throws SQLException {
        VariantTable catalog = VariantTable.loadCached(cfg.dbPath(), cfg.useCache());
        List<PlayerSplit> splits = buildTemporalSplits(cfg.appDbPath(), cfg.minTopScores(), cfg.trainFraction());
        log.info("Evaluating {} players on {} beatmaps ({} variants)",
                splits.size(), catalog.beatmapCount, catalog.rowCount);

        List<EvalSpec> specsA = buildAllSpecs();
        List<EvalSpec> specsB = specsA.stream().filter(s -> PROTOCOL_B_NAMES.contains(s.name())).toList();

        Map<String, List<double[]>> protoA = runBatch(catalog, splits, ScoringDefaults.DIFFICULTY_STAR_STD_MULTIPLIER, specsA);
        Map<String, List<double[]>> protoB = runBatch(catalog, splits, -1.0, specsB);

        EvalSpec defaultSpec = new EvalSpec(NAME_DEFAULT, ScoringDefaults.RECOMMENDATION_WEIGHTS, ScoringDefaults.SORT_KEYS, false);
        Map<String, List<double[]>> srSweepRaw = new LinkedHashMap<>();
        List<Map<String, Object>> srSweepRows = new ArrayList<>();
        for (double mult : List.of(1.00, 1.25, 1.50, 1.75, 2.00, 2.50, -1.0)) {
            String label = mult < 0 ? SR_UNBOUNDED_LABEL : String.format("%.2f * std", mult);
            List<double[]> res = runBatch(catalog, splits, mult, List.of(defaultSpec)).get(NAME_DEFAULT);
            srSweepRaw.put(label, res);
            Map<String, Object> row = baseSummaryRow(label, res);
            row.put("sr_multiplier", mult < 0 ? null : mult);
            row.put("avg_ms", avgMetric(res, Metric.TOTAL_MS));
            row.put("p95_ms", p95Metric(res, Metric.TOTAL_MS));
            srSweepRows.add(row);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("meta", buildMeta(cfg, catalog, splits));
        report.put("protocol_a", summarizeBatch(specsA, protoA, true));
        report.put("protocol_b", summarizeBatch(specsB, protoB, false));
        report.put("sr_window_sweep", srSweepRows);
        report.put("paired_tests", buildPairedTests(protoA, protoB, srSweepRaw));
        return report;
    }

    private static List<EvalSpec> buildAllSpecs() {
        List<String> pure = List.of("final_score");
        return List.of(
                new EvalSpec(NAME_RANDOM, Map.of(), pure, true),
                new EvalSpec("Mod-Only (pure)", weights(0.0, 0.0, 1.0, 0.0), pure, false),
                new EvalSpec("Classifier-Only", weights(0.0, 0.0, 0.0, 1.0), pure, false),
                new EvalSpec(NAME_DIFF_ONLY, weights(0.0, 1.0, 0.0, 0.0), pure, false),
                new EvalSpec(NAME_CONTENT_ONLY, weights(1.0, 0.0, 0.0, 0.0), pure, false),
                new EvalSpec("Content + Difficulty", weights(0.67, 0.33, 0.0, 0.0), ScoringDefaults.SORT_KEYS, false),
                new EvalSpec(NAME_NO_CLF, weights(0.625, 0.3125, 0.0625, 0.0), ScoringDefaults.SORT_KEYS, false),
                new EvalSpec(NAME_LEGACY, weights(0.50, 0.25, 0.05, 0.20), ScoringDefaults.SORT_KEYS, false),
                new EvalSpec(NAME_DEFAULT, ScoringDefaults.RECOMMENDATION_WEIGHTS, ScoringDefaults.SORT_KEYS, false),
                new EvalSpec(NAME_MOD15, weights(0.45, 0.20, 0.15, 0.20), ScoringDefaults.SORT_KEYS, false)
        );
    }

    private static Map<String, Double> weights(double content, double diff, double mod, double clf) {
        return Map.of("content", content, "difficulty", diff, "mod_preference", mod, "classifier", clf);
    }

    private static List<PlayerSplit> buildTemporalSplits(Path appDbPath, int minTopScores, double trainFrac) throws SQLException {
        Map<Long, List<RawScore>> byPlayer = new LinkedHashMap<>();
        String url = "jdbc:sqlite:file:" + appDbPath.toAbsolutePath() + "?mode=ro";
        try (Connection conn = DriverManager.getConnection(url);
             PreparedStatement ps = conn.prepareStatement("""
                     SELECT player_id, beatmap_id, COALESCE(NULLIF(mods, ''), 'NM'), pp, created_at, rank
                     FROM scores
                     WHERE source LIKE '%top%' AND created_at IS NOT NULL AND pp IS NOT NULL
                     ORDER BY player_id
                     """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                byPlayer.computeIfAbsent(rs.getLong(1), _ -> new ArrayList<>())
                        .add(new RawScore(rs.getString(2), canonicalMods(rs.getString(3)),
                                rs.getDouble(4), parseInstant(rs.getString(5)), rs.getString(6)));
            }
        }
        Instant now = Instant.now();
        List<PlayerSplit> splits = new ArrayList<>();
        for (Map.Entry<Long, List<RawScore>> entry : byPlayer.entrySet()) {
            PlayerSplit split = splitPlayer(entry.getKey(), entry.getValue(), minTopScores, trainFrac, now);
            if (split != null) {
                splits.add(split);
            }
        }
        return splits;
    }

    private static PlayerSplit splitPlayer(
            long playerId, List<RawScore> raw, int minTopScores, double trainFrac, Instant now
    ) {
        if (raw.size() < minTopScores) {
            return null;
        }
        List<RawScore> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(RawScore::createdAt));
        int splitIdx = (int) Math.floor(sorted.size() * trainFrac);
        if (splitIdx < 1 || splitIdx >= sorted.size()) {
            return null;
        }

        List<RawScore> trainRaw = sorted.subList(0, splitIdx);
        Duration shift = Duration.between(trainRaw.getLast().createdAt(), now);
        Set<String> trainBmIds = new HashSet<>();
        List<ScoreRepository.PlayerScore> trainScores = new ArrayList<>(trainRaw.size());
        for (RawScore r : trainRaw) {
            trainBmIds.add(r.beatmapId());
            trainScores.add(new ScoreRepository.PlayerScore(
                    r.beatmapId(), r.mods(), "top", r.pp(), r.createdAt().plus(shift).toString(), r.rank()));
        }

        Set<String> testBmIds = new HashSet<>();
        Set<String> testExactKeys = new HashSet<>();
        for (RawScore r : sorted.subList(splitIdx, sorted.size())) {
            if (!trainBmIds.contains(r.beatmapId())) {
                testBmIds.add(r.beatmapId());
                testExactKeys.add(r.beatmapId() + "|" + r.mods());
            }
        }
        return testBmIds.isEmpty() ? null : new PlayerSplit(playerId, trainScores, trainBmIds, testBmIds, testExactKeys);
    }

    private static Map<String, List<double[]>> runBatch(
            VariantTable catalog, List<PlayerSplit> splits, double srMult, List<EvalSpec> specs
    ) {
        Map<String, List<double[]>> out = new LinkedHashMap<>();
        specs.forEach(s -> out.put(s.name(), new ArrayList<>(splits.size())));
        for (PlayerSplit sp : splits) {
            PreparedPlayer prepared = preparePlayer(catalog, sp, srMult);
            for (EvalSpec spec : specs) {
                out.get(spec.name()).add(evaluateSpec(catalog, prepared, spec));
            }
        }
        return out;
    }

    private static PreparedPlayer preparePlayer(VariantTable catalog, PlayerSplit sp, double srMult) {
        RecommendationSettings base = new RecommendationSettings();
        base.playerId = sp.playerId();
        base.limit = RecommendationSettings.MAX_LIMIT;
        base.excludeAlreadyPlayed = true;
        base.excludeDismissed = false;
        base.excludedMods = new ArrayList<>(Mods.DEFAULT_EXCLUDED_MODS);
        if (srMult < 0) {
            base.minStars = 0.0;
            base.maxStars = 20.0;
        } else {
            base.difficultyStarStdMultiplier = srMult;
        }
        base.normalizeAndValidate();

        Map<String, Double> modPrefs = ModPreferences.getPreferredMods(
                sp.playerId(), sp.trainScores(), base.topWeight, base.recentWeight, base.ppWeight);
        Map<String, Double> diffProfile = VariantRanking.getPlayerDifficultyProfiles(
                catalog, sp.trainScores(), VariantRanking.AbilityWeightParams.fromSettings(base), false, null);
        Map<String, Double> categoryPrefs = ClassifierInfluence.getPlayerCategoryPreferences(
                catalog, sp.trainScores(), base.recencyHalfLifeDays, base.abilityTopWeight, base.abilityRecentWeight, base.abilityPpWeight);

        long t0 = System.nanoTime();
        boolean[] eligibleMask = VariantRanking.computeEligibleBeatmapMask(
                catalog, diffProfile, base, sp.trainBeatmapIds(), null);
        ContentSimilarity.SimilarityOptions simOptions = new ContentSimilarity.SimilarityOptions(
                base.similarityFeatureWeights, true, base.allowsAllStatuses() ? null : base.resolvedBeatmapStatuses());
        double[] similarity = ContentSimilarity.buildSeedSimilarity(
                catalog, sp.trainScores(), sp.trainBeatmapIds(), simOptions, eligibleMask, null).similarities();
        return new PreparedPlayer(sp, base, modPrefs, diffProfile, categoryPrefs, similarity, (System.nanoTime() - t0) / 1e6);
    }

    private static double[] evaluateSpec(VariantTable catalog, PreparedPlayer p, EvalSpec spec) {
        RecommendationSettings s = p.base.deepCopy();
        if (!spec.isRandom()) {
            s.recommendationConfig = new RecommendationConfig(spec.weights(), spec.sortKeys());
        }
        long t0 = System.nanoTime();
        int[] rows = VariantRanking.rankVariants(
                catalog, p.similarity, p.modPrefs, p.diffProfile, p.categoryPrefs, s, null).rows();
        double rankMs = (System.nanoTime() - t0) / 1e6;
        if (spec.isRandom()) {
            rows = shuffleDeterministic(rows, p.split.playerId() * 31L + 7L);
        }
        return scoreRanking(catalog, rows, p.split, p.simMs + rankMs);
    }

    private static int[] shuffleDeterministic(int[] src, long seed) {
        int[] copy = Arrays.copyOf(src, src.length);
        long state = seed;
        for (int i = copy.length - 1; i > 0; i--) {
            state += 0x9E3779B97F4A7C15L;
            long z = (state ^ (state >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            z ^= z >>> 31;
            int j = (int) Long.remainderUnsigned(z, i + 1L);
            int tmp = copy[i];
            copy[i] = copy[j];
            copy[j] = tmp;
        }
        return copy;
    }

    private static double hit(int count) {
        return count > 0 ? 1.0 : 0.0;
    }

    private static double[] scoreRanking(VariantTable catalog, int[] rows, PlayerSplit sp, double totalMs) {
        Set<String> testBm = sp.testBeatmapIds();
        Set<String> testEx = sp.testExactKeys();
        RankAccumulator acc = new RankAccumulator();
        for (int i = 0; i < rows.length; i++) {
            int row = rows[i];
            String bm = catalog.beatmapId(catalog.beatmapCode(row));
            if (!testBm.contains(bm)) {
                continue;
            }
            acc.recordBeatmap(bm, i + 1, rows.length);
            acc.recordExact(bm + "|" + catalog.modNames[catalog.modCodes[row] & 0xFF], testEx, i + 1);
        }
        int nBm = testBm.size();
        int nEx = testEx.size();
        return new double[]{
                hit(acc.bmHits[0]), hit(acc.bmHits[1]), hit(acc.bmHits[2]),
                (double) acc.bmHits[1] / nBm, (double) acc.bmHits[2] / nBm, (double) acc.bmHits[3] / nBm,
                acc.dcg / idealDcg(Math.min(nBm, 100)), acc.mrr, medianOrOne(acc.rankPcts),
                hit(acc.exHits[0]), hit(acc.exHits[1]), hit(acc.exHits[2]),
                (double) acc.exHits[2] / nEx, acc.exDcg / idealDcg(Math.min(nEx, 100)), acc.exMrr,
                (double) acc.seenBm.size() / nBm, (double) acc.seenEx.size() / nEx,
                rows.length, totalMs
        };
    }

    private static double medianOrOne(List<Double> values) {
        if (values.isEmpty()) {
            return 1.0;
        }
        Collections.sort(values);
        return values.get(values.size() / 2);
    }

    private static double idealDcg(int k) {
        double sum = 0.0;
        for (int i = 1; i <= k; i++) {
            sum += 1.0 / (Math.log(i + 1.0) / Math.log(2.0));
        }
        return sum > 0.0 ? sum : 1.0;
    }

    private static Map<String, Object> buildMeta(RunConfig cfg, VariantTable catalog, List<PlayerSplit> splits) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("catalog_beatmaps", catalog.beatmapCount);
        meta.put("catalog_variants", catalog.rowCount);
        meta.put("players_evaluated", splits.size());
        meta.put("train_scores", splits.stream().mapToInt(s -> s.trainScores().size()).sum());
        meta.put("unseen_test_beatmaps", splits.stream().mapToInt(s -> s.testBeatmapIds().size()).sum());
        meta.put("min_top_scores", cfg.minTopScores());
        meta.put("train_fraction", cfg.trainFraction());
        meta.put("default_sr_std_multiplier", ScoringDefaults.DIFFICULTY_STAR_STD_MULTIPLIER);
        meta.put("default_weights", ScoringDefaults.RECOMMENDATION_WEIGHTS);
        return meta;
    }

    private static List<Map<String, Object>> summarizeBatch(
            List<EvalSpec> specs, Map<String, List<double[]>> bySpec, boolean includePerPlayer
    ) {
        List<Map<String, Object>> rows = new ArrayList<>(specs.size());
        for (EvalSpec spec : specs) {
            List<double[]> list = bySpec.get(spec.name());
            Map<String, Object> row = baseSummaryRow(spec.name(), list);
            row.put("weights", spec.weights());
            if (includePerPlayer) {
                row.put("per_player_ndcg100", list.stream().map(v -> v[Metric.NDCG100.ordinal()]).toList());
                row.put("per_player_ex_ndcg100", list.stream().map(v -> v[Metric.EX_NDCG100.ordinal()]).toList());
            }
            rows.add(row);
        }
        return rows;
    }

    private static Map<String, Object> baseSummaryRow(String name, List<double[]> list) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        for (Metric metric : Metric.values()) {
            if (metric.jsonKey != null) {
                row.put(metric.jsonKey, avgMetric(list, metric));
            }
        }
        return row;
    }

    private static List<Map<String, Object>> buildPairedTests(
            Map<String, List<double[]>> protoA, Map<String, List<double[]>> protoB, Map<String, List<double[]>> srSweep
    ) {
        return List.of(
                pairedTest(SCOPE_PROTOCOL_A, NAME_DEFAULT, protoA.get(NAME_DEFAULT), NAME_LEGACY, protoA.get(NAME_LEGACY)),
                pairedTest(SCOPE_PROTOCOL_A, NAME_DEFAULT, protoA.get(NAME_DEFAULT), NAME_NO_CLF, protoA.get(NAME_NO_CLF)),
                pairedTest(SCOPE_PROTOCOL_A, NAME_LEGACY, protoA.get(NAME_LEGACY), NAME_NO_CLF, protoA.get(NAME_NO_CLF)),
                pairedTest(SCOPE_PROTOCOL_A, NAME_DEFAULT, protoA.get(NAME_DEFAULT), NAME_DIFF_ONLY, protoA.get(NAME_DIFF_ONLY)),
                pairedTest(SCOPE_PROTOCOL_A, NAME_DEFAULT, protoA.get(NAME_DEFAULT), NAME_CONTENT_ONLY, protoA.get(NAME_CONTENT_ONLY)),
                pairedTest(SCOPE_PROTOCOL_B, NAME_DEFAULT, protoB.get(NAME_DEFAULT), NAME_LEGACY, protoB.get(NAME_LEGACY)),
                pairedTest(SCOPE_PROTOCOL_B, NAME_DEFAULT, protoB.get(NAME_DEFAULT), NAME_NO_CLF, protoB.get(NAME_NO_CLF)),
                pairedTest(SCOPE_SR_SWEEP, "1.50 * std", srSweep.get("1.50 * std"), SR_DEFAULT_LABEL, srSweep.get(SR_DEFAULT_LABEL)),
                pairedTest(SCOPE_SR_SWEEP, SR_UNBOUNDED_LABEL, srSweep.get(SR_UNBOUNDED_LABEL), SR_DEFAULT_LABEL, srSweep.get(SR_DEFAULT_LABEL))
        );
    }

    private static Map<String, Object> pairedTest(
            String scope, String aName, List<double[]> a, String bName, List<double[]> b
    ) {
        int n = a.size();
        int[] ndcgWl = new int[2];
        int[] exWl = new int[2];
        double dN = 0.0;
        double dEx = 0.0;
        for (int i = 0; i < n; i++) {
            double x = a.get(i)[Metric.NDCG100.ordinal()] - b.get(i)[Metric.NDCG100.ordinal()];
            double y = a.get(i)[Metric.EX_NDCG100.ordinal()] - b.get(i)[Metric.EX_NDCG100.ordinal()];
            dN += x;
            dEx += y;
            tallySign(x, ndcgWl);
            tallySign(y, exWl);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("scope", scope);
        row.put("model_a", aName);
        row.put("model_b", bName);
        row.put("n", n);
        row.put("delta_ndcg100", n > 0 ? dN / n : 0.0);
        row.put("ndcg100_wins", ndcgWl[0]);
        row.put("ndcg100_losses", ndcgWl[1]);
        row.put("ndcg100_p", twoSidedSignPValue(ndcgWl[0], ndcgWl[1]));
        row.put("delta_ex_ndcg100", n > 0 ? dEx / n : 0.0);
        row.put("ex_ndcg100_wins", exWl[0]);
        row.put("ex_ndcg100_losses", exWl[1]);
        row.put("ex_ndcg100_p", twoSidedSignPValue(exWl[0], exWl[1]));
        return row;
    }

    private static void tallySign(double delta, int[] wl) {
        if (delta > 1e-12) {
            wl[0]++;
        } else if (delta < -1e-12) {
            wl[1]++;
        }
    }

    static double twoSidedSignPValue(int wins, int losses) {
        int n = wins + losses;
        if (n == 0) {
            return 1.0;
        }
        int k = Math.min(wins, losses);
        double log2 = Math.log(2.0);
        double p = 0.0;
        for (int i = 0; i <= k; i++) {
            p += Math.exp(logFactorial(n) - logFactorial(i) - logFactorial(n - i) - n * log2);
        }
        return Math.min(1.0, 2.0 * p);
    }

    private static double logFactorial(int n) {
        double s = 0.0;
        for (int i = 2; i <= n; i++) {
            s += Math.log(i);
        }
        return s;
    }

    private static double avgMetric(List<double[]> list, Metric metric) {
        return list.stream().mapToDouble(v -> v[metric.ordinal()]).average().orElse(0.0);
    }

    private static double p95Metric(List<double[]> list, Metric metric) {
        if (list.isEmpty()) {
            return 0.0;
        }
        double[] sorted = list.stream().mapToDouble(v -> v[metric.ordinal()]).sorted().toArray();
        return sorted[Math.min(sorted.length - 1, (int) Math.floor(0.95 * sorted.length))];
    }

    private static Instant parseInstant(String raw) {
        try {
            return Instant.parse(raw);
        } catch (Exception _) {
            return OffsetDateTime.parse(raw).toInstant();
        }
    }

    private static String canonicalMods(String raw) {
        if (raw == null || raw.isBlank()) {
            return "NM";
        }
        String canonical = Mods.canonicalizeMods(raw);
        return (canonical == null || canonical.isBlank()) ? "NM" : canonical;
    }
}
