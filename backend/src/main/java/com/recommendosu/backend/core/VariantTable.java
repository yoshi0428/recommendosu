package com.recommendosu.backend.core;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structure-of-Arrays columnar store of {@code beatmap_variants}, {@code beatmaps}, and
 * {@code variant_predictions} loaded read-only from the immutable catalog database.
 *
 * <p>Backing arrays are effectively immutable after construction:
 * {@link #modCodes}/{@link #statusCodes} store unsigned byte indices (decode via {@link Byte#toUnsignedInt}),
 * {@link #maxCombo} uses {@link #NULL_INT}, {@code float[]} columns use {@link Float#NaN},
 * and {@link #nmRowByBeatmapCode} stores {@code -1} when a beatmap has no NM variant.
 */
public final class VariantTable {
    public static final int NULL_INT = Integer.MIN_VALUE;

    public final int rowCount;
    public final int beatmapCount;
    public final boolean loadedFromCache;

    // Per-variant primitive columns (length = rowCount)
    public final long[] variantIds;
    public final int[] beatmapCodes, beatmapsetCodes, maxCombo, objectCount;
    public final byte[] modCodes, statusCodes;
    public final short[] year;
    public final float[] hpDrain, circleSize, od, ar, starRating, bpm, lengthSeconds;
    public final float[] pp, ppAim, ppSpeed, ppAcc, ppFlashlight;

    // Dictionaries and per-beatmap metadata / NM predictions (length = beatmapCount)
    public final String[] beatmapIds, beatmapsetIds, modNames, statusNames;
    public final Map<String, Integer> beatmapCodeById;
    public final String[] titles, artists, creators, versions;
    public final double[][] nmPredictions;
    public final boolean[] hasNmPrediction, hasCompleteNmPrediction;
    public final int[] nmRowByBeatmapCode;

    private volatile BeatmapSearchIndex searchIndex;
    private volatile ContentSimilarity.ReferenceScaling referenceScaling;
    private volatile float[] standardizedNmFeatures;

    record VariantColumns(
            int rowCount, long[] variantIds, int[] beatmapCodes, int[] beatmapsetCodes,
            byte[] modCodes, byte[] statusCodes, short[] year,
            float[] hpDrain, float[] circleSize, float[] od, float[] ar, float[] starRating,
            int[] maxCombo, float[] bpm, float[] lengthSeconds, int[] objectCount,
            float[] pp, float[] ppAim, float[] ppSpeed, float[] ppAcc, float[] ppFlashlight
    ) {}

    record BeatmapDictionaries(
            String[] beatmapIds, String[] beatmapsetIds, String[] modNames, String[] statusNames,
            Map<String, Integer> beatmapCodeById,
            String[] titles, String[] artists, String[] creators, String[] versions
    ) {}

    record NmPredictionColumns(
            double[][] nmPredictions, boolean[] hasNmPrediction, boolean[] hasCompleteNmPrediction
    ) {}

    static VariantTable fromSqlite(VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds) {
        int[] nmRows = buildNmRowIndex(
                cols.rowCount(), dicts.beatmapIds().length, dicts.modNames(), cols.modCodes(), cols.beatmapCodes());
        return new VariantTable(false, cols, dicts, preds, nmRows, null, null);
    }

    static VariantTable fromCache(
            VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling) {
        return new VariantTable(true, cols, dicts, preds, nmRowByBeatmapCode, searchIndex, scaling);
    }

    private VariantTable(
            boolean loadedFromCache, VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling) {
        this.rowCount = cols.rowCount();
        this.beatmapCount = dicts.beatmapIds().length;
        this.loadedFromCache = loadedFromCache;

        this.variantIds = cols.variantIds();
        this.beatmapCodes = cols.beatmapCodes();
        this.beatmapsetCodes = cols.beatmapsetCodes();
        this.modCodes = cols.modCodes();
        this.statusCodes = cols.statusCodes();
        this.year = cols.year();
        this.hpDrain = cols.hpDrain();
        this.circleSize = cols.circleSize();
        this.od = cols.od();
        this.ar = cols.ar();
        this.starRating = cols.starRating();
        this.maxCombo = cols.maxCombo();
        this.bpm = cols.bpm();
        this.lengthSeconds = cols.lengthSeconds();
        this.objectCount = cols.objectCount();
        this.pp = cols.pp();
        this.ppAim = cols.ppAim();
        this.ppSpeed = cols.ppSpeed();
        this.ppAcc = cols.ppAcc();
        this.ppFlashlight = cols.ppFlashlight();

        this.beatmapIds = dicts.beatmapIds();
        this.beatmapsetIds = dicts.beatmapsetIds();
        this.modNames = dicts.modNames();
        this.statusNames = dicts.statusNames();
        this.beatmapCodeById = dicts.beatmapCodeById();
        this.titles = dicts.titles();
        this.artists = dicts.artists();
        this.creators = dicts.creators();
        this.versions = dicts.versions();

        this.nmPredictions = preds.nmPredictions();
        this.hasNmPrediction = preds.hasNmPrediction();
        this.hasCompleteNmPrediction = preds.hasCompleteNmPrediction();
        this.nmRowByBeatmapCode = nmRowByBeatmapCode;
        this.searchIndex = searchIndex;
        this.referenceScaling = scaling;
    }

    private static int[] buildNmRowIndex(
            int rowCount, int beatmapCount, String[] modNames, byte[] modCodes, int[] beatmapCodes) {
        int[] nmRows = new int[beatmapCount];
        Arrays.fill(nmRows, -1);
        int nmModCode = Arrays.asList(modNames).indexOf("NM");
        if (nmModCode >= 0) {
            byte nmByte = (byte) nmModCode;
            for (int row = 0; row < rowCount; row++) {
                if (modCodes[row] == nmByte) {
                    nmRows[beatmapCodes[row]] = row;
                }
            }
        }
        return nmRows;
    }

    public static Path cachePathFor(Path dbPath) {
        return VariantTableCache.cachePathFor(dbPath);
    }

    public static VariantTable loadCached(Path dbPath, boolean cacheEnabled) throws SQLException {
        if (cacheEnabled) {
            VariantTable cached = VariantTableCache.tryLoad(dbPath);
            if (cached != null) {
                return cached;
            }
        }
        VariantTable table = VariantTableLoader.loadFromSqlite(dbPath);
        table.searchIndex();
        table.referenceScaling();
        if (cacheEnabled) {
            table.saveCache(dbPath);
        }
        return table;
    }

    public static Path buildCache(Path dbPath) throws SQLException {
        VariantTable table = VariantTableLoader.loadFromSqlite(dbPath);
        table.searchIndex();
        table.referenceScaling();
        if (!table.saveCache(dbPath)) {
            throw new IllegalStateException("Failed to write catalog cache for " + dbPath);
        }
        return cachePathFor(dbPath);
    }

    public boolean saveCache(Path dbPath) {
        return VariantTableCache.save(this, dbPath);
    }

    public static VariantTable loadFromSqlite(Path dbPath) throws SQLException {
        return VariantTableLoader.loadFromSqlite(dbPath);
    }

    public static void main(String[] args) throws Exception {
        String dbArg = System.getenv("DB_PATH");
        if (dbArg == null || dbArg.isBlank()) {
            dbArg = "catalog/recommender.db";
        }
        for (int i = 0; i < args.length; i++) {
            if ("--db".equals(args[i]) && i + 1 < args.length) {
                dbArg = args[++i];
            } else if (!args[i].startsWith("-")) {
                dbArg = args[i];
            }
        }
        System.out.println("Cache built at " + buildCache(Path.of(dbArg)));
    }

    public BeatmapSearchIndex searchIndex() {
        BeatmapSearchIndex idx = searchIndex;
        if (idx == null) {
            synchronized (this) {
                if ((idx = searchIndex) == null) {
                    idx = searchIndex = new BeatmapSearchIndex(beatmapCount, titles, artists, creators, versions);
                }
            }
        }
        return idx;
    }

    public ContentSimilarity.ReferenceScaling referenceScaling() {
        ContentSimilarity.ReferenceScaling scaling = referenceScaling;
        if (scaling == null) {
            synchronized (this) {
                if ((scaling = referenceScaling) == null) {
                    scaling = referenceScaling = ContentSimilarity.computeReferenceScaling(this);
                }
            }
        }
        return scaling;
    }

    /** Cached row-major {@code float[beatmapCount * 10]} standardized NM features ({@code (x - mean) / std}). */
    public float[] standardizedNmFeatures() {
        float[] cached = standardizedNmFeatures;
        if (cached == null) {
            synchronized (this) {
                if ((cached = standardizedNmFeatures) == null) {
                    cached = standardizedNmFeatures = ContentSimilarity.computeStandardizedNmFeatures(this);
                }
            }
        }
        return cached;
    }

    public boolean hasBeatmap(String beatmapId) {
        return beatmapCodeById.containsKey(beatmapId);
    }

    public VariantIdentity findVariant(long variantId) {
        // Catalogs loaded in rowid order normally have monotonic variantIds; fall back to linear scan if unsorted.
        int idx = Arrays.binarySearch(variantIds, variantId);
        if (idx >= 0) {
            return identityAt(idx);
        }
        for (int row = 0; row < rowCount; row++) {
            if (variantIds[row] == variantId) {
                return identityAt(row);
            }
        }
        return null;
    }

    private VariantIdentity identityAt(int row) {
        return new VariantIdentity(beatmapIds[beatmapCodes[row]], modNames[Byte.toUnsignedInt(modCodes[row])]);
    }

    public record VariantIdentity(String beatmapId, String mods) {}

    public BotClassifyResponse classifyBeatmap(String beatmapId) {
        Integer code = beatmapCodeById.get(beatmapId);
        if (code == null || nmRowByBeatmapCode[code] < 0) {
            return null;
        }
        if (!hasCompleteNmPrediction[code]) {
            throw new NoPredictionException("The classifier has no prediction for this beatmap.");
        }
        int nmRow = nmRowByBeatmapCode[code];
        Map<String, Double> predictions = new LinkedHashMap<>();
        for (int i = 0; i < Mods.NM_LABELS.size(); i++) {
            predictions.put(Mods.NM_LABELS.get(i), nmPredictions[code][i]);
        }
        String setId = beatmapsetIds[beatmapsetCodes[nmRow]];
        return new BotClassifyResponse(
                beatmapId, setId.isEmpty() ? null : setId,
                nonNull(titles[code]), nonNull(artists[code]), nonNull(creators[code]), nonNull(versions[code]),
                statusNames[Byte.toUnsignedInt(statusCodes[nmRow])], starRating[nmRow], predictions
        );
    }

    public static final class NoPredictionException extends RuntimeException {
        public NoPredictionException(String message) {
            super(message);
        }
    }

    public double featureAsDouble(int row, String feature) {
        return switch (feature) {
            case "star_rating" -> starRating[row];
            case "bpm" -> bpm[row];
            case "length_seconds" -> lengthSeconds[row];
            case "object_count" -> objectCount[row];
            case "ar" -> ar[row];
            case "od" -> od[row];
            case "circle_size" -> circleSize[row];
            case "hp_drain" -> hpDrain[row];
            case "max_combo" -> maxCombo[row] == NULL_INT ? Double.NaN : maxCombo[row];
            case "year" -> year[row];
            case "pp" -> pp[row];
            case "pp_aim" -> ppAim[row];
            case "pp_speed" -> ppSpeed[row];
            case "pp_acc" -> ppAcc[row];
            case "pp_flashlight" -> ppFlashlight[row];
            default -> Double.NaN;
        };
    }

    public Recommendation materialize(
            int row, double contentSim, double modPref, double diffScore, double classScore, double finalScore) {
        int bmCode = beatmapCodes[row];
        return new Recommendation(
                beatmapIds[bmCode], beatmapsetIds[beatmapsetCodes[row]], variantIds[row],
                nonNull(titles[bmCode]), nonNull(artists[bmCode]), nonNull(creators[bmCode]), nonNull(versions[bmCode]),
                statusNames[Byte.toUnsignedInt(statusCodes[row])], modNames[Byte.toUnsignedInt(modCodes[row])],
                hpDrain[row], circleSize[row], od[row], ar[row], starRating[row],
                maxCombo[row] == NULL_INT ? null : maxCombo[row], nullableDouble(bpm[row]),
                /* minBpm */ null, /* maxBpm */ null, lengthSeconds[row], objectCount[row],
                nullableDouble(pp[row]), nullableDouble(ppAim[row]), nullableDouble(ppSpeed[row]),
                nullableDouble(ppAcc[row]), nullableDouble(ppFlashlight[row]),
                contentSim, modPref, diffScore, classScore, finalScore
        );
    }

    public record VariantRows(
            VariantTable table, int[] rows,
            float[] contentScores, float[] modScores, float[] difficultyScores,
            float[] classifierScores, float[] finalScores
    ) {
        public static VariantRows empty(VariantTable table) {
            return new VariantRows(
                    table, new int[0], new float[0], new float[0], new float[0], new float[0], new float[0]);
        }

        public int size() {
            return rows.length;
        }

        public List<Recommendation> slice(int offset, int limit) {
            if (offset >= rows.length || limit <= 0) {
                return List.of();
            }
            int end = Math.min(rows.length, offset + limit);
            List<Recommendation> out = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                out.add(table.materialize(
                        rows[i], contentScores[i], modScores[i], difficultyScores[i], classifierScores[i], finalScores[i]));
            }
            return out;
        }

        public VariantRows select(int[] positions) {
            int count = positions.length;
            int[] selRows = new int[count];
            float[] selContent = new float[count], selMod = new float[count], selDiff = new float[count];
            float[] selClass = new float[count], selFinal = new float[count];
            for (int i = 0; i < count; i++) {
                int pos = positions[i];
                selRows[i] = rows[pos];
                selContent[i] = contentScores[pos];
                selMod[i] = modScores[pos];
                selDiff[i] = difficultyScores[pos];
                selClass[i] = classifierScores[pos];
                selFinal[i] = finalScores[pos];
            }
            return new VariantRows(table, selRows, selContent, selMod, selDiff, selClass, selFinal);
        }
    }

    private static Double nullableDouble(float value) {
        return Float.isNaN(value) ? null : (double) value;
    }

    static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
