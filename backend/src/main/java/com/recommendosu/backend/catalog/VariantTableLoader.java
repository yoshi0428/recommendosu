package com.recommendosu.backend.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cold SQLite loader scanning {@code beatmap_variants}, {@code beatmaps}, and
 * {@code variant_predictions} read-only into {@link VariantTable} (supports both normalized and legacy schemas).
 */
final class VariantTableLoader {
    private static final Logger log = LoggerFactory.getLogger(VariantTableLoader.class);
    private static final int FETCH_SIZE = 65_536;
    private static final int NM_CATEGORY_COUNT = VariantTable.NM_CATEGORY_COUNT;
    private static final String STATUS_COLUMN = "status";

    private static final String LEGACY_VARIANTS_SELECT = """
            SELECT variant_id, CAST(beatmap_id AS TEXT), beatmapset_id, mods,
                   hp_drain, circle_size, od, ar, star_rating, max_combo,
                   bpm, length_seconds, object_count, pp, pp_aim, pp_speed,
                   pp_acc, pp_flashlight, status, year
            FROM beatmap_variants
            """;
    private static final String LEGACY_VARIANTS_BY_ROWID_SQL = LEGACY_VARIANTS_SELECT + "ORDER BY rowid";
    private static final String LEGACY_VARIANTS_BY_BM_SQL = LEGACY_VARIANTS_SELECT + "ORDER BY beatmap_id, rowid";

    private static final String NORMALIZED_VARIANTS_SELECT = """
            SELECT variant_id, CAST(beatmap_id AS TEXT), mods,
                   star_rating, pp, pp_aim, pp_speed, pp_acc, pp_flashlight
            FROM beatmap_variants
            """;
    private static final String NORMALIZED_VARIANTS_BY_ROWID_SQL = NORMALIZED_VARIANTS_SELECT + "ORDER BY rowid";
    private static final String NORMALIZED_VARIANTS_BY_BM_SQL = NORMALIZED_VARIANTS_SELECT + "ORDER BY beatmap_id, rowid";

    private VariantTableLoader() {}

    static VariantTable loadFromSqlite(Path dbPath) throws SQLException {
        long startNs = System.nanoTime();
        String url = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
        try (Connection conn = DriverManager.getConnection(url);
             Statement stmt = conn.createStatement()) {
            int totalRows;
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM beatmap_variants")) {
                totalRows = rs.next() ? rs.getInt(1) : 0;
            }
            boolean legacySchema = hasColumn(stmt, "PRAGMA table_info(beatmap_variants)", "hp_drain");
            boolean hasDateCol = hasColumn(stmt, "PRAGMA table_info(beatmaps)", "last_updated_date");

            LoadedCatalog loaded = loadWithOrder(stmt, totalRows, legacySchema, hasDateCol, false);
            if (!isContiguous(loaded.columns.beatmapCodes, loaded.columns.rowCount)) {
                loaded = loadWithOrder(stmt, totalRows, legacySchema, hasDateCol, true);
            }
            int beatmapCount = loaded.beatmapIds.size();
            VariantTable.NmPredictionColumns predictions = loadNmPredictions(stmt, loaded.beatmapIds, beatmapCount);

            VariantTable table = VariantTable.fromSqlite(loaded.columns, loaded.beatmapColumns, loaded.dicts, predictions);
            if (log.isInfoEnabled()) {
                log.info("Loaded {} variants ({} beatmaps) into compact primitive columns from SQLite in {}s",
                        loaded.columns.rowCount, beatmapCount,
                        String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
            }
            return table;
        }
    }

    private record LoadedCatalog(
            VariantTable.VariantColumns columns,
            VariantTable.BeatmapColumns beatmapColumns,
            VariantTable.BeatmapDictionaries dicts,
            IdInterner beatmapIds
    ) {}

