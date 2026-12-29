package com.recommendosu.backend.catalog;

import com.recommendosu.backend.recommend.ContentSimilarity;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Structure-of-Arrays columnar store of {@code beatmap_variants}, {@code beatmaps}, and
 * {@code variant_predictions} loaded read-only from the immutable catalog database.
 *
 * <p>Per-variant arrays store only truly mod-dependent columns ({@code 25 bytes/row} when uniform-stride
 * beatmaps drop {@code beatmapCodes} and sparse {@code ppFlashlight} is used); beatmap-invariant attributes
 * and base NM difficulty stats are stored once per beatmap and scaled on demand using exact osu! mod formulas.
 * Text metadata columns ({@code title}, {@code artist}, {@code creator}, {@code version}) are dictionary-encoded
 * and numeric osu! IDs are stored in primitive {@code int[]} arrays with an open-addressing {@link IntIntMap}.
 */
public final class VariantTable {
    private static final Logger log = LoggerFactory.getLogger(VariantTable.class);

    /** Sentinel encoding SQL {@code NULL} or absent numeric ID in primitive {@code int[]} columns. */
    public static final int NULL_INT = Integer.MIN_VALUE;
    public static final int NM_CATEGORY_COUNT = Mods.NM_LABELS.size();

    private static final byte MOD_FLAG_HR = 1;
    private static final byte MOD_FLAG_EZ = 1 << 1;
    private static final byte MOD_FLAG_DT = 1 << 2;
    private static final byte MOD_FLAG_HT = 1 << 3;

    public final int rowCount;
    public final int beatmapCount;
    public final boolean loadedFromCache;

    // Beatmap-to-row layout: uniformStride > 0 drops beatmapCodes & bmRowOffsets completely.
    public final int uniformStride;
    final int[] bmRowOffsets;
    final int[] beatmapCodes;

    // Per-variant primitive columns (length = rowCount)
    public final int[] variantIds;
    public final byte[] modCodes;
    public final float[] starRating;
    public final float[] pp;
    public final float[] ppAim;
    public final float[] ppSpeed;
    public final float[] ppAcc;
    final FlashlightPp flashlightPp;

    // Per-beatmap invariant and base (NM) stat columns (length = beatmapCount)
    public final int[] beatmapsetCodes;
    public final byte[] statusCodes;
    public final short[] year;
    /** Packed {@code YYYYMMDD} UTC last-updated date per beatmap ({@code 0} when unknown / legacy DB). */
    public final int[] lastUpdatedDate;
    public final int[] maxCombo;
    public final int[] objectCount;
    public final float[] baseHpDrain;
    public final float[] baseCircleSize;
    public final float[] baseOd;
    public final float[] baseAr;
    public final float[] baseBpm;
    public final float[] baseLengthSeconds;

    // Compact numeric IDs and dictionary-encoded metadata
    public final int[] beatmapIdInts;
    public final int[] beatmapsetIdInts;
    public final String[] modNames;
    public final String[] statusNames;
    final IntIntMap beatmapCodeByIdInt;
    final StringColumn titles;
    final StringColumn artists;
    final StringColumn creators;
    final StringColumn versions;

    /** Row-major flat NM1-NM5 probabilities ({@code length = beatmapCount * NM_CATEGORY_COUNT}). */
    public final float[] nmPredictions;
    public final boolean[] hasNmPrediction;
    public final boolean[] hasCompleteNmPrediction;
    public final int[] nmRowByBeatmapCode;

    // Precomputed per-mod scaling metadata (length = modNames.length)
    private final byte[] modFlags;
    private final float[] modClockRate;

    private final AtomicReference<BeatmapSearchIndex> searchIndex;
    private final AtomicReference<ContentSimilarity.ReferenceScaling> referenceScaling;
    private final AtomicReference<float[]> standardizedNmFeatures = new AtomicReference<>();

    /** Dictionary-encoded string column storing unique values once and 4-byte {@code int[]} codes per row. */
    static final class StringColumn {
        final String[] dict;
        final int[] codes;

        StringColumn(String[] dict, int[] codes) {
            this.dict = dict;
            this.codes = codes;
        }

        String get(int index) {
            int code = codes[index];
            return (code >= 0 && code < dict.length) ? dict[code] : "";
        }

        static StringColumn encode(String[] raw) {
            int n = raw.length;
            int[] codes = new int[n];
            Map<String, Integer> map = HashMap.newHashMap(Math.max(16, n / 4));
            List<String> list = new ArrayList<>(Math.max(16, n / 4));
            for (int i = 0; i < n; i++) {
                String v = nonNull(raw[i]);
                Integer existing = map.get(v);
                if (existing != null) {
                    codes[i] = existing;
                } else {
                    int code = list.size();
                    map.put(v, code);
                    list.add(v);
                    codes[i] = code;
                }
            }
            return new StringColumn(list.toArray(String[]::new), codes);
        }
    }

    /** Sparse storage for {@code pp_flashlight}: constant non-FL mods cost 0 B/row; varying FL mods cost 4 B/bm/mod. */
    static final class FlashlightPp {
        final byte[] modSlot;
        final float[] modDefault;
        final int flModCount;
        final float[] flPpByBmSlot;

