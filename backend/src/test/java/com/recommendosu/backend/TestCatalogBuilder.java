package com.recommendosu.backend;

import tools.jackson.databind.JsonNode;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.backend.osu.OsuApiClient;
import com.recommendosu.backend.osu.RateLimiter;
import com.recommendosu.backend.bot.DiscordLinkRepository;
import com.recommendosu.backend.feedback.FeedbackRepository;
import com.recommendosu.backend.player.PlayedBeatmapRepository;
import com.recommendosu.backend.player.ScoreRepository;
import com.recommendosu.backend.auth.SessionTokenRepository;
import com.recommendosu.backend.persistence.SqliteStore;
import com.recommendosu.shared.JsonSupport;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/** Shared test fixture builder providing an isolated catalog SQLite DB, {@code app.db}, and HTTP/API stubs. */
public final class TestCatalogBuilder implements AutoCloseable {
    public static final long PLAYER_ID = 100L;
    public static final List<String> DEFAULT_MODS = List.of("NM", "HD", "HR", "DT", "HDDT", "HDHR");

    private record ModEffect(double starMult, double clock, String kind) {}

    private static final Map<String, ModEffect> MOD_EFFECTS = Map.of(
            "NM", new ModEffect(1.00, 1.0, ""),
            "HD", new ModEffect(1.05, 1.0, ""),
            "HR", new ModEffect(1.10, 1.0, "hr"),
            "DT", new ModEffect(1.40, 1.5, "dt"),
            "HDDT", new ModEffect(1.45, 1.5, "dt"),
            "HDHR", new ModEffect(1.15, 1.0, "hr"),
            "EZ", new ModEffect(0.75, 1.0, "ez"),
            "HT", new ModEffect(0.80, 0.75, "ht"),
            "FL", new ModEffect(1.20, 1.0, "")
    );

    public final Path catalogPath;
    public final SqliteStore store;
    public final SessionTokenRepository sessionTokens;
    public final ScoreRepository scores;
    public final PlayedBeatmapRepository playedBeatmaps;
    public final FeedbackRepository feedback;
    public final DiscordLinkRepository discordLinks;
    private final Connection conn;
    private int scoreCounter = 0;