    private static boolean hasColumn(Statement stmt, String pragmaSql, String column) throws SQLException {
        try (ResultSet rs = stmt.executeQuery(pragmaSql)) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString(2))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static LoadedCatalog loadWithOrder(
            Statement stmt, int totalRows, boolean legacySchema, boolean hasDateCol, boolean orderByBeatmap
    ) throws SQLException {
        return legacySchema
                ? loadLegacy(stmt, totalRows, hasDateCol, orderByBeatmap)
                : loadNormalized(stmt, totalRows, hasDateCol, orderByBeatmap);
    }

    private static boolean isContiguous(int[] beatmapCodes, int rowCount) {
        int prev = -1;
        for (int r = 0; r < rowCount; r++) {
            int bm = beatmapCodes[r];
            if (bm != prev) {
                if (bm != prev + 1) {
                    return false;
                }
                prev = bm;
            }
        }
        return true;
    }

    private static LoadedCatalog loadLegacy(
            Statement stmt, int totalRows, boolean hasDateCol, boolean orderByBeatmap
    ) throws SQLException {
        int[] variantIds = new int[totalRows];
        int[] beatmapCodes = new int[totalRows];
        byte[] modCodes = new byte[totalRows];
        float[] starRating = new float[totalRows];
        float[] pp = new float[totalRows];
        float[] ppAim = new float[totalRows];
        float[] ppSpeed = new float[totalRows];
        float[] ppAcc = new float[totalRows];
        float[] ppFlashlight = new float[totalRows];

        int initBmCap = Math.max(16, totalRows / 12);
        BeatmapColumnsBuffer bmBuf = new BeatmapColumnsBuffer(initBmCap);
        IdInterner beatmaps = new IdInterner(initBmCap);
        IdInterner beatmapsets = new IdInterner(Math.max(16, totalRows / 30));
        CachedInterner mods = new CachedInterner(32, 32);
        CachedInterner statuses = new CachedInterner(8, 8);

        stmt.setFetchSize(FETCH_SIZE);
        int row = 0;
        String sql = orderByBeatmap ? LEGACY_VARIANTS_BY_BM_SQL : LEGACY_VARIANTS_BY_ROWID_SQL;
        try (ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                int col = 1;
                variantIds[row] = toUnsignedIntVariantId(rs.getLong(col++));
                int bmCode = beatmaps.intern(rs.getString(col++));
                beatmapCodes[row] = bmCode;
                int setCode = beatmapsets.intern(VariantTable.nonNull(rs.getString(col++)));
                String modStr = rs.getString(col++);
                String normMod = modStr == null ? "NM" : modStr;
                boolean isNm = "NM".equals(normMod);
                modCodes[row] = toUnsignedByteCode(mods.intern(normMod), "mods");

                float hpVal = getFloatOrNaN(rs, col++);
                float csVal = getFloatOrNaN(rs, col++);
                float odVal = getFloatOrNaN(rs, col++);
                float arVal = getFloatOrNaN(rs, col++);
                starRating[row] = getFloatOrNaN(rs, col++);
                int combo = getIntOrNullSentinel(rs, col++);
                float bpmVal = getFloatOrNaN(rs, col++);
                float lenVal = getFloatOrNaN(rs, col++);
                int objCount = rs.getInt(col++);
                pp[row] = getFloatOrNaN(rs, col++);
                ppAim[row] = getFloatOrNaN(rs, col++);
                ppSpeed[row] = getFloatOrNaN(rs, col++);
                ppAcc[row] = getFloatOrNaN(rs, col++);
                ppFlashlight[row] = getFloatOrNaN(rs, col++);
                byte statusCode = toUnsignedByteCode(statuses.intern(VariantTable.nonNull(rs.getString(col++))), STATUS_COLUMN);
                short yearVal = (short) rs.getInt(col);

                bmBuf.putIdentity(bmCode, setCode, statusCode, yearVal, combo, objCount);
                bmBuf.putBaseDifficulty(bmCode, isNm, new BaseStats(hpVal, csVal, odVal, arVal, bpmVal, lenVal));
                row++;
            }
        }