        FlashlightPp(byte[] modSlot, float[] modDefault, int flModCount, float[] flPpByBmSlot) {
            this.modSlot = modSlot;
            this.modDefault = modDefault;
            this.flModCount = flModCount;
            this.flPpByBmSlot = flPpByBmSlot;
        }

        float get(int bmCode, int modCode) {
            int slot = modSlot[modCode];
            return slot < 0 ? modDefault[modCode] : flPpByBmSlot[bmCode * flModCount + slot];
        }

        static FlashlightPp build(
                int rowCount, int beatmapCount, int modCount, int[] beatmapCodes, byte[] modCodes, float[] raw
        ) {
            byte[] modSlot = new byte[modCount];
            Arrays.fill(modSlot, (byte) -1);
            float[] modDefault = new float[modCount];
            Arrays.fill(modDefault, Float.NaN);
            boolean[] modSeen = new boolean[modCount];
            int[] firstBits = new int[modCount];
            boolean[] modVaries = new boolean[modCount];

            for (int r = 0; r < rowCount; r++) {
                int m = Byte.toUnsignedInt(modCodes[r]);
                int bits = Float.floatToRawIntBits(raw[r]);
                if (!modSeen[m]) {
                    modSeen[m] = true;
                    firstBits[m] = bits;
                    modDefault[m] = raw[r];
                } else if (firstBits[m] != bits) {
                    modVaries[m] = true;
                }
            }

            int flCount = 0;
            for (int m = 0; m < modCount; m++) {
                if (modVaries[m]) {
                    modSlot[m] = (byte) flCount++;
                }
            }
            float[] table = new float[beatmapCount * flCount];
            Arrays.fill(table, Float.NaN);
            for (int r = 0; r < rowCount; r++) {
                int slot = modSlot[Byte.toUnsignedInt(modCodes[r])];
                if (slot >= 0) {
                    table[beatmapCodes[r] * flCount + slot] = raw[r];
                }
            }
            return new FlashlightPp(modSlot, modDefault, flCount, table);
        }
    }

    static final class RowLayout {
        final int uniformStride;
        final int[] bmRowOffsets;
        final int[] beatmapCodes;

        RowLayout(int uniformStride, int[] bmRowOffsets, int[] beatmapCodes) {
            this.uniformStride = uniformStride;
            this.bmRowOffsets = bmRowOffsets;
            this.beatmapCodes = beatmapCodes;
        }

        static RowLayout detect(int rowCount, int beatmapCount, int[] beatmapCodes) {
            if (rowCount == 0 || beatmapCount == 0) {
                return new RowLayout(0, new int[beatmapCount + 1], new int[0]);
            }
            int[] offsets = new int[beatmapCount + 1];
            int prevBm = -1;
            for (int r = 0; r < rowCount; r++) {
                int bm = beatmapCodes[r];
                if (bm != prevBm) {
                    if (bm != prevBm + 1) {
                        throw new IllegalStateException("Expected contiguous beatmap rows");
                    }
                    offsets[bm] = r;
                    prevBm = bm;
                }
            }
            offsets[beatmapCount] = rowCount;
            int stride = offsets[1] - offsets[0];
            if (stride > 0 && isUniformStride(offsets, beatmapCount, stride)) {
                return new RowLayout(stride, null, null);
            }
            return new RowLayout(0, offsets, beatmapCodes);
        }

        private static boolean isUniformStride(int[] offsets, int beatmapCount, int stride) {
            for (int b = 1; b < beatmapCount; b++) {
                if (offsets[b + 1] - offsets[b] != stride) {
                    return false;
                }
            }
            return true;
        }
    }

    static final class VariantColumns {
        final int rowCount;
        int[] variantIds;
        int[] beatmapCodes;
        RowLayout layout;
        byte[] modCodes;
        float[] starRating;
        float[] pp;
        float[] ppAim;
        float[] ppSpeed;
        float[] ppAcc;
        float[] ppFlashlightRaw;
        FlashlightPp flashlightPp;

        VariantColumns(int rowCount) {
            this.rowCount = rowCount;
        }

        VariantColumns ids(int[] variantIds, int[] beatmapCodes, byte[] modCodes) {
            this.variantIds = variantIds;
            this.beatmapCodes = beatmapCodes;
            this.modCodes = modCodes;
            return this;
        }

        VariantColumns rowLayout(RowLayout layout) {
            this.layout = layout;
            return this;
        }

        VariantColumns difficulty(float[] starRating) {
            this.starRating = starRating;
            return this;
        }

        VariantColumns ppColumns(float[] pp, float[] ppAim, float[] ppSpeed, float[] ppAcc, float[] ppFlashlight) {
            this.pp = pp;
            this.ppAim = ppAim;
            this.ppSpeed = ppSpeed;
            this.ppAcc = ppAcc;
            this.ppFlashlightRaw = ppFlashlight;
            return this;
        }

