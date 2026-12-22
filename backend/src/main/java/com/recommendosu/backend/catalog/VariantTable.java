package com.recommendosu.backend.catalog;

import com.recommendosu.backend.recommend.ContentSimilarity;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.NonNull;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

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
    private static final Logger log = LoggerFactory.getLogger(VariantTable.class);

    /** Sentinel encoding SQL {@code NULL} in primitive {@code int[]} columns such as {@link #maxCombo}. */
    public static final int NULL_INT = Integer.MIN_VALUE;

    public final int rowCount;
    public final int beatmapCount;
    public final boolean loadedFromCache;

    // Per-variant primitive columns (length = rowCount)
    public final long[] variantIds;
    public final int[] beatmapCodes;
    public final int[] beatmapsetCodes;
    public final int[] maxCombo;
    public final int[] objectCount;
    public final byte[] modCodes;
    public final byte[] statusCodes;
    public final short[] year;
    public final float[] hpDrain;
    public final float[] circleSize;
    public final float[] od;
    public final float[] ar;
    public final float[] starRating;
    public final float[] bpm;
    public final float[] lengthSeconds;
    public final float[] pp;
    public final float[] ppAim;
    public final float[] ppSpeed;
    public final float[] ppAcc;
    public final float[] ppFlashlight;

    // Dictionaries and per-beatmap metadata / NM predictions (length = beatmapCount)
    public final String[] beatmapIds;
    public final String[] beatmapsetIds;
    public final String[] modNames;
    public final String[] statusNames;
    public final Map<String, Integer> beatmapCodeById;
    public final String[] titles;
    public final String[] artists;
    public final String[] creators;
    public final String[] versions;
    public final double[][] nmPredictions;
    public final boolean[] hasNmPrediction;
    public final boolean[] hasCompleteNmPrediction;
    public final int[] nmRowByBeatmapCode;

    private final AtomicReference<BeatmapSearchIndex> searchIndex;
    private final AtomicReference<ContentSimilarity.ReferenceScaling> referenceScaling;
    private final AtomicReference<float[]> standardizedNmFeatures = new AtomicReference<>();

    static final class VariantColumns {
        final int rowCount;
        final long[] variantIds;
        final int[] beatmapCodes;
        final int[] beatmapsetCodes;
        final byte[] modCodes;
        final byte[] statusCodes;
        final short[] year;
        final float[] hpDrain;
        final float[] circleSize;
        final float[] od;
        final float[] ar;
        final float[] starRating;
        final int[] maxCombo;
        final float[] bpm;
        final float[] lengthSeconds;
        final int[] objectCount;
        final float[] pp;
        final float[] ppAim;
        final float[] ppSpeed;
        final float[] ppAcc;
        final float[] ppFlashlight;

        private VariantColumns(Builder b) {
            this.rowCount = b.rowCount;
            this.variantIds = b.variantIds;
            this.beatmapCodes = b.beatmapCodes;
            this.beatmapsetCodes = b.beatmapsetCodes;
            this.modCodes = b.modCodes;
            this.statusCodes = b.statusCodes;
            this.year = b.year;
            this.hpDrain = b.hpDrain;
            this.circleSize = b.circleSize;
            this.od = b.od;
            this.ar = b.ar;
            this.starRating = b.starRating;
            this.maxCombo = b.maxCombo;
            this.bpm = b.bpm;
            this.lengthSeconds = b.lengthSeconds;
            this.objectCount = b.objectCount;
            this.pp = b.pp;
            this.ppAim = b.ppAim;
            this.ppSpeed = b.ppSpeed;
            this.ppAcc = b.ppAcc;
            this.ppFlashlight = b.ppFlashlight;
        }

        static Builder builder(int rowCount) {
            return new Builder(rowCount);
        }

        static final class Builder {
            private final int rowCount;
            private long[] variantIds;
            private int[] beatmapCodes;
            private int[] beatmapsetCodes;
            private byte[] modCodes;
            private byte[] statusCodes;
            private short[] year;
            private float[] hpDrain;
            private float[] circleSize;
            private float[] od;
            private float[] ar;
            private float[] starRating;
            private int[] maxCombo;
            private float[] bpm;
            private float[] lengthSeconds;
            private int[] objectCount;
            private float[] pp;
            private float[] ppAim;
            private float[] ppSpeed;
            private float[] ppAcc;
            private float[] ppFlashlight;

            private Builder(int rowCount) {
                this.rowCount = rowCount;
            }

            Builder ids(long[] variantIds, int[] beatmapCodes, int[] beatmapsetCodes, byte[] modCodes, byte[] statusCodes, short[] year) {
                this.variantIds = variantIds;
                this.beatmapCodes = beatmapCodes;
                this.beatmapsetCodes = beatmapsetCodes;
                this.modCodes = modCodes;
                this.statusCodes = statusCodes;
                this.year = year;
                return this;
            }

            Builder difficulty(float[] hpDrain, float[] circleSize, float[] od, float[] ar, float[] starRating) {
                this.hpDrain = hpDrain;
                this.circleSize = circleSize;
                this.od = od;
                this.ar = ar;
                this.starRating = starRating;
                return this;
            }

            Builder rhythm(int[] maxCombo, float[] bpm, float[] lengthSeconds, int[] objectCount) {
                this.maxCombo = maxCombo;
                this.bpm = bpm;
                this.lengthSeconds = lengthSeconds;
                this.objectCount = objectCount;
                return this;
            }

            Builder pp(float[] pp, float[] ppAim, float[] ppSpeed, float[] ppAcc, float[] ppFlashlight) {
                this.pp = pp;
                this.ppAim = ppAim;
                this.ppSpeed = ppSpeed;
                this.ppAcc = ppAcc;
                this.ppFlashlight = ppFlashlight;
                return this;
            }

            VariantColumns build() {
                return new VariantColumns(this);
            }
        }
    }

    static final class BeatmapDictionaries {
        final String[] beatmapIds;
        final String[] beatmapsetIds;
        final String[] modNames;
        final String[] statusNames;
        final Map<String, Integer> beatmapCodeById;
        final String[] titles;
        final String[] artists;
        final String[] creators;
        final String[] versions;

        private BeatmapDictionaries(Builder b) {
            this.beatmapIds = b.beatmapIds;
            this.beatmapsetIds = b.beatmapsetIds;
            this.modNames = b.modNames;
            this.statusNames = b.statusNames;
            this.beatmapCodeById = b.beatmapCodeById;
            this.titles = b.titles;
            this.artists = b.artists;
            this.creators = b.creators;
            this.versions = b.versions;
        }

        static Builder builder() {
            return new Builder();
        }

        static final class Builder {
            private String[] beatmapIds;
            private String[] beatmapsetIds;
            private String[] modNames;
            private String[] statusNames;
            private Map<String, Integer> beatmapCodeById;
            private String[] titles;
            private String[] artists;
            private String[] creators;
            private String[] versions;

            Builder codes(String[] beatmapIds, String[] beatmapsetIds, String[] modNames, String[] statusNames, Map<String, Integer> beatmapCodeById) {
                this.beatmapIds = beatmapIds;
                this.beatmapsetIds = beatmapsetIds;
                this.modNames = modNames;
                this.statusNames = statusNames;
                this.beatmapCodeById = beatmapCodeById;
                return this;
            }

            Builder metadata(String[] titles, String[] artists, String[] creators, String[] versions) {
                this.titles = titles;
                this.artists = artists;
                this.creators = creators;
                this.versions = versions;
                return this;
            }

            BeatmapDictionaries build() {
                return new BeatmapDictionaries(this);
            }
        }
    }

    static final class NmPredictionColumns {
        final double[][] nmPredictions;
        final boolean[] hasNmPrediction;
        final boolean[] hasCompleteNmPrediction;

        NmPredictionColumns(
                double[][] nmPredictions, boolean[] hasNmPrediction, boolean[] hasCompleteNmPrediction
        ) {
            this.nmPredictions = nmPredictions;
            this.hasNmPrediction = hasNmPrediction;
            this.hasCompleteNmPrediction = hasCompleteNmPrediction;
        }
    }

    static VariantTable fromSqlite(VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds) {
        int[] nmRows = buildNmRowIndex(
                cols.rowCount, dicts.beatmapIds.length, dicts.modNames, cols.modCodes, cols.beatmapCodes);
        return new VariantTable(false, cols, dicts, preds, nmRows, null, null);
    }

    static VariantTable fromCache(
            VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
    ) {
        return new VariantTable(true, cols, dicts, preds, nmRowByBeatmapCode, searchIndex, scaling);
    }

    private VariantTable(
            boolean loadedFromCache, VariantColumns cols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
    ) {
        this.rowCount = cols.rowCount;
        this.beatmapCount = dicts.beatmapIds.length;
        this.loadedFromCache = loadedFromCache;

        this.variantIds = cols.variantIds;
        this.beatmapCodes = cols.beatmapCodes;
        this.beatmapsetCodes = cols.beatmapsetCodes;
        this.modCodes = cols.modCodes;
        this.statusCodes = cols.statusCodes;
        this.year = cols.year;
        this.hpDrain = cols.hpDrain;
        this.circleSize = cols.circleSize;
        this.od = cols.od;
        this.ar = cols.ar;
        this.starRating = cols.starRating;
        this.maxCombo = cols.maxCombo;
        this.bpm = cols.bpm;
        this.lengthSeconds = cols.lengthSeconds;
        this.objectCount = cols.objectCount;
        this.pp = cols.pp;
        this.ppAim = cols.ppAim;
        this.ppSpeed = cols.ppSpeed;
        this.ppAcc = cols.ppAcc;
        this.ppFlashlight = cols.ppFlashlight;

        this.beatmapIds = dicts.beatmapIds;
        this.beatmapsetIds = dicts.beatmapsetIds;
        this.modNames = dicts.modNames;
        this.statusNames = dicts.statusNames;
        this.beatmapCodeById = dicts.beatmapCodeById;
        this.titles = dicts.titles;
        this.artists = dicts.artists;
        this.creators = dicts.creators;
        this.versions = dicts.versions;

        this.nmPredictions = preds.nmPredictions;
        this.hasNmPrediction = preds.hasNmPrediction;
        this.hasCompleteNmPrediction = preds.hasCompleteNmPrediction;
        this.nmRowByBeatmapCode = nmRowByBeatmapCode;
        this.searchIndex = new AtomicReference<>(searchIndex);
        this.referenceScaling = new AtomicReference<>(scaling);
    }

    private static int[] buildNmRowIndex(int rowCount, int beatmapCount, String[] modNames, byte[] modCodes, int[] beatmapCodes) {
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

    /**
     * Resolves the sidecar binary cache path ({@code <db>.jcache}) corresponding to a SQLite catalog file.
     *
     * @param dbPath path to {@code recommender.db}
     * @return sibling {@code .jcache} path
     */
    public static Path cachePathFor(Path dbPath) {
        return VariantTableCache.cachePathFor(dbPath);
    }

    /**
     * Loads the catalog from {@code <db>.jcache} when {@code cacheEnabled} is {@code true} and the cache
     * fingerprint matches {@code dbPath}; otherwise scans SQLite, builds the search index and reference scaling,
     * and atomically saves the sidecar cache.
     *
     * @param dbPath path to the read-only SQLite catalog
     * @param cacheEnabled whether to read and write the {@code .jcache} sidecar
     * @return loaded {@link VariantTable}
     * @throws SQLException if SQLite loading fails
     */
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

    /**
     * Cold-loads {@code dbPath} from SQLite, computes derived indexes, and writes {@code <db>.jcache}.
     *
     * @param dbPath path to the SQLite catalog
     * @return path of the written {@code .jcache} file
     * @throws SQLException if SQLite loading fails
     * @throws IllegalStateException if writing the sidecar cache fails
     */
    public static Path buildCache(Path dbPath) throws SQLException {
        VariantTable table = VariantTableLoader.loadFromSqlite(dbPath);
        table.searchIndex();
        table.referenceScaling();
        if (!table.saveCache(dbPath)) {
            throw new IllegalStateException("Failed to write catalog cache for " + dbPath);
        }
        return cachePathFor(dbPath);
    }

    /**
     * Atomically writes this table, its search index, and its reference scaling to {@code <db>.jcache}.
     *
     * @param dbPath path to the backing SQLite catalog used for fingerprinting and cache placement
     * @return {@code true} if the cache file was written successfully
     */
    public boolean saveCache(Path dbPath) {
        return VariantTableCache.save(this, dbPath);
    }

    /**
     * Loads the catalog directly from SQLite without reading or writing {@code .jcache}.
     *
     * @param dbPath path to the read-only SQLite catalog
     * @return loaded {@link VariantTable}
     * @throws SQLException if SQLite queries fail
     */
    public static VariantTable loadFromSqlite(Path dbPath) throws SQLException {
        return VariantTableLoader.loadFromSqlite(dbPath);
    }

    /**
     * Offline CLI entrypoint that pre-builds {@code <db>.jcache} for a catalog SQLite file.
     *
     * @param args optional {@code --db <path>} or positional catalog path (defaults to {@code DB_PATH} env var or {@code catalog/recommender.db})
     * @throws Exception if SQLite loading or cache writing fails
     */
    public static void main(String[] args) throws Exception {
        String dbArg = System.getenv("DB_PATH");
        if (dbArg == null || dbArg.isBlank()) {
            dbArg = "catalog/recommender.db";
        }
        int i = 0;
        while (i < args.length) {
            if ("--db".equals(args[i]) && i + 1 < args.length) {
                dbArg = args[i + 1];
                i += 2;
            } else {
                if (!args[i].startsWith("-")) {
                    dbArg = args[i];
                }
                i++;
            }
        }
        log.info("Cache built at {}", buildCache(Path.of(dbArg)));
    }

    /**
     * Returns the fuzzy metadata search index, lazily building it once under double-checked locking if not preloaded.
     *
     * @return {@link BeatmapSearchIndex} for this catalog
     */
    public BeatmapSearchIndex searchIndex() {
        BeatmapSearchIndex idx = searchIndex.get();
        if (idx == null) {
            synchronized (this) {
                idx = searchIndex.get();
                if (idx == null) {
                    idx = new BeatmapSearchIndex(beatmapCount, titles, artists, creators, versions);
                    searchIndex.set(idx);
                }
            }
        }
        return idx;
    }

    /**
     * Returns the winsorized NM feature scaling parameters, lazily computing them once if not preloaded.
     *
     * @return {@link ContentSimilarity.ReferenceScaling} for this catalog
     */
    public ContentSimilarity.ReferenceScaling referenceScaling() {
        ContentSimilarity.ReferenceScaling scaling = referenceScaling.get();
        if (scaling == null) {
            synchronized (this) {
                scaling = referenceScaling.get();
                if (scaling == null) {
                    scaling = ContentSimilarity.computeReferenceScaling(this);
                    referenceScaling.set(scaling);
                }
            }
        }
        return scaling;
    }

    /**
     * Returns the lazily cached row-major {@code float[beatmapCount * 10]} standardized NM feature matrix
     * ({@code (x - mean) / std}).
     *
     * @return flat {@code float[]} feature matrix indexed by {@code bmCode * 10 + featureIdx}
     */
    public float[] standardizedNmFeatures() {
        float[] cached = standardizedNmFeatures.get();
        if (cached == null) {
            synchronized (this) {
                cached = standardizedNmFeatures.get();
                if (cached == null) {
                    cached = ContentSimilarity.computeStandardizedNmFeatures(this);
                    standardizedNmFeatures.set(cached);
                }
            }
        }
        return cached;
    }

    /**
     * Checks whether {@code beatmapId} exists in this catalog.
     *
     * @param beatmapId numeric osu! beatmap ID string
     * @return {@code true} if the beatmap is present
     */
    public boolean hasBeatmap(String beatmapId) {
        return beatmapCodeById.containsKey(beatmapId);
    }

    /**
     * Looks up a variant's {@code (beatmapId, mods)} identity by {@code variantId}.
     *
     * @param variantId catalog variant ID
     * @return {@link VariantIdentity}, or {@code null} if not present
     */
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

    /**
     * Resolved beatmap ID and canonical mod combination for a catalog variant row.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @param mods canonical mod combination
     */
    public record VariantIdentity(String beatmapId, String mods) {}

    /**
     * Builds the {@link BotClassifyResponse} for a beatmap's NoMod variant and precomputed NM1-NM5 probabilities.
     *
     * @param beatmapId numeric osu! beatmap ID
     * @return classification response, or {@code null} if the beatmap (or its NM variant) is not in the catalog
     * @throws NoPredictionException if the beatmap exists in the catalog but lacks complete NM1-NM5 probabilities
     */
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

    /** Raised by {@link #classifyBeatmap(String)} when a catalog beatmap has no complete NM1-NM5 prediction. */
    public static final class NoPredictionException extends RuntimeException {
        /**
         * Creates a missing-prediction exception.
         *
         * @param message user-facing explanation
         */
        public NoPredictionException(String message) {
            super(message);
        }
    }

    /**
     * Reads a named numeric catalog column for a single variant row as a {@code double}.
     *
     * @param row variant row index in {@code [0, rowCount)}
     * @param feature column name (e.g. {@code star_rating}, {@code bpm}, {@code pp})
     * @return feature value, or {@link Double#NaN} when null or unrecognized
     */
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

    /**
     * Materializes a single catalog row and its computed score components into a JSON-ready {@link Recommendation} DTO.
     *
     * @param row variant row index in {@code [0, rowCount)}
     * @param contentSim content similarity score
     * @param modPref mod affinity score
     * @param diffScore difficulty profile match score
     * @param classScore NM1-NM5 classifier alignment score
     * @param finalScore weighted composite ranking score
     * @return materialized {@link Recommendation}
     */
    public Recommendation materialize(int row, double contentSim, double modPref, double diffScore, double classScore, double finalScore) {
        return materialize(row, contentSim, modPref, diffScore, classScore, finalScore, null);
    }

    /**
     * Materializes a single catalog row, its computed score components, and optional matched-play attribution
     * into a JSON-ready {@link Recommendation} DTO.
     *
     * @param row variant row index in {@code [0, rowCount)}
     * @param contentSim content similarity score
     * @param modPref mod affinity score
     * @param diffScore difficulty profile match score
     * @param classScore NM1-NM5 classifier alignment score
     * @param finalScore weighted composite ranking score
     * @param match optional winning seed play that yielded {@code contentSim}
     * @return materialized {@link Recommendation}
     */
    public Recommendation materialize(
            int row, double contentSim, double modPref, double diffScore, double classScore, double finalScore,
            ContentSimilarity.MatchedPlay match
    ) {
        int bmCode = beatmapCodes[row];
        Integer matchedBeatmapId = match != null ? parseNullableInt(match.beatmapId()) : null;
        return new Recommendation(
                beatmapIds[bmCode], beatmapsetIds[beatmapsetCodes[row]], variantIds[row],
                nonNull(titles[bmCode]), nonNull(artists[bmCode]), nonNull(creators[bmCode]), nonNull(versions[bmCode]),
                statusNames[Byte.toUnsignedInt(statusCodes[row])], modNames[Byte.toUnsignedInt(modCodes[row])],
                hpDrain[row], circleSize[row], od[row], ar[row], starRating[row],
                maxCombo[row] == NULL_INT ? null : maxCombo[row], nullableDouble(bpm[row]),
                /* minBpm */ null, /* maxBpm */ null, lengthSeconds[row], objectCount[row],
                nullableDouble(pp[row]), nullableDouble(ppAim[row]), nullableDouble(ppSpeed[row]),
                nullableDouble(ppAcc[row]), nullableDouble(ppFlashlight[row]),
                contentSim, modPref, diffScore, classScore, finalScore,
                matchedBeatmapId,
                match != null ? match.scoreId() : null,
                match != null ? nonNull(match.title()) : null,
                match != null ? nonNull(match.artist()) : null,
                match != null ? nonNull(match.difficultyName()) : null,
                match != null ? match.mods() : null,
                match != null ? contentSim : null,
                match != null ? match.source() : null
        );
    }

    private static Integer parseNullableInt(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException _) {
            return null;
        }
    }

    /**
     * Finds the catalog row index for {@code (beatmapCode, canonicalMods)}, falling back to the NM row if absent.
     */
    public int findVariantRow(int beatmapCode, String canonicalMods) {
        if (canonicalMods == null || canonicalMods.isEmpty() || "NM".equals(canonicalMods)) {
            return nmRowByBeatmapCode[beatmapCode];
        }
        int targetModCode = -1;
        for (int i = 0; i < modNames.length; i++) {
            if (canonicalMods.equals(modNames[i])) {
                targetModCode = i;
                break;
            }
        }
        if (targetModCode >= 0) {
            for (int r = 0; r < rowCount; r++) {
                if (beatmapCodes[r] == beatmapCode && Byte.toUnsignedInt(modCodes[r]) == targetModCode) {
                    return r;
                }
            }
        }
        return nmRowByBeatmapCode[beatmapCode];
    }

    /**
     * Compact primitive-array representation of ranked recommendations cached in {@code ResultCache}
     * so millions of cached results occupy ~24 bytes/row instead of allocating full {@link Recommendation} DTOs up front.
     *
     * @param table backing {@link VariantTable}
     * @param rows ordered variant row indices into {@code table}
     * @param contentScores content similarity per entry
     * @param modScores mod affinity per entry
     * @param difficultyScores difficulty profile score per entry
     * @param classifierScores classifier alignment score per entry
     * @param finalScores composite ranking score per entry
     * @param attribution optional per-beatmap winning seed play attribution shared across slices
     */
    public record VariantRows(
            VariantTable table, int[] rows,
            float[] contentScores, float[] modScores, float[] difficultyScores,
            float[] classifierScores, float[] finalScores,
            ContentSimilarity.SeedAttribution attribution
    ) {
        /** Backwards-compatible constructor without seed-play attribution. */
        public VariantRows(
                VariantTable table, int[] rows,
                float[] contentScores, float[] modScores, float[] difficultyScores,
                float[] classifierScores, float[] finalScores
        ) {
            this(table, rows, contentScores, modScores, difficultyScores, classifierScores, finalScores, null);
        }

        /**
         * Creates an empty {@link VariantRows} bound to {@code table}.
         *
         * @param table backing catalog table
         * @return empty row set
         */
        public static VariantRows empty(VariantTable table) {
            return new VariantRows(
                    table, new int[0], new float[0], new float[0], new float[0], new float[0], new float[0], null);
        }

        /** Returns a view of these ranked rows carrying {@code seedAttribution}. */
        public VariantRows withAttribution(ContentSimilarity.SeedAttribution seedAttribution) {
            return new VariantRows(
                    table, rows, contentScores, modScores, difficultyScores, classifierScores, finalScores, seedAttribution);
        }

        /** @return number of ranked rows in this result set */
        public int size() {
            return rows.length;
        }

        /**
         * Materializes {@link Recommendation} DTOs for the half-open slice {@code [offset, min(size, offset + limit))}.
         *
         * @param offset 0-based starting index
         * @param limit maximum number of rows to materialize
         * @return materialized page slice (empty if {@code offset >= size()} or {@code limit <= 0})
         */
        public List<Recommendation> slice(int offset, int limit) {
            if (offset >= rows.length || limit <= 0) {
                return List.of();
            }
            int end = Math.min(rows.length, offset + limit);
            List<Recommendation> out = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                int row = rows[i];
                ContentSimilarity.MatchedPlay match =
                        attribution != null ? attribution.forBeatmapCode(table.beatmapCodes[row]) : null;
                out.add(table.materialize(
                        row, contentScores[i], modScores[i], difficultyScores[i], classifierScores[i], finalScores[i], match));
            }
            return out;
        }

        /**
         * Gathers a subset of rows at the given indices into a new compact {@link VariantRows} (used by fuzzy search).
         *
         * @param positions 0-based indices into this row set
         * @return gathered subset preserving the order of {@code positions}
         */
        public VariantRows select(int[] positions) {
            int count = positions.length;
            int[] selRows = new int[count];
            float[] selContent = new float[count];
            float[] selMod = new float[count];
            float[] selDiff = new float[count];
            float[] selClass = new float[count];
            float[] selFinal = new float[count];
            for (int i = 0; i < count; i++) {
                int pos = positions[i];
                selRows[i] = rows[pos];
                selContent[i] = contentScores[pos];
                selMod[i] = modScores[pos];
                selDiff[i] = difficultyScores[pos];
                selClass[i] = classifierScores[pos];
                selFinal[i] = finalScores[pos];
            }
            return new VariantRows(table, selRows, selContent, selMod, selDiff, selClass, selFinal, attribution);
        }

        /**
         * Keeps only the first (highest-ranked) variant for each distinct beatmap code.
         */
        public VariantRows deduplicateByBeatmap() {
            if (rows.length <= 1) {
                return this;
            }
            boolean[] seen = new boolean[table.beatmapCount];
            int[] kept = new int[rows.length];
            int count = 0;
            for (int i = 0; i < rows.length; i++) {
                int bm = table.beatmapCodes[rows[i]];
                if (!seen[bm]) {
                    seen[bm] = true;
                    kept[count++] = i;
                }
            }
            return count == rows.length ? this : select(Arrays.copyOf(kept, count));
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof VariantRows(
                            var otherTable,
                            var otherRows,
                            var otherContent,
                            var otherMod,
                            var otherDiff,
                            var otherClass,
                            var otherFinal,
                            _)
                    && Objects.equals(table, otherTable)
                    && Arrays.equals(rows, otherRows)
                    && Arrays.equals(contentScores, otherContent)
                    && Arrays.equals(modScores, otherMod)
                    && Arrays.equals(difficultyScores, otherDiff)
                    && Arrays.equals(classifierScores, otherClass)
                    && Arrays.equals(finalScores, otherFinal);
        }

        @Override
        public int hashCode() {
            int result = Objects.hashCode(table);
            result = 31 * result + Arrays.hashCode(rows);
            result = 31 * result + Arrays.hashCode(contentScores);
            result = 31 * result + Arrays.hashCode(modScores);
            result = 31 * result + Arrays.hashCode(difficultyScores);
            result = 31 * result + Arrays.hashCode(classifierScores);
            result = 31 * result + Arrays.hashCode(finalScores);
            return result;
        }

        @Override
        @NonNull
        public String toString() {
            return "VariantRows[size=" + rows.length + ", rows=" + Arrays.toString(rows) + "]";
        }
    }

    private static Double nullableDouble(float value) {
        return Float.isNaN(value) ? null : (double) value;
    }

    public static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
