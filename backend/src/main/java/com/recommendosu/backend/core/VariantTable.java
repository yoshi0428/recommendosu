package com.recommendosu.backend.core;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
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
 * <p>Memory layout minimizes heap footprint on shared servers:
 * <ul>
 *   <li>Beatmap-invariant columns ({@link #beatmapsetCodes}, {@link #statusCodes}, {@link #year},
 *       {@link #maxCombo}, {@link #objectCount}) are stored once per beatmap ({@code beatmapCount}).</li>
 *   <li>Mod-scaled stats ({@code hpDrain}, {@code circleSize}, {@code od}, {@code ar}, {@code bpm},
 *       {@code lengthSeconds}) are derived on demand from per-beatmap NM base arrays via
 *       {@link ModStatFormulas} whenever the catalog matches osu!'s exact formulas (falling back
 *       per-column to full per-variant arrays if a custom/test catalog deviates).</li>
 *   <li>Cold per-variant pp breakdown columns ({@code ppAim}, {@code ppSpeed}, {@code ppAcc},
 *       {@code ppFlashlight}) stay off-heap in a read-only {@code mmap} slice of {@code .jcache}
 *       when caching is enabled, while NM values stay in tiny per-beatmap arrays for
 *       {@link ContentSimilarity}.</li>
 * </ul>
 */
public final class VariantTable {
    /** Sentinel encoding SQL {@code NULL} in primitive {@code int[]} columns such as {@link #maxCombo}. */
    public static final int NULL_INT = Integer.MIN_VALUE;
    static final int NM_COUNT = Mods.NM_LABELS.size();

    public final int rowCount;
    public final int beatmapCount;
    public final boolean loadedFromCache;

    // Per-variant hot columns (length = rowCount)
    final int[] variantIdsInt;
    final long[] variantIdsLong;
    public final int[] beatmapCodes;
    public final byte[] modCodes;
    public final float[] starRating, pp;

    // Per-beatmap invariant columns (length = beatmapCount)
    public final int[] beatmapsetCodes, maxCombo, objectCount;
    public final byte[] statusCodes;
    public final short[] year;
    public final int[] nmRowByBeatmapCode;
    final float[] nmPpAim, nmPpSpeed, nmPpAcc;

    // Mod-scaled stats: each stat uses either per-beatmap base* (derived) or per-variant explicit* (fallback).
    final byte[] modFlags;
    final int derivedStatMask;
    final float[] baseHpDrain, baseCircleSize, baseOd, baseAr, baseBpm, baseLengthSeconds;
    final float[] explicitHpDrain, explicitCircleSize, explicitOd, explicitAr, explicitBpm, explicitLengthSeconds;

    // Cold per-variant pp breakdown: backed by mmap'd .jcache slice when cached, or heap float[] otherwise.
    private volatile MemorySegment coldPpSeg;
    private volatile float[] heapPpAim, heapPpSpeed, heapPpAcc, heapPpFlashlight;

    // Dictionaries, metadata, and flattened NM1-NM5 predictions
    final BeatmapIdIndex beatmapIdIndex;
    public final String[] beatmapsetIds, modNames, statusNames;
    public final String[] titles, artists, creators, versions;
    public final float[] nmPredictions;
    public final boolean[] hasNmPrediction, hasCompleteNmPrediction;

    private volatile BeatmapSearchIndex searchIndex;
    private volatile ContentSimilarity.ReferenceScaling referenceScaling;
    private volatile float[] standardizedNmFeatures;

    record VariantColumns(
            int rowCount, int[] variantIdsInt, long[] variantIdsLong,
            int[] beatmapCodes, byte[] modCodes, float[] starRating, float[] pp,
            int derivedStatMask,
            float[] baseHpDrain, float[] baseCircleSize, float[] baseOd, float[] baseAr, float[] baseBpm, float[] baseLengthSeconds,
            float[] explicitHpDrain, float[] explicitCircleSize, float[] explicitOd, float[] explicitAr, float[] explicitBpm, float[] explicitLengthSeconds,
            MemorySegment coldPpSeg,
            float[] heapPpAim, float[] heapPpSpeed, float[] heapPpAcc, float[] heapPpFlashlight
    ) {}

    record BeatmapColumns(
            int[] beatmapsetCodes, byte[] statusCodes, short[] year, int[] maxCombo, int[] objectCount,
            int[] nmRowByBeatmapCode, float[] nmPpAim, float[] nmPpSpeed, float[] nmPpAcc
    ) {}

    record BeatmapDictionaries(
            BeatmapIdIndex beatmapIdIndex, String[] beatmapsetIds, String[] modNames, String[] statusNames,
            String[] titles, String[] artists, String[] creators, String[] versions
    ) {}

    record NmPredictionColumns(
            float[] nmPredictions, boolean[] hasNmPrediction, boolean[] hasCompleteNmPrediction
    ) {}

    static VariantTable fromSqlite(
            VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts, NmPredictionColumns preds
    ) {
        return new VariantTable(false, cols, bmCols, dicts, preds, null, null);
    }

    static VariantTable fromCache(
            VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
    ) {
        return new VariantTable(true, cols, bmCols, dicts, preds, searchIndex, scaling);
    }

    private VariantTable(
            boolean loadedFromCache, VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts,
            NmPredictionColumns preds, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
    ) {
        this.rowCount = cols.rowCount();
        this.beatmapCount = dicts.beatmapIdIndex().size();
        this.loadedFromCache = loadedFromCache;

        this.variantIdsInt = cols.variantIdsInt();
        this.variantIdsLong = cols.variantIdsLong();
        this.beatmapCodes = cols.beatmapCodes();
        this.modCodes = cols.modCodes();
        this.starRating = cols.starRating();
        this.pp = cols.pp();

        this.beatmapsetCodes = bmCols.beatmapsetCodes();
        this.statusCodes = bmCols.statusCodes();
        this.year = bmCols.year();
        this.maxCombo = bmCols.maxCombo();
        this.objectCount = bmCols.objectCount();
        this.nmRowByBeatmapCode = bmCols.nmRowByBeatmapCode();
        this.nmPpAim = bmCols.nmPpAim();
        this.nmPpSpeed = bmCols.nmPpSpeed();
        this.nmPpAcc = bmCols.nmPpAcc();

        this.modFlags = ModStatFormulas.buildModFlags(dicts.modNames());
        this.derivedStatMask = cols.derivedStatMask();
        this.baseHpDrain = cols.baseHpDrain();
        this.baseCircleSize = cols.baseCircleSize();
        this.baseOd = cols.baseOd();
        this.baseAr = cols.baseAr();
        this.baseBpm = cols.baseBpm();
        this.baseLengthSeconds = cols.baseLengthSeconds();
        this.explicitHpDrain = cols.explicitHpDrain();
        this.explicitCircleSize = cols.explicitCircleSize();
        this.explicitOd = cols.explicitOd();
        this.explicitAr = cols.explicitAr();
        this.explicitBpm = cols.explicitBpm();
        this.explicitLengthSeconds = cols.explicitLengthSeconds();

        this.coldPpSeg = cols.coldPpSeg();
        this.heapPpAim = cols.heapPpAim();
        this.heapPpSpeed = cols.heapPpSpeed();
        this.heapPpAcc = cols.heapPpAcc();
        this.heapPpFlashlight = cols.heapPpFlashlight();

        this.beatmapIdIndex = dicts.beatmapIdIndex();
        this.beatmapsetIds = dicts.beatmapsetIds();
        this.modNames = dicts.modNames();
        this.statusNames = dicts.statusNames();
        this.titles = dicts.titles();
        this.artists = dicts.artists();
        this.creators = dicts.creators();
        this.versions = dicts.versions();

        this.nmPredictions = preds.nmPredictions();
        this.hasNmPrediction = preds.hasNmPrediction();
        this.hasCompleteNmPrediction = preds.hasCompleteNmPrediction();
        this.searchIndex = searchIndex;
        this.referenceScaling = scaling;
    }

    /** Switches cold pp columns from heap arrays to a read-only mmap slice after saving {@code .jcache}. */
    void attachColdPpSegment(MemorySegment segment) {
        this.coldPpSeg = segment;
        this.heapPpAim = null;
        this.heapPpSpeed = null;
        this.heapPpAcc = null;
        this.heapPpFlashlight = null;
    }

    /** Copies one cold pp column into a newly allocated array (used only when writing {@code .jcache}). */
    float[] copyColdPpColumn(int columnIdx) {
        float[] heap = switch (columnIdx) {
            case 0 -> heapPpAim;
            case 1 -> heapPpSpeed;
            case 2 -> heapPpAcc;
            case 3 -> heapPpFlashlight;
            default -> throw new IllegalArgumentException("Invalid cold pp column: " + columnIdx);
        };
        if (heap != null) {
            return heap;
        }
        float[] out = new float[rowCount];
        if (rowCount > 0) {
            long byteOffset = (long) columnIdx * rowCount * Float.BYTES;
            MemorySegment.copy(coldPpSeg, ValueLayout.JAVA_FLOAT_UNALIGNED, byteOffset, out, 0, rowCount);
        }
        return out;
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
        for (int i = 0; i < args.length; i++) {
            if ("--db".equals(args[i]) && i + 1 < args.length) {
                dbArg = args[++i];
            } else if (!args[i].startsWith("-")) {
                dbArg = args[i];
            }
        }
        System.out.println("Cache built at " + buildCache(Path.of(dbArg)));
    }

    /**
     * Returns the fuzzy metadata search index, lazily building it once under double-checked locking if not preloaded.
     *
     * @return {@link BeatmapSearchIndex} for this catalog
     */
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

    /**
     * Returns the winsorized NM feature scaling parameters, lazily computing them once if not preloaded.
     *
     * @return {@link ContentSimilarity.ReferenceScaling} for this catalog
     */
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

    /**
     * Returns the lazily cached row-major {@code float[beatmapCount * 10]} standardized NM feature matrix
     * ({@code (x - mean) / std}).
     *
     * @return flat {@code float[]} feature matrix indexed by {@code bmCode * 10 + featureIdx}
     */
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

    /** @return catalog variant ID for {@code row} */
    public long variantId(int row) {
        return variantIdsInt != null ? variantIdsInt[row] : variantIdsLong[row];
    }

    /** @return dense beatmap code in {@code [0, beatmapCount)}, or {@code -1} if absent */
    public int beatmapCode(String beatmapId) {
        return beatmapIdIndex.codeOf(beatmapId);
    }

    /** @return numeric osu! beatmap ID string for dense code {@code bmCode} */
    public String beatmapId(int bmCode) {
        return beatmapIdIndex.idAt(bmCode);
    }

    /**
     * Checks whether {@code beatmapId} exists in this catalog.
     *
     * @param beatmapId numeric osu! beatmap ID string
     * @return {@code true} if the beatmap is present
     */
    public boolean hasBeatmap(String beatmapId) {
        return beatmapCode(beatmapId) >= 0;
    }

    /** @return precomputed mod-flag bitmask ({@link ModStatFormulas}) for {@code modCode} */
    public byte modFlag(int modCode) {
        return modFlags[modCode];
    }

    /** @return mod-adjusted HP drain for {@code row} */
    public float hpDrain(int row) {
        return hpDrain(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted HP drain using pre-fetched {@code bmCode} and {@code modFlag} */
    public float hpDrain(int row, int bmCode, byte modFlag) {
        return explicitHpDrain != null ? explicitHpDrain[row] : ModStatFormulas.applyHp(baseHpDrain[bmCode], modFlag);
    }

    /** @return mod-adjusted circle size (CS) for {@code row} */
    public float circleSize(int row) {
        return circleSize(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted circle size (CS) using pre-fetched {@code bmCode} and {@code modFlag} */
    public float circleSize(int row, int bmCode, byte modFlag) {
        return explicitCircleSize != null ? explicitCircleSize[row] : ModStatFormulas.applyCs(baseCircleSize[bmCode], modFlag);
    }

    /** @return mod-adjusted overall difficulty (OD) for {@code row} */
    public float od(int row) {
        return od(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted overall difficulty (OD) using pre-fetched {@code bmCode} and {@code modFlag} */
    public float od(int row, int bmCode, byte modFlag) {
        return explicitOd != null ? explicitOd[row] : ModStatFormulas.applyOd(baseOd[bmCode], modFlag);
    }

    /** @return mod-adjusted approach rate (AR) for {@code row} */
    public float ar(int row) {
        return ar(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted approach rate (AR) using pre-fetched {@code bmCode} and {@code modFlag} */
    public float ar(int row, int bmCode, byte modFlag) {
        return explicitAr != null ? explicitAr[row] : ModStatFormulas.applyAr(baseAr[bmCode], modFlag);
    }

    /** @return mod-adjusted BPM for {@code row} */
    public float bpm(int row) {
        return bpm(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted BPM using pre-fetched {@code bmCode} and {@code modFlag} */
    public float bpm(int row, int bmCode, byte modFlag) {
        return explicitBpm != null ? explicitBpm[row] : ModStatFormulas.applyBpm(baseBpm[bmCode], modFlag);
    }

    /** @return mod-adjusted length in seconds for {@code row} */
    public float lengthSeconds(int row) {
        return lengthSeconds(row, beatmapCodes[row], modFlags[Byte.toUnsignedInt(modCodes[row])]);
    }

    /** @return mod-adjusted length in seconds using pre-fetched {@code bmCode} and {@code modFlag} */
    public float lengthSeconds(int row, int bmCode, byte modFlag) {
        return explicitLengthSeconds != null ? explicitLengthSeconds[row] : ModStatFormulas.applyLength(baseLengthSeconds[bmCode], modFlag);
    }

    /** @return mod-adjusted SS aim pp for {@code row} */
    public float ppAim(int row) {
        MemorySegment seg = coldPpSeg;
        return seg != null ? seg.getAtIndex(ValueLayout.JAVA_FLOAT_UNALIGNED, row) : heapPpAim[row];
    }

    /** @return mod-adjusted SS speed pp for {@code row} */
    public float ppSpeed(int row) {
        MemorySegment seg = coldPpSeg;
        return seg != null ? seg.getAtIndex(ValueLayout.JAVA_FLOAT_UNALIGNED, (long) rowCount + row) : heapPpSpeed[row];
    }

    /** @return mod-adjusted SS accuracy pp for {@code row} */
    public float ppAcc(int row) {
        MemorySegment seg = coldPpSeg;
        return seg != null ? seg.getAtIndex(ValueLayout.JAVA_FLOAT_UNALIGNED, 2L * rowCount + row) : heapPpAcc[row];
    }

    /** @return mod-adjusted SS flashlight pp for {@code row} */
    public float ppFlashlight(int row) {
        MemorySegment seg = coldPpSeg;
        return seg != null ? seg.getAtIndex(ValueLayout.JAVA_FLOAT_UNALIGNED, 3L * rowCount + row) : heapPpFlashlight[row];
    }

    /** @return precomputed NM classifier probability for {@code bmCode} and category index {@code 0..4} */
    public float nmPrediction(int bmCode, int idx) {
        return nmPredictions[bmCode * NM_COUNT + idx];
    }

    /**
     * Looks up a variant's {@code (beatmapId, mods)} identity by {@code variantId}.
     *
     * @param variantId catalog variant ID
     * @return {@link VariantIdentity}, or {@code null} if not present
     */
    public VariantIdentity findVariant(long variantId) {
        // Catalogs loaded in rowid order normally have monotonic variantIds; fall back to linear scan if unsorted.
        if (variantIdsInt != null) {
            if (variantId < 0 || variantId > Integer.MAX_VALUE) {
                return null;
            }
            int target = (int) variantId;
            int idx = Arrays.binarySearch(variantIdsInt, target);
            if (idx >= 0) {
                return identityAt(idx);
            }
            for (int row = 0; row < rowCount; row++) {
                if (variantIdsInt[row] == target) {
                    return identityAt(row);
                }
            }
            return null;
        }
        int idx = Arrays.binarySearch(variantIdsLong, variantId);
        if (idx >= 0) {
            return identityAt(idx);
        }
        for (int row = 0; row < rowCount; row++) {
            if (variantIdsLong[row] == variantId) {
                return identityAt(row);
            }
        }
        return null;
    }

    private VariantIdentity identityAt(int row) {
        return new VariantIdentity(beatmapId(beatmapCodes[row]), modNames[Byte.toUnsignedInt(modCodes[row])]);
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
        int code = beatmapCode(beatmapId);
        if (code < 0 || nmRowByBeatmapCode[code] < 0) {
            return null;
        }
        if (!hasCompleteNmPrediction[code]) {
            throw new NoPredictionException("The classifier has no prediction for this beatmap.");
        }
        int nmRow = nmRowByBeatmapCode[code];
        Map<String, Double> predictions = new LinkedHashMap<>();
        for (int i = 0; i < NM_COUNT; i++) {
            predictions.put(Mods.NM_LABELS.get(i), (double) nmPrediction(code, i));
        }
        String setId = beatmapsetIds[beatmapsetCodes[code]];
        return new BotClassifyResponse(
                beatmapId, setId.isEmpty() ? null : setId,
                nonNull(titles[code]), nonNull(artists[code]), nonNull(creators[code]), nonNull(versions[code]),
                statusNames[Byte.toUnsignedInt(statusCodes[code])], starRating[nmRow], predictions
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
        int bmCode = beatmapCodes[row];
        return switch (feature) {
            case "star_rating" -> starRating[row];
            case "bpm" -> bpm(row);
            case "length_seconds" -> lengthSeconds(row);
            case "object_count" -> objectCount[bmCode];
            case "ar" -> ar(row);
            case "od" -> od(row);
            case "circle_size" -> circleSize(row);
            case "hp_drain" -> hpDrain(row);
            case "max_combo" -> maxCombo[bmCode] == NULL_INT ? Double.NaN : maxCombo[bmCode];
            case "year" -> year[bmCode];
            case "pp" -> pp[row];
            case "pp_aim" -> ppAim(row);
            case "pp_speed" -> ppSpeed(row);
            case "pp_acc" -> ppAcc(row);
            case "pp_flashlight" -> ppFlashlight(row);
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
        int bmCode = beatmapCodes[row];
        int modCode = Byte.toUnsignedInt(modCodes[row]);
        byte flag = modFlags[modCode];
        return new Recommendation(
                beatmapId(bmCode), beatmapsetIds[beatmapsetCodes[bmCode]], variantId(row),
                nonNull(titles[bmCode]), nonNull(artists[bmCode]), nonNull(creators[bmCode]), nonNull(versions[bmCode]),
                statusNames[Byte.toUnsignedInt(statusCodes[bmCode])], modNames[modCode],
                hpDrain(row, bmCode, flag), circleSize(row, bmCode, flag), od(row, bmCode, flag), ar(row, bmCode, flag),
                starRating[row], maxCombo[bmCode] == NULL_INT ? null : maxCombo[bmCode],
                nullableDouble(bpm(row, bmCode, flag)), /* minBpm */ null, /* maxBpm */ null,
                lengthSeconds(row, bmCode, flag), objectCount[bmCode],
                nullableDouble(pp[row]), nullableDouble(ppAim(row)), nullableDouble(ppSpeed(row)),
                nullableDouble(ppAcc(row)), nullableDouble(ppFlashlight(row)),
                contentSim, modPref, diffScore, classScore, finalScore
        );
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
     */
    public record VariantRows(
            VariantTable table, int[] rows,
            float[] contentScores, float[] modScores, float[] difficultyScores,
            float[] classifierScores, float[] finalScores
    ) {
        /**
         * Creates an empty {@link VariantRows} bound to {@code table}.
         *
         * @param table backing catalog table
         * @return empty row set
         */
        public static VariantRows empty(VariantTable table) {
            return new VariantRows(
                    table, new int[0], new float[0], new float[0], new float[0], new float[0], new float[0]);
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
                out.add(table.materialize(
                        rows[i], contentScores[i], modScores[i], difficultyScores[i], classifierScores[i], finalScores[i]));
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