        VariantColumns ppColumnsSparse(float[] pp, float[] ppAim, float[] ppSpeed, float[] ppAcc, FlashlightPp flashlightPp) {
            this.pp = pp;
            this.ppAim = ppAim;
            this.ppSpeed = ppSpeed;
            this.ppAcc = ppAcc;
            this.flashlightPp = flashlightPp;
            return this;
        }
    }

    static final class BeatmapColumns {
        int[] beatmapsetCodes;
        byte[] statusCodes;
        short[] year;
        int[] lastUpdatedDate;
        int[] maxCombo;
        int[] objectCount;
        float[] baseHpDrain;
        float[] baseCircleSize;
        float[] baseOd;
        float[] baseAr;
        float[] baseBpm;
        float[] baseLengthSeconds;

        BeatmapColumns identity(
                int[] beatmapsetCodes, byte[] statusCodes, short[] year,
                int[] lastUpdatedDate, int[] maxCombo, int[] objectCount
        ) {
            this.beatmapsetCodes = beatmapsetCodes;
            this.statusCodes = statusCodes;
            this.year = year;
            this.lastUpdatedDate = lastUpdatedDate;
            this.maxCombo = maxCombo;
            this.objectCount = objectCount;
            return this;
        }

        BeatmapColumns baseStats(
                float[] baseHpDrain, float[] baseCircleSize, float[] baseOd,
                float[] baseAr, float[] baseBpm, float[] baseLengthSeconds
        ) {
            this.baseHpDrain = baseHpDrain;
            this.baseCircleSize = baseCircleSize;
            this.baseOd = baseOd;
            this.baseAr = baseAr;
            this.baseBpm = baseBpm;
            this.baseLengthSeconds = baseLengthSeconds;
            return this;
        }
    }

    static final class BeatmapDictionaries {
        int[] beatmapIdInts;
        int[] beatmapsetIdInts;
        String[] modNames;
        String[] statusNames;
        IntIntMap beatmapCodeByIdInt;
        StringColumn titles;
        StringColumn artists;
        StringColumn creators;
        StringColumn versions;

        BeatmapDictionaries ids(
                int[] beatmapIdInts, IntIntMap beatmapCodeByIdInt,
                int[] beatmapsetIdInts, String[] modNames, String[] statusNames
        ) {
            this.beatmapIdInts = beatmapIdInts;
            this.beatmapCodeByIdInt = beatmapCodeByIdInt;
            this.beatmapsetIdInts = beatmapsetIdInts;
            this.modNames = modNames;
            this.statusNames = statusNames;
            return this;
        }

        BeatmapDictionaries metadata(
                StringColumn titles, StringColumn artists, StringColumn creators, StringColumn versions
        ) {
            this.titles = titles;
            this.artists = artists;
            this.creators = creators;
            this.versions = versions;
            return this;
        }
    }

    static final class NmPredictionColumns {
        final float[] nmPredictions;
        final boolean[] hasNmPrediction;
        final boolean[] hasCompleteNmPrediction;

        NmPredictionColumns(
                float[] nmPredictions, boolean[] hasNmPrediction, boolean[] hasCompleteNmPrediction
        ) {
            this.nmPredictions = nmPredictions;
            this.hasNmPrediction = hasNmPrediction;
            this.hasCompleteNmPrediction = hasCompleteNmPrediction;
        }
    }

    private static final class DerivedIndexes {
        final int[] nmRowByBeatmapCode;
        final BeatmapSearchIndex searchIndex;
        final ContentSimilarity.ReferenceScaling scaling;

        DerivedIndexes(
                int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
        ) {
            this.nmRowByBeatmapCode = nmRowByBeatmapCode;
            this.searchIndex = searchIndex;
            this.scaling = scaling;
        }
    }

    static VariantTable fromSqlite(
            VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts, NmPredictionColumns preds
    ) {
        int bmCount = dicts.beatmapIdInts.length;
        if (cols.flashlightPp == null) {
            cols.flashlightPp = FlashlightPp.build(
                    cols.rowCount, bmCount, dicts.modNames.length, cols.beatmapCodes, cols.modCodes, cols.ppFlashlightRaw);
        }
        int[] nmRows = buildNmRowIndex(cols.rowCount, bmCount, dicts.modNames, cols.modCodes, cols.beatmapCodes);
        if (cols.layout == null) {
            cols.layout = RowLayout.detect(cols.rowCount, bmCount, cols.beatmapCodes);
        }
        return new VariantTable(false, cols, bmCols, dicts, preds, new DerivedIndexes(nmRows, null, null));
    }

    static VariantTable fromCache(
            VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts, NmPredictionColumns preds,
            int[] nmRowByBeatmapCode, BeatmapSearchIndex searchIndex, ContentSimilarity.ReferenceScaling scaling
    ) {
        return new VariantTable(
                true, cols, bmCols, dicts, preds, new DerivedIndexes(nmRowByBeatmapCode, searchIndex, scaling));
    }