    public TestCatalogBuilder(Path dir) throws SQLException {
        this.catalogPath = dir.resolve("recommender.db");
        this.store = new SqliteStore(dir.resolve("app.db"));
        this.store.initialize();
        this.sessionTokens = new SessionTokenRepository(store);
        this.scores = new ScoreRepository(store);
        this.playedBeatmaps = new PlayedBeatmapRepository(store);
        this.feedback = new FeedbackRepository(store);
        this.discordLinks = new DiscordLinkRepository(store);
        this.conn = DriverManager.getConnection("jdbc:sqlite:" + catalogPath);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE beatmaps (beatmap_id TEXT PRIMARY KEY, beatmapset_id TEXT, title TEXT NOT NULL, artist TEXT NOT NULL, creator TEXT NOT NULL, version TEXT NOT NULL, last_updated_date INTEGER NOT NULL DEFAULT 0)");
            st.executeUpdate("CREATE TABLE beatmap_variants (variant_id INTEGER PRIMARY KEY AUTOINCREMENT, beatmap_id TEXT NOT NULL, beatmapset_id TEXT, mods TEXT NOT NULL, year INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL, star_rating REAL NOT NULL, max_combo INTEGER, bpm REAL, length_seconds REAL NOT NULL, object_count INTEGER NOT NULL, pp REAL, pp_aim REAL, pp_speed REAL, pp_acc REAL, pp_flashlight REAL, UNIQUE (beatmap_id, mods))");
            st.executeUpdate("CREATE TABLE variant_predictions (variant_id INTEGER PRIMARY KEY, nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL)");
        }
    }

    public void addBeatmap(int id, double stars, double bpm) throws SQLException {
        addBeatmap(String.valueOf(id), stars, bpm, 9.0, 8.0, 4.0, "ranked", 2020,
                DEFAULT_MODS, new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, null, 120.0);
    }

    public void addBeatmap(
            String beatmapId, double stars, Double bpm, double ar, double od, double cs,
            String status, int year, List<String> mods, double[] predictions, String title, double lengthSeconds
    ) throws SQLException {
        addBeatmap(beatmapId, stars, bpm, ar, od, cs, status, year, 0, mods, predictions, title, lengthSeconds);
    }

    public void addBeatmap(
            String beatmapId, double stars, Double bpm, double ar, double od, double cs,
            String status, int year, int lastUpdatedDate, List<String> mods, double[] predictions, String title, double lengthSeconds
    ) throws SQLException {
        String setId = "set" + beatmapId, mapTitle = title != null ? title : "Song " + beatmapId;
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO beatmaps VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            bind(ps, beatmapId, setId, mapTitle, "Artist", "Mapper", "Insane", lastUpdatedDate);
            ps.executeUpdate();
        }

        try (PreparedStatement insertVariant = conn.prepareStatement("""
                        INSERT INTO beatmap_variants (
                            beatmap_id, beatmapset_id, mods, year, status, hp_drain, circle_size, od, ar, star_rating,
                            max_combo, bpm, length_seconds, object_count, pp, pp_aim, pp_speed, pp_acc, pp_flashlight
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        Statement.RETURN_GENERATED_KEYS);
             PreparedStatement insertPrediction = conn.prepareStatement(
                        "INSERT INTO variant_predictions VALUES (?, ?, ?, ?, ?, ?)")) {
            for (String mod : mods) {
                ModEffect eff = MOD_EFFECTS.getOrDefault(mod, new ModEffect(1.0, 1.0, ""));
                double vAr = switch (eff.kind()) {
                    case "hr" -> Math.min(10.0, ar * 1.4);
                    case "dt" -> Math.min(11.0, ar + 1.3);
                    case "ez" -> ar * 0.5;
                    default -> ar;
                };
                double vOd = switch (eff.kind()) {
                    case "hr" -> Math.min(10.0, od * 1.4);
                    case "dt" -> Math.min(11.0, od + 1.5);
                    case "ez" -> od * 0.5;
                    default -> od;
                };
                double vStars = stars * eff.starMult();
                double vPp = 20.0 * vStars * vStars;
                Double vBpm = bpm == null ? null : bpm * eff.clock();

                long variantId;
                bind(insertVariant, beatmapId, setId, mod, year, status, 5.0, cs, vOd, vAr, vStars,
                        700, vBpm, lengthSeconds / eff.clock(), 500, vPp, vPp * 0.45, vPp * 0.35, vPp * 0.20, 0.0);
                insertVariant.executeUpdate();
                try (ResultSet keys = insertVariant.getGeneratedKeys()) {
                    keys.next();
                    variantId = keys.getLong(1);
                }
                if ("NM".equals(mod) && predictions != null) {
                    insertPrediction.setLong(1, variantId);
                    for (int i = 0; i < 5; i++) {
                        if (Double.isNaN(predictions[i])) insertPrediction.setNull(i + 2, Types.REAL);
                        else insertPrediction.setDouble(i + 2, predictions[i]);
                    }
                    insertPrediction.executeUpdate();
                }
            }
        }
    }

    public void addScore(long playerId, String beatmapId, String mods, String source, Double pp, String createdAt, String rank) {
        scores.upsertScores(List.of(new ScoreRepository.ScoreRecord(
                "score-" + (++scoreCounter), playerId, beatmapId, "ranked",
                1_000_000L, 700, 0.98, pp, rank, mods, createdAt, source)));
    }

    public void addScore(long playerId, int beatmapId, String mods, String source, Double pp) {
        addScore(playerId, String.valueOf(beatmapId), mods, source, pp, "2026-10-01T00:00:00Z", "S");
    }

    public VariantTable loadTable() throws SQLException {
        return VariantTable.loadFromSqlite(catalogPath);
    }

    public static TestCatalogBuilder createSeeded(Path dir) throws SQLException {
        TestCatalogBuilder db = new TestCatalogBuilder(dir);
        db.addBeatmap(1, 5.0, 180.0);
        db.addBeatmap(2, 4.0, 170.0);
        db.addBeatmap(3, 5.4, 200.0);
        db.addBeatmap(4, 2.0, 120.0);
        db.addScore(PLAYER_ID, 1, "", "top", 250.0);
        db.addScore(PLAYER_ID, 2, "HD,DT", "top", 300.0);
        db.addScore(PLAYER_ID, 3, "HD", "top,recent", 280.0);
        db.addScore(PLAYER_ID, 4, "", "recent", 30.0);

        db.addBeatmap("10", 5.1, 185.0, 9.0, 8.0, 4.0, "ranked", 2020, DEFAULT_MODS, new double[]{0.1, 0.1, 0.6, 0.1, 0.1}, "Candidate Ten", 120.0);
        db.addBeatmap("11", 5.3, 190.0, 9.0, 8.0, 4.0, "loved", 2020, DEFAULT_MODS, new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Loved Map", 120.0);
        db.addBeatmap("12", 4.8, 175.0, 9.0, 8.0, 4.0, "ranked", 2010, DEFAULT_MODS, new double[]{0.2, 0.2, 0.2, 0.2, 0.2}, "Classic 2010", 120.0);
        db.addBeatmap(13, 9.0, 300.0);
        db.addBeatmap(14, 1.5, 100.0);
        return db;
    }

    public static OsuApiClient fakeApi(boolean lowPriority, BiFunction<String, Map<String, String>, JsonNode> handler) {
        return new OsuApiClient("tok", lowPriority, new RateLimiter(10, 0.0, 0.0), OsuApiClient.API_BASE, _ -> {}) {
            @Override
            public JsonNode get(String endpoint, Map<String, String> params) {
                return handler.apply(endpoint, params);
            }
        };
    }

    public static JsonNode json(String raw) {
        return JsonSupport.MAPPER.readTree(raw);
    }

    public static Map<String, Double> seedSimilarityMap(
            VariantTable table, List<ScoreRepository.PlayerScore> playerScores, java.util.Set<String> playedBeatmapIds,
            com.recommendosu.backend.recommend.ContentSimilarity.SimilarityOptions options
    ) {
        double[] arr = com.recommendosu.backend.recommend.ContentSimilarity.buildSeedSimilarity(
                table, playerScores, playedBeatmapIds, options, null).similarities();
        Map<String, Double> out = new java.util.HashMap<>();
        for (int bm = 0; bm < arr.length; bm++) {
            if (!Double.isNaN(arr[bm])) {
                out.put(table.beatmapId(bm), arr[bm]);
            }
        }
        return out;
    }

    public static void respondJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object v = args[i];
            if (v == null) ps.setNull(i + 1, Types.REAL);
            else ps.setObject(i + 1, v);
        }
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }
}