        int beatmapCount = beatmaps.size();
        var columns = new VariantTable.VariantColumns(row)
                .ids(variantIds, beatmapCodes, modCodes)
                .difficulty(starRating)
                .ppColumns(pp, ppAim, ppSpeed, ppAcc, ppFlashlight);
        VariantTable.BeatmapColumns bmCols = bmBuf.toBeatmapColumns(beatmapCount);
        VariantTable.BeatmapDictionaries dicts = loadLegacyBeatmapMetadata(
                stmt, beatmaps, beatmapsets, mods.toArray(), statuses.toArray(), bmCols.lastUpdatedDate, hasDateCol);
        return new LoadedCatalog(columns, bmCols, dicts, beatmaps);
    }

    private static VariantTable.BeatmapDictionaries loadLegacyBeatmapMetadata(
            Statement stmt, IdInterner beatmapIds, IdInterner beatmapsetIds,
            String[] modNames, String[] statusNames, int[] lastUpdatedDate, boolean hasDateCol
    ) throws SQLException {
        MetadataBuffers meta = new MetadataBuffers(beatmapIds.size());
        String sql = hasDateCol
                ? "SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version, last_updated_date FROM beatmaps"
                : "SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version FROM beatmaps";
        try (ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                int code = beatmapIds.lookup(rs.getString(1));
                if (code >= 0) {
                    meta.put(code, rs);
                    if (hasDateCol) {
                        lastUpdatedDate[code] = rs.getInt(6);
                    }
                }
            }
        }
        return meta.toDictionaries(beatmapIds, beatmapsetIds, modNames, statusNames);
    }

    private static LoadedCatalog loadNormalized(
            Statement stmt, int totalRows, boolean hasDateCol, boolean orderByBeatmap
    ) throws SQLException {
        int[] variantIds = new int[totalRows];
        int[] beatmapCodes = new int[totalRows];
        byte[] modCodes = new byte[totalRows];
        float[] starRating = new float[totalRows];
        float[] pp = new float[totalRows];
        float[] ppAim = new float[totalRows];
        float[] ppSpeed = new float[totalRows];
        float[] ppAcc = new float[totalRows];
        float[] ppFlashlight = new float[totalRows];

        IdInterner beatmaps = new IdInterner(Math.max(16, totalRows / 12));
        CachedInterner mods = new CachedInterner(32, 32);

        stmt.setFetchSize(FETCH_SIZE);
        int row = 0;
        String sql = orderByBeatmap ? NORMALIZED_VARIANTS_BY_BM_SQL : NORMALIZED_VARIANTS_BY_ROWID_SQL;
        try (ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                variantIds[row] = toUnsignedIntVariantId(rs.getLong(1));
                beatmapCodes[row] = beatmaps.intern(rs.getString(2));
                String modStr = rs.getString(3);
                modCodes[row] = toUnsignedByteCode(mods.intern(modStr == null ? "NM" : modStr), "mods");
                starRating[row] = getFloatOrNaN(rs, 4);
                pp[row] = getFloatOrNaN(rs, 5);
                ppAim[row] = getFloatOrNaN(rs, 6);
                ppSpeed[row] = getFloatOrNaN(rs, 7);
                ppAcc[row] = getFloatOrNaN(rs, 8);
                ppFlashlight[row] = getFloatOrNaN(rs, 9);
                row++;
            }
        }

        var columns = new VariantTable.VariantColumns(row)
                .ids(variantIds, beatmapCodes, modCodes)
                .difficulty(starRating)
                .ppColumns(pp, ppAim, ppSpeed, ppAcc, ppFlashlight);
        return loadNormalizedBeatmaps(stmt, columns, beatmaps, mods.toArray(), hasDateCol);
    }

    private static LoadedCatalog loadNormalizedBeatmaps(
            Statement stmt, VariantTable.VariantColumns columns,
            IdInterner beatmapIds, String[] modNames, boolean hasDateCol
    ) throws SQLException {
        int beatmapCount = beatmapIds.size();
        MetadataBuffers meta = new MetadataBuffers(beatmapCount);
        IdInterner beatmapsets = new IdInterner(Math.max(16, beatmapCount / 3));
        CachedInterner statuses = new CachedInterner(8, 8);

        int[] beatmapsetCodes = new int[beatmapCount];
        byte[] statusCodes = new byte[beatmapCount];
        short[] year = new short[beatmapCount];
        int[] lastUpdatedDate = new int[beatmapCount];
        int[] maxCombo = filledIntArray(beatmapCount, VariantTable.NULL_INT);
        int[] objectCount = new int[beatmapCount];
        float[] baseHpDrain = filledFloatArray(beatmapCount, Float.NaN);
        float[] baseCircleSize = filledFloatArray(beatmapCount, Float.NaN);
        float[] baseOd = filledFloatArray(beatmapCount, Float.NaN);
        float[] baseAr = filledFloatArray(beatmapCount, Float.NaN);
        float[] baseBpm = filledFloatArray(beatmapCount, Float.NaN);
        float[] baseLengthSeconds = filledFloatArray(beatmapCount, Float.NaN);
        boolean[] seen = new boolean[beatmapCount];

        String sql = hasDateCol
                ? """
                  SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version,
                         beatmapset_id, status, year, max_combo, object_count,
                         hp_drain, circle_size, od, ar, bpm, length_seconds, last_updated_date
                  FROM beatmaps
                  """
                : """
                  SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version,
                         beatmapset_id, status, year, max_combo, object_count,
                         hp_drain, circle_size, od, ar, bpm, length_seconds
                  FROM beatmaps
                  """;

        try (ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                int code = beatmapIds.lookup(rs.getString(1));
                if (code < 0) {
                    continue;
                }
                meta.put(code, rs);
                beatmapsetCodes[code] = beatmapsets.intern(VariantTable.nonNull(rs.getString(6)));
                statusCodes[code] = toUnsignedByteCode(statuses.intern(VariantTable.nonNull(rs.getString(7))), STATUS_COLUMN);
                year[code] = (short) rs.getInt(8);
                maxCombo[code] = getIntOrNullSentinel(rs, 9);
                objectCount[code] = rs.getInt(10);
                baseHpDrain[code] = getFloatOrNaN(rs, 11);
                baseCircleSize[code] = getFloatOrNaN(rs, 12);
                baseOd[code] = getFloatOrNaN(rs, 13);
                baseAr[code] = getFloatOrNaN(rs, 14);
                baseBpm[code] = getFloatOrNaN(rs, 15);
                baseLengthSeconds[code] = getFloatOrNaN(rs, 16);
                if (hasDateCol) {
                    lastUpdatedDate[code] = rs.getInt(17);
                }
                seen[code] = true;
            }
        }
        for (int bm = 0; bm < beatmapCount; bm++) {
            if (!seen[bm]) {
                beatmapsetCodes[bm] = beatmapsets.intern("");
                statusCodes[bm] = toUnsignedByteCode(statuses.intern(""), STATUS_COLUMN);
            }
        }

        var bmCols = new VariantTable.BeatmapColumns()
                .identity(beatmapsetCodes, statusCodes, year, lastUpdatedDate, maxCombo, objectCount)
                .baseStats(baseHpDrain, baseCircleSize, baseOd, baseAr, baseBpm, baseLengthSeconds);
        VariantTable.BeatmapDictionaries dicts = meta.toDictionaries(beatmapIds, beatmapsets, modNames, statuses.toArray());
        return new LoadedCatalog(columns, bmCols, dicts, beatmapIds);
    }

    private record BaseStats(float hp, float cs, float od, float ar, float bpm, float lengthSeconds) {}

    private static final class MetadataBuffers {
        final int[] titleCodes;
        final int[] artistCodes;
        final int[] creatorCodes;
        final int[] versionCodes;
        final CachedInterner titleDict;
        final CachedInterner artistDict;
        final CachedInterner creatorDict;
        final CachedInterner versionDict;

        MetadataBuffers(int beatmapCount) {
            this.titleCodes = new int[beatmapCount];
            this.artistCodes = new int[beatmapCount];
            this.creatorCodes = new int[beatmapCount];
            this.versionCodes = new int[beatmapCount];
            this.titleDict = newDict(beatmapCount / 3);
            this.artistDict = newDict(beatmapCount / 8);
            this.creatorDict = newDict(beatmapCount / 8);
            this.versionDict = newDict(beatmapCount / 4);
        }

        private static CachedInterner newDict(int capacity) {
            int cap = Math.max(16, capacity);
            CachedInterner dict = new CachedInterner(cap, cap);
            dict.intern(""); // Reserve code 0 = "" for beatmaps missing metadata rows.
            return dict;
        }

        void put(int code, ResultSet rs) throws SQLException {
            titleCodes[code] = titleDict.intern(VariantTable.nonNull(rs.getString(2)));
            artistCodes[code] = artistDict.intern(VariantTable.nonNull(rs.getString(3)));
            creatorCodes[code] = creatorDict.intern(VariantTable.nonNull(rs.getString(4)));
            versionCodes[code] = versionDict.intern(VariantTable.nonNull(rs.getString(5)));
        }

        VariantTable.BeatmapDictionaries toDictionaries(
                IdInterner beatmapIds, IdInterner beatmapsetIds, String[] modNames, String[] statusNames
        ) {
            return new VariantTable.BeatmapDictionaries()
                    .ids(beatmapIds.toIntArray(), beatmapIds.intMap, beatmapsetIds.toIntArray(), modNames, statusNames)
                    .metadata(
                            new VariantTable.StringColumn(titleDict.toArray(), titleCodes),
                            new VariantTable.StringColumn(artistDict.toArray(), artistCodes),
                            new VariantTable.StringColumn(creatorDict.toArray(), creatorCodes),
                            new VariantTable.StringColumn(versionDict.toArray(), versionCodes));
        }
    }

    private static final class BeatmapColumnsBuffer {
        private int[] beatmapsetCodes;
        private byte[] statusCodes;
        private short[] year;
        private int[] maxCombo;
        private int[] objectCount;
        private float[] baseHpDrain;
        private float[] baseCircleSize;
        private float[] baseOd;
        private float[] baseAr;
        private float[] baseBpm;
        private float[] baseLengthSeconds;
        private boolean[] seen;
        private boolean[] hasNmBase;

        BeatmapColumnsBuffer(int initialCapacity) {
            int cap = Math.max(16, initialCapacity);
            this.beatmapsetCodes = new int[cap];
            this.statusCodes = new byte[cap];
            this.year = new short[cap];
            this.maxCombo = new int[cap];
            this.objectCount = new int[cap];
            this.baseHpDrain = new float[cap];
            this.baseCircleSize = new float[cap];
            this.baseOd = new float[cap];
            this.baseAr = new float[cap];
            this.baseBpm = new float[cap];
            this.baseLengthSeconds = new float[cap];
            this.seen = new boolean[cap];
            this.hasNmBase = new boolean[cap];
        }

        void putIdentity(int bmCode, int setCode, byte statusCode, short yearVal, int combo, int objCount) {
            ensureCapacity(bmCode);
            if (!seen[bmCode]) {
                beatmapsetCodes[bmCode] = setCode;
                statusCodes[bmCode] = statusCode;
                year[bmCode] = yearVal;
                maxCombo[bmCode] = combo;
                objectCount[bmCode] = objCount;
            }
        }

        void putBaseDifficulty(int bmCode, boolean isNm, BaseStats stats) {
            ensureCapacity(bmCode);
            if (!seen[bmCode] || (isNm && !hasNmBase[bmCode])) {
                baseHpDrain[bmCode] = stats.hp();
                baseCircleSize[bmCode] = stats.cs();
                baseOd[bmCode] = stats.od();
                baseAr[bmCode] = stats.ar();
                baseBpm[bmCode] = stats.bpm();
                baseLengthSeconds[bmCode] = stats.lengthSeconds();
                seen[bmCode] = true;
                if (isNm) {
                    hasNmBase[bmCode] = true;
                }
            }
        }

        private void ensureCapacity(int bmCode) {
            if (bmCode >= beatmapsetCodes.length) {
                grow(Math.max(bmCode + 1, beatmapsetCodes.length + (beatmapsetCodes.length >>> 1)));
            }
        }

        private void grow(int newCap) {
            beatmapsetCodes = Arrays.copyOf(beatmapsetCodes, newCap);
            statusCodes = Arrays.copyOf(statusCodes, newCap);
            year = Arrays.copyOf(year, newCap);
            maxCombo = Arrays.copyOf(maxCombo, newCap);
            objectCount = Arrays.copyOf(objectCount, newCap);
            baseHpDrain = Arrays.copyOf(baseHpDrain, newCap);
            baseCircleSize = Arrays.copyOf(baseCircleSize, newCap);
            baseOd = Arrays.copyOf(baseOd, newCap);
            baseAr = Arrays.copyOf(baseAr, newCap);
            baseBpm = Arrays.copyOf(baseBpm, newCap);
            baseLengthSeconds = Arrays.copyOf(baseLengthSeconds, newCap);
            seen = Arrays.copyOf(seen, newCap);
            hasNmBase = Arrays.copyOf(hasNmBase, newCap);
        }

        VariantTable.BeatmapColumns toBeatmapColumns(int beatmapCount) {
            return new VariantTable.BeatmapColumns()
                    .identity(
                            Arrays.copyOf(beatmapsetCodes, beatmapCount),
                            Arrays.copyOf(statusCodes, beatmapCount),
                            Arrays.copyOf(year, beatmapCount),
                            new int[beatmapCount],
                            Arrays.copyOf(maxCombo, beatmapCount),
                            Arrays.copyOf(objectCount, beatmapCount))
                    .baseStats(
                            Arrays.copyOf(baseHpDrain, beatmapCount),
                            Arrays.copyOf(baseCircleSize, beatmapCount),
                            Arrays.copyOf(baseOd, beatmapCount),
                            Arrays.copyOf(baseAr, beatmapCount),
                            Arrays.copyOf(baseBpm, beatmapCount),
                            Arrays.copyOf(baseLengthSeconds, beatmapCount));
        }
    }

    private static VariantTable.NmPredictionColumns loadNmPredictions(
            Statement stmt, IdInterner beatmapIds, int beatmapCount
    ) throws SQLException {
        float[] nmPredictions = new float[beatmapCount * NM_CATEGORY_COUNT];
        boolean[] hasPrediction = new boolean[beatmapCount];
        boolean[] hasComplete = new boolean[beatmapCount];

        try (ResultSet rs = stmt.executeQuery("""
                SELECT CAST(bv.beatmap_id AS TEXT), vp.nm1, vp.nm2, vp.nm3, vp.nm4, vp.nm5
                FROM beatmap_variants bv
                JOIN variant_predictions vp ON vp.variant_id = bv.variant_id
                WHERE bv.mods = 'NM'
                """)) {
            while (rs.next()) {
                int code = beatmapIds.lookup(rs.getString(1));
                if (code < 0) {
                    continue;
                }
                boolean complete = true;
                int base = code * NM_CATEGORY_COUNT;
                for (int i = 0; i < NM_CATEGORY_COUNT; i++) {
                    double value = rs.getDouble(i + 2);
                    if (rs.wasNull()) {
                        complete = false;
                    } else {
                        nmPredictions[base + i] = (float) value;
                    }
                }
                hasPrediction[code] = true;
                hasComplete[code] = complete;
            }
        }
        return new VariantTable.NmPredictionColumns(nmPredictions, hasPrediction, hasComplete);
    }

    private static final class IdInterner {
        final IntIntMap intMap;
        private int[] intValues;
        private int size;
        private int emptyCode = -1;
        private String lastRaw;
        private int lastCode = -1;

        IdInterner(int expectedCapacity) {
            int cap = Math.max(16, expectedCapacity);
            this.intMap = new IntIntMap(cap);
            this.intValues = new int[cap];
        }

        int intern(String raw) {
            String value = VariantTable.nonNull(raw);
            if (value.equals(lastRaw)) {
                return lastCode;
            }
            int parsed = VariantTable.parseNonNegativeInt(value);
            int code = parsed >= 0 ? internInt(parsed) : internEmpty();
            lastRaw = value;
            lastCode = code;
            return code;
        }

        int lookup(String raw) {
            int parsed = VariantTable.parseNonNegativeInt(raw);
            return parsed >= 0 ? intMap.getOrDefault(parsed, -1) : -1;
        }

        private int internInt(int parsed) {
            int existing = intMap.getOrDefault(parsed, -1);
            if (existing >= 0) {
                return existing;
            }
            int code = append(parsed);
            intMap.put(parsed, code);
            return code;
        }

        private int internEmpty() {
            if (emptyCode < 0) {
                emptyCode = append(VariantTable.NULL_INT);
            }
            return emptyCode;
        }

        private int append(int value) {
            int code = size++;
            if (code >= intValues.length) {
                intValues = Arrays.copyOf(intValues, Math.max(code + 1, intValues.length + (intValues.length >>> 1)));
            }
            intValues[code] = value;
            return code;
        }

        int size() {
            return size;
        }

        int[] toIntArray() {
            return Arrays.copyOf(intValues, size);
        }
    }

    private static final class CachedInterner {
        private final Map<String, Integer> map;
        private final List<String> list;
        private String lastValue;
        private int lastCode = -1;

        CachedInterner(int mapCapacity, int listCapacity) {
            this.map = HashMap.newHashMap(mapCapacity);
            this.list = new ArrayList<>(listCapacity);
        }

        int intern(String value) {
            if (value != null && value.equals(lastValue)) {
                return lastCode;
            }
            Integer existing = map.get(value);
            int code = existing != null ? existing : list.size();
            if (existing == null) {
                map.put(value, code);
                list.add(value);
            }
            lastValue = value;
            lastCode = code;
            return code;
        }

        String[] toArray() {
            return list.toArray(String[]::new);
        }
    }

    private static int[] filledIntArray(int len, int val) {
        int[] arr = new int[len];
        Arrays.fill(arr, val);
        return arr;
    }

    private static float[] filledFloatArray(int len, float val) {
        float[] arr = new float[len];
        Arrays.fill(arr, val);
        return arr;
    }

    private static int getIntOrNullSentinel(ResultSet rs, int col) throws SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? VariantTable.NULL_INT : val;
    }

    private static int toUnsignedIntVariantId(long id) {
        if (id < 0L || id > 0xFFFFFFFFL) {
            throw new IllegalStateException("variant_id out of unsigned 32-bit range: " + id);
        }
        return (int) id;
    }

    private static byte toUnsignedByteCode(int code, String columnName) {
        if (code < 0 || code > 255) {
            throw new IllegalStateException("Dictionary overflow for " + columnName + ": " + code);
        }
        return (byte) code;
    }

    private static float getFloatOrNaN(ResultSet rs, int col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? Float.NaN : (float) v;
    }
}