    private VariantTable(
            boolean loadedFromCache, VariantColumns cols, BeatmapColumns bmCols, BeatmapDictionaries dicts,
            NmPredictionColumns preds, DerivedIndexes derived
    ) {
        this.rowCount = cols.rowCount;
        this.beatmapCount = dicts.beatmapIdInts.length;
        this.loadedFromCache = loadedFromCache;

        this.uniformStride = cols.layout.uniformStride;
        this.bmRowOffsets = cols.layout.bmRowOffsets;
        this.beatmapCodes = cols.layout.beatmapCodes;

        this.variantIds = cols.variantIds;
        this.modCodes = cols.modCodes;
        this.starRating = cols.starRating;
        this.pp = cols.pp;
        this.ppAim = cols.ppAim;
        this.ppSpeed = cols.ppSpeed;
        this.ppAcc = cols.ppAcc;
        this.flashlightPp = cols.flashlightPp;

        this.beatmapsetCodes = bmCols.beatmapsetCodes;
        this.statusCodes = bmCols.statusCodes;
        this.year = bmCols.year;
        this.lastUpdatedDate = bmCols.lastUpdatedDate != null ? bmCols.lastUpdatedDate : new int[beatmapCount];
        this.maxCombo = bmCols.maxCombo;
        this.objectCount = bmCols.objectCount;
        this.baseHpDrain = bmCols.baseHpDrain;
        this.baseCircleSize = bmCols.baseCircleSize;
        this.baseOd = bmCols.baseOd;
        this.baseAr = bmCols.baseAr;
        this.baseBpm = bmCols.baseBpm;
        this.baseLengthSeconds = bmCols.baseLengthSeconds;

        this.beatmapIdInts = dicts.beatmapIdInts;
        this.beatmapsetIdInts = dicts.beatmapsetIdInts;
        this.modNames = dicts.modNames;
        this.statusNames = dicts.statusNames;
        this.beatmapCodeByIdInt = dicts.beatmapCodeByIdInt;
        this.titles = dicts.titles;
        this.artists = dicts.artists;
        this.creators = dicts.creators;
        this.versions = dicts.versions;

        this.nmPredictions = preds.nmPredictions;
        this.hasNmPrediction = preds.hasNmPrediction;
        this.hasCompleteNmPrediction = preds.hasCompleteNmPrediction;
        this.nmRowByBeatmapCode = derived.nmRowByBeatmapCode;
        this.modFlags = buildModFlags(dicts.modNames);
        this.modClockRate = buildModClockRates(this.modFlags);
        this.searchIndex = new AtomicReference<>(derived.searchIndex);
        this.referenceScaling = new AtomicReference<>(derived.scaling);
    }

    private static byte[] buildModFlags(String[] modNames) {
        byte[] flags = new byte[modNames.length];
        for (int i = 0; i < modNames.length; i++) {
            String name = modNames[i];
            if (name == null || name.isEmpty() || "NM".equals(name)) {
                continue;
            }
            byte f = 0;
            for (String token : Mods.parseModString(name)) {
                switch (token) {
                    case "HR" -> f |= MOD_FLAG_HR;
                    case "EZ" -> f |= MOD_FLAG_EZ;
                    case "DT", "NC" -> f |= MOD_FLAG_DT;
                    case "HT" -> f |= MOD_FLAG_HT;
                    default -> { /* HD, FL, etc. do not scale CS/HP/AR/OD/BPM/length */ }
                }
            }
            flags[i] = f;
        }
        return flags;
    }

    private static float[] buildModClockRates(byte[] modFlags) {
        float[] rates = new float[modFlags.length];
        for (int i = 0; i < modFlags.length; i++) {
            int f = modFlags[i];
            if ((f & MOD_FLAG_DT) != 0) {
                rates[i] = 1.5f;
            } else if ((f & MOD_FLAG_HT) != 0) {
                rates[i] = 0.75f;
            } else {
                rates[i] = 1.0f;
            }
        }
        return rates;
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

    // ------------------------------------------------------------------
    // Compact ID, metadata, and row-layout accessors
    // ------------------------------------------------------------------

    public int beatmapCode(int row) {
        return uniformStride > 0 ? row / uniformStride : beatmapCodes[row];
    }

    public int bmRowStart(int bmCode) {
        return uniformStride > 0 ? bmCode * uniformStride : bmRowOffsets[bmCode];
    }

    public int bmRowEnd(int bmCode) {
        return uniformStride > 0 ? (bmCode + 1) * uniformStride : bmRowOffsets[bmCode + 1];
    }

    public int beatmapCodeOf(String beatmapId) {
        int parsed = parseNonNegativeInt(beatmapId);
        return parsed >= 0 ? beatmapCodeByIdInt.getOrDefault(parsed, -1) : -1;
    }

    public int beatmapCodeOf(int beatmapId) {
        return beatmapCodeByIdInt.getOrDefault(beatmapId, -1);
    }

    public String beatmapId(int bmCode) {
        int id = beatmapIdInts[bmCode];
        return id == NULL_INT ? "" : Integer.toString(id);
    }

    public String beatmapsetId(int setCode) {
        int id = beatmapsetIdInts[setCode];
        return id == NULL_INT ? "" : Integer.toString(id);
    }

    public int beatmapsetCount() {
        return beatmapsetIdInts.length;
    }

    public String title(int bmCode) {
        return titles.get(bmCode);
    }

    public String artist(int bmCode) {
        return artists.get(bmCode);
    }

    public String creator(int bmCode) {
        return creators.get(bmCode);
    }

    public String version(int bmCode) {
        return versions.get(bmCode);
    }

    public float ppFlashlightAt(int row) {
        return flashlightPp.get(beatmapCode(row), Byte.toUnsignedInt(modCodes[row]));
    }

    public float ppFlashlightFor(int bmCode, int modCode) {
        return flashlightPp.get(bmCode, modCode);
    }

    /** Zero-exception parser returning {@code >= 0} for canonical decimal integers in {@code [0, Integer.MAX_VALUE]}, else {@code -1}. */
    static int parseNonNegativeInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 10) {
            return -1;
        }
        if (s.length() > 1 && s.charAt(0) == '0') {
            return -1;
        }
        long val = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
            val = val * 10 + (ch - '0');
        }
        return val <= Integer.MAX_VALUE ? (int) val : -1;
    }

    // ------------------------------------------------------------------
    // Per-variant accessors (computing mod-scaled stats on demand)
    // ------------------------------------------------------------------

    /** Returns the unsigned 64-bit {@code variant_id} for {@code row}. */
    public long variantIdAt(int row) {
        return Integer.toUnsignedLong(variantIds[row]);
    }

    private static double applyHrEz(double base, int flags, double hrMultiplier) {
        if ((flags & MOD_FLAG_HR) != 0) {
            return Math.min(10.0, base * hrMultiplier);
        }
        if ((flags & MOD_FLAG_EZ) != 0) {
            return base * 0.5;
        }
        return base;
    }

    public float hpDrainFor(int bmCode, int modCode) {
        float base = baseHpDrain[bmCode];
        return Float.isNaN(base) ? Float.NaN : (float) applyHrEz(base, modFlags[modCode], 1.4);
    }

    public float circleSizeFor(int bmCode, int modCode) {
        float base = baseCircleSize[bmCode];
        return Float.isNaN(base) ? Float.NaN : (float) applyHrEz(base, modFlags[modCode], 1.3);
    }

    public float arFor(int bmCode, int modCode) {
        float base = baseAr[bmCode];
        int f = modFlags[modCode];
        if (Float.isNaN(base) || f == 0) {
            return base;
        }
        double v = applyHrEz(base, f, 1.4);
        double clock = modClockRate[modCode];
        if (clock == 1.0) {
            return (float) v;
        }
        double ms = (v <= 5.0) ? (1800.0 - 120.0 * v) : (1200.0 - 150.0 * (v - 5.0));
        ms /= clock;
        double scaled = (ms >= 1200.0) ? ((1800.0 - ms) / 120.0) : (5.0 + (1200.0 - ms) / 150.0);
        double cap = (f & MOD_FLAG_DT) == 0 ? 10.0 : 11.0;
        return (float) Math.clamp(scaled, 0.0, cap);
    }

    public float arAt(int row) {
        return arFor(beatmapCode(row), Byte.toUnsignedInt(modCodes[row]));
    }

    public float odFor(int bmCode, int modCode) {
        float base = baseOd[bmCode];
        int f = modFlags[modCode];
        if (Float.isNaN(base) || f == 0) {
            return base;
        }
        double v = applyHrEz(base, f, 1.4);
        double clock = modClockRate[modCode];
        if (clock == 1.0) {
            return (float) v;
        }
        double ms = (79.5 - 6.0 * v) / clock;
        double scaled = (79.5 - ms) / 6.0;
        double cap = (f & MOD_FLAG_DT) == 0 ? 10.0 : 11.0;
        return (float) Math.clamp(scaled, 0.0, cap);
    }

    public float odAt(int row) {
        return odFor(beatmapCode(row), Byte.toUnsignedInt(modCodes[row]));
    }

    public float bpmFor(int bmCode, int modCode) {
        float base = baseBpm[bmCode];
        float clock = modClockRate[modCode];
        return (Float.isNaN(base) || clock == 1.0f) ? base : (float) ((double) base * clock);
    }

    public float bpmAt(int row) {
        return bpmFor(beatmapCode(row), Byte.toUnsignedInt(modCodes[row]));
    }

    public float lengthSecondsFor(int bmCode, int modCode) {
        float base = baseLengthSeconds[bmCode];
        float clock = modClockRate[modCode];
        return (Float.isNaN(base) || clock == 1.0f) ? base : (float) ((double) base / clock);
    }

    /** Returns the precomputed NM1-NM5 probability for {@code bmCode} and 0-based {@code categoryIndex}. */
    public double nmPredictionAt(int bmCode, int categoryIndex) {
        return nmPredictions[bmCode * NM_CATEGORY_COUNT + categoryIndex];
    }

    /**
     * Converts a set of osu! beatmap ID strings into a dense {@code boolean[beatmapCount]} mask.
     */
    public boolean[] beatmapMaskForIds(Set<String> ids) {
        boolean[] mask = new boolean[beatmapCount];
        if (ids == null || ids.isEmpty()) {
            return mask;
        }
        for (String id : ids) {
            int code = beatmapCodeOf(id);
            if (code >= 0) {
                mask[code] = true;
            }
        }
        return mask;
    }

    /**
     * Builds a dense {@code boolean[statusNames.length]} mask for the requested beatmap statuses
     * ({@code null} allows every status in the table).
     */
    public boolean[] statusMaskFor(Collection<String> allowedStatuses) {
        boolean[] mask = new boolean[statusNames.length];
        if (allowedStatuses == null) {
            Arrays.fill(mask, true);
            return mask;
        }
        for (int i = 0; i < statusNames.length; i++) {
            mask[i] = allowedStatuses.contains(statusNames[i]);
        }
        return mask;
    }

    public static Path cachePathFor(Path dbPath) {
        return VariantTableCache.cachePathFor(dbPath);
    }

    /** Loads from {@code <db>.jcache} when enabled and fresh; otherwise scans SQLite and writes the sidecar cache. */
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

    /** Cold-loads {@code dbPath} from SQLite, computes derived indexes, and writes {@code <db>.jcache}. */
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

    /** Offline CLI entrypoint that pre-builds {@code <db>.jcache} for a catalog SQLite file. */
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

    private <T> T initOnce(AtomicReference<T> ref, Supplier<T> factory) {
        synchronized (this) {
            T value = ref.get();
            if (value == null) {
                value = factory.get();
                ref.set(value);
            }
            return value;
        }
    }

    public BeatmapSearchIndex searchIndex() {
        BeatmapSearchIndex idx = searchIndex.get();
        return idx != null ? idx : initOnce(searchIndex,
                () -> new BeatmapSearchIndex(beatmapCount, titles::get, artists::get, creators::get, versions::get));
    }

    public ContentSimilarity.ReferenceScaling referenceScaling() {
        ContentSimilarity.ReferenceScaling scaling = referenceScaling.get();
        return scaling != null ? scaling : initOnce(referenceScaling, () -> ContentSimilarity.computeReferenceScaling(this));
    }

    /** Lazily cached row-major {@code float[beatmapCount * 10]} standardized NM feature matrix. */
    public float[] standardizedNmFeatures() {
        float[] cached = standardizedNmFeatures.get();
        return cached != null ? cached : initOnce(standardizedNmFeatures, () -> ContentSimilarity.computeStandardizedNmFeatures(this));
    }

    public boolean hasBeatmap(String beatmapId) {
        return beatmapCodeOf(beatmapId) >= 0;
    }

    public VariantIdentity findVariant(long variantId) {
        if (variantId < 0L || variantId > 0xFFFFFFFFL) {
            return null;
        }
        int target = (int) variantId;
        // Catalogs loaded in rowid order normally have monotonic non-negative variantIds; fall back to linear scan if unsorted.
        if (variantId <= Integer.MAX_VALUE) {
            int idx = Arrays.binarySearch(variantIds, target);
            if (idx >= 0) {
                return identityAt(idx);
            }
        }
        for (int row = 0; row < rowCount; row++) {
            if (variantIds[row] == target) {
                return identityAt(row);
            }
        }
        return null;
    }

    private VariantIdentity identityAt(int row) {
        return new VariantIdentity(beatmapId(beatmapCode(row)), modNames[Byte.toUnsignedInt(modCodes[row])]);
    }

    public record VariantIdentity(String beatmapId, String mods) {}

    /** Builds the {@link BotClassifyResponse} for a beatmap's NoMod variant and NM1-NM5 probabilities. */
    public BotClassifyResponse classifyBeatmap(String beatmapId) {
        int code = beatmapCodeOf(beatmapId);
        if (code < 0 || nmRowByBeatmapCode[code] < 0) {
            return null;
        }
        if (!hasCompleteNmPrediction[code]) {
            throw new NoPredictionException("The classifier has no prediction for this beatmap.");
        }
        int nmRow = nmRowByBeatmapCode[code];
        Map<String, Double> predictions = new LinkedHashMap<>();
        int base = code * NM_CATEGORY_COUNT;
        for (int i = 0; i < NM_CATEGORY_COUNT; i++) {
            predictions.put(Mods.NM_LABELS.get(i), (double) nmPredictions[base + i]);
        }
        String setId = beatmapsetId(beatmapsetCodes[code]);
        return new BotClassifyResponse(
                beatmapId, setId.isEmpty() ? null : setId,
                title(code), artist(code), creator(code), version(code),
                statusNames[Byte.toUnsignedInt(statusCodes[code])], starRating[nmRow], predictions
        );
    }

    /** Raised by {@link #classifyBeatmap(String)} when a catalog beatmap has no complete NM1-NM5 prediction. */
    public static final class NoPredictionException extends RuntimeException {
        public NoPredictionException(String message) {
            super(message);
        }
    }

    public double featureAsDouble(int row, String feature) {
        int bmCode = beatmapCode(row);
        int modCode = Byte.toUnsignedInt(modCodes[row]);
        return switch (feature) {
            case "star_rating" -> starRating[row];
            case "bpm" -> bpmFor(bmCode, modCode);
            case "length_seconds" -> lengthSecondsFor(bmCode, modCode);
            case "object_count" -> objectCount[bmCode];
            case "ar" -> arFor(bmCode, modCode);
            case "od" -> odFor(bmCode, modCode);
            case "circle_size" -> circleSizeFor(bmCode, modCode);
            case "hp_drain" -> hpDrainFor(bmCode, modCode);
            case "max_combo" -> maxCombo[bmCode] == NULL_INT ? Double.NaN : maxCombo[bmCode];
            case "year" -> year[bmCode];
            case "pp" -> pp[row];
            case "pp_aim" -> ppAim[row];
            case "pp_speed" -> ppSpeed[row];
            case "pp_acc" -> ppAcc[row];
            case "pp_flashlight" -> ppFlashlightFor(bmCode, modCode);
            default -> Double.NaN;
        };
    }

    /**
     * Materializes a single catalog row and its computed score components into a JSON-ready {@link Recommendation} DTO.
     */
    public Recommendation materialize(int row, double contentSim, double modPref, double diffScore, double classScore, double finalScore) {
        return materialize(row, contentSim, modPref, diffScore, classScore, finalScore, null);
    }

    /**
     * Materializes a single catalog row, its computed score components, and optional matched-play attribution
     * into a JSON-ready {@link Recommendation} DTO.
     */
    public Recommendation materialize(
            int row, double contentSim, double modPref, double diffScore, double classScore, double finalScore,
            ContentSimilarity.MatchedPlay match
    ) {
        int bmCode = beatmapCode(row);
        int modCode = Byte.toUnsignedInt(modCodes[row]);
        Integer matchedBeatmapId = match != null ? parseNullableInt(match.beatmapId()) : null;
        int combo = maxCombo[bmCode];
        return new Recommendation(
                beatmapId(bmCode), beatmapsetId(beatmapsetCodes[bmCode]), variantIdAt(row),
                title(bmCode), artist(bmCode), creator(bmCode), version(bmCode),
                statusNames[Byte.toUnsignedInt(statusCodes[bmCode])], modNames[modCode],
                hpDrainFor(bmCode, modCode), circleSizeFor(bmCode, modCode), odFor(bmCode, modCode), arFor(bmCode, modCode),
                starRating[row],
                combo == NULL_INT ? null : combo, nullableDouble(bpmFor(bmCode, modCode)),
                /* minBpm */ null, /* maxBpm */ null, lengthSecondsFor(bmCode, modCode), objectCount[bmCode],
                nullableDouble(pp[row]), nullableDouble(ppAim[row]), nullableDouble(ppSpeed[row]),
                nullableDouble(ppAcc[row]), nullableDouble(ppFlashlightFor(bmCode, modCode)),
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

    /** Finds the catalog row index for {@code (beatmapCode, canonicalMods)}, falling back to NM if absent. */
    public int findVariantRow(int beatmapCode, String canonicalMods) {
        if (canonicalMods == null || canonicalMods.isEmpty() || "NM".equals(canonicalMods)) {
            return nmRowByBeatmapCode[beatmapCode];
        }
        int targetModCode = findModCode(canonicalMods);
        if (targetModCode >= 0) {
            int found = findModInSlice(bmRowStart(beatmapCode), bmRowEnd(beatmapCode), targetModCode);
            if (found >= 0) {
                return found;
            }
        }
        return nmRowByBeatmapCode[beatmapCode];
    }

    private int findModCode(String canonicalMods) {
        for (int i = 0; i < modNames.length; i++) {
            if (canonicalMods.equals(modNames[i])) {
                return i;
            }
        }
        return -1;
    }

    private int findModInSlice(int start, int end, int targetModCode) {
        for (int r = start; r < end; r++) {
            if (Byte.toUnsignedInt(modCodes[r]) == targetModCode) {
                return r;
            }
        }
        return -1;
    }

    /** On-demand row scorer used by large lazy {@link VariantRows} to avoid 20 B/row score arrays. */
    public interface RowScorer {
        Recommendation materialize(int row, ContentSimilarity.MatchedPlay match);
        long estimatedBytes();
    }

    /**
     * Compact primitive-array representation of ranked recommendations cached in {@code ResultCache}.
     * Small runs store eager score arrays (~24 B/row); large runs ({@code >250k} rows) store only
     * {@code int[] rows} (4 B/row) plus a {@link RowScorer} evaluated only for displayed 250-row pages.
     */
    public static final class VariantRows {
        private final VariantTable table;
        private final int[] rows;
        private final float[] contentScores;
        private final float[] modScores;
        private final float[] difficultyScores;
        private final float[] classifierScores;
        private final float[] finalScores;
        private final RowScorer scorer;
        private final ContentSimilarity.SeedAttribution attribution;

        /** Backwards-compatible eager constructor without seed-play attribution. */
        public VariantRows(
                VariantTable table, int[] rows,
                float[] contentScores, float[] modScores, float[] difficultyScores,
                float[] classifierScores, float[] finalScores
        ) {
            this.table = table;
            this.rows = rows;
            this.contentScores = contentScores;
            this.modScores = modScores;
            this.difficultyScores = difficultyScores;
            this.classifierScores = classifierScores;
            this.finalScores = finalScores;
            this.scorer = null;
            this.attribution = null;
        }

        private VariantRows(
                VariantTable table, int[] rows, VariantRows scoreSource,
                RowScorer scorer, ContentSimilarity.SeedAttribution attribution
        ) {
            this.table = table;
            this.rows = rows;
            this.contentScores = scoreSource != null ? scoreSource.contentScores : null;
            this.modScores = scoreSource != null ? scoreSource.modScores : null;
            this.difficultyScores = scoreSource != null ? scoreSource.difficultyScores : null;
            this.classifierScores = scoreSource != null ? scoreSource.classifierScores : null;
            this.finalScores = scoreSource != null ? scoreSource.finalScores : null;
            this.scorer = scorer;
            this.attribution = attribution;
        }

        /** Creates a lazy 4 B/row {@link VariantRows} whose scores are computed on page slice. */
        public static VariantRows lazy(VariantTable table, int[] rows, RowScorer scorer) {
            return new VariantRows(table, rows, null, scorer, null);
        }

        /** Creates an empty {@link VariantRows} bound to {@code table}. */
        public static VariantRows empty(VariantTable table) {
            return new VariantRows(
                    table, new int[0], new float[0], new float[0], new float[0], new float[0], new float[0]);
        }

        public VariantTable table() {
            return table;
        }

        public int[] rows() {
            return rows;
        }

        public ContentSimilarity.SeedAttribution attribution() {
            return attribution;
        }

        /** Returns a view of these ranked rows carrying {@code seedAttribution}. */
        public VariantRows withAttribution(ContentSimilarity.SeedAttribution seedAttribution) {
            return new VariantRows(table, rows, scorer == null ? this : null, scorer, seedAttribution);
        }

        /** @return number of ranked rows in this result set */
        public int size() {
            return rows.length;
        }

        /** Estimates heap footprint in bytes for LRU cache budget accounting. */
        public long estimatedBytes() {
            long rowBytes = scorer != null
                    ? rows.length * 4L + scorer.estimatedBytes()
                    : rows.length * 24L;
            long attrBytes = attribution != null ? attribution.estimatedBytes() : 0L;
            return rowBytes + attrBytes + 128L;
        }

        /** Materializes {@link Recommendation} DTOs for the half-open slice {@code [offset, min(size, offset + limit))}. */
        public List<Recommendation> slice(int offset, int limit) {
            if (offset >= rows.length || limit <= 0) {
                return List.of();
            }
            int end = Math.min(rows.length, offset + limit);
            List<Recommendation> out = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                out.add(materializeAt(i));
            }
            return out;
        }

        /**
         * Materializes {@link Recommendation} DTOs for {@code positions[offset..min(positions.length, offset + limit))}
         * directly from this {@link VariantRows} without duplicating any score arrays.
         */
        public List<Recommendation> sliceAtPositions(int[] positions, int offset, int limit) {
            if (positions == null || offset >= positions.length || limit <= 0) {
                return List.of();
            }
            int end = Math.min(positions.length, offset + limit);
            List<Recommendation> out = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                out.add(materializeAt(positions[i]));
            }
            return out;
        }

        private Recommendation materializeAt(int pos) {
            int row = rows[pos];
            ContentSimilarity.MatchedPlay match =
                    attribution != null ? attribution.forBeatmapCode(table.beatmapCode(row)) : null;
            if (scorer != null) {
                return scorer.materialize(row, match);
            }
            return table.materialize(
                    row, contentScores[pos], modScores[pos], difficultyScores[pos],
                    classifierScores[pos], finalScores[pos], match);
        }

        /** Gathers a subset of rows at the given indices into a new compact {@link VariantRows}. */
        public VariantRows select(int[] positions) {
            int count = positions.length;
            int[] selRows = new int[count];
            if (scorer != null) {
                for (int i = 0; i < count; i++) {
                    selRows[i] = rows[positions[i]];
                }
                return new VariantRows(table, selRows, null, scorer, attribution);
            }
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
            VariantRows gathered = new VariantRows(table, selRows, selContent, selMod, selDiff, selClass, selFinal);
            return attribution != null ? gathered.withAttribution(attribution) : gathered;
        }

        /** Keeps only the first (highest-ranked) variant for each distinct beatmap code. */
        public VariantRows deduplicateByBeatmap() {
            if (rows.length <= 1) {
                return this;
            }
            boolean[] seen = new boolean[table.beatmapCount];
            int[] kept = new int[rows.length];
            int count = 0;
            for (int i = 0; i < rows.length; i++) {
                int bm = table.beatmapCode(rows[i]);
                if (!seen[bm]) {
                    seen[bm] = true;
                    kept[count++] = i;
                }
            }
            return count == rows.length ? this : select(Arrays.copyOf(kept, count));
        }
    }

    private static Double nullableDouble(float value) {
        return Float.isNaN(value) ? null : (double) value;
    }

    public static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
