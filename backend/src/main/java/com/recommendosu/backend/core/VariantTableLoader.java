package com.recommendosu.backend.core;

import com.recommendosu.shared.Mods;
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
 * Cold SQLite loader that scans {@code beatmap_variants}, {@code beatmaps}, and
 * {@code variant_predictions} read-only into {@link VariantTable}'s compact columnar arrays.
 */
final class VariantTableLoader {
    private static final Logger log = LoggerFactory.getLogger(VariantTableLoader.class);
    private static final int FETCH_SIZE = 65_536;
    private static final int NM_CATEGORY_COUNT = Mods.NM_LABELS.size();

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
            LoadedVariants variants = loadVariants(stmt, totalRows);
            int beatmapCount = variants.beatmapIdIndex().size();

            VariantTable.BeatmapDictionaries dicts = loadBeatmapMetadata(stmt, variants, beatmapCount);
            VariantTable.NmPredictionColumns predictions = loadNmPredictions(stmt, variants.beatmapIdIndex(), beatmapCount);

            VariantTable table = VariantTable.fromSqlite(variants.columns(), variants.beatmapColumns(), dicts, predictions);
            log.info("Loaded {} variants ({} beatmaps, derivedStats=0x{}) from SQLite in {}s",
                    variants.columns().rowCount(), beatmapCount,
                    Integer.toHexString(variants.columns().derivedStatMask()),
                    String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
            return table;
        }
    }

    private record LoadedVariants(
            VariantTable.VariantColumns columns,
            VariantTable.BeatmapColumns beatmapColumns,
            BeatmapIdIndex beatmapIdIndex,
            String[] beatmapsetIds, String[] modNames, String[] statusNames
    ) {}

    private static LoadedVariants loadVariants(Statement stmt, int totalRows) throws SQLException {
        int[] variantIdsInt = new int[totalRows];
        long[] variantIdsLong = null;
        int[] beatmapCodes = new int[totalRows];
        byte[] modCodes = new byte[totalRows];
        float[] hpDrain = new float[totalRows], circleSize = new float[totalRows];
        float[] od = new float[totalRows], ar = new float[totalRows], starRating = new float[totalRows];
        float[] bpm = new float[totalRows], lengthSeconds = new float[totalRows];
        float[] pp = new float[totalRows], ppAim = new float[totalRows], ppSpeed = new float[totalRows];
        float[] ppAcc = new float[totalRows], ppFlashlight = new float[totalRows];

        int bmCap = Math.max(16, totalRows / 15);
        int[] bmSetCodes = new int[bmCap], bmMaxCombo = new int[bmCap], bmObjectCount = new int[bmCap];
        byte[] bmStatusCodes = new byte[bmCap];
        short[] bmYear = new short[bmCap];

        // ~20 variants/beatmap and ~2-3 beatmaps/set; last-seen interning skips ~95% of map lookups.
        CachedInterner beatmaps = new CachedInterner(Math.max(16, totalRows / 12), bmCap);
        CachedInterner beatmapsets = new CachedInterner(Math.max(16, totalRows / 30), Math.max(16, totalRows / 40));
        CachedInterner mods = new CachedInterner(32, 32);
        CachedInterner statuses = new CachedInterner(8, 8);

        stmt.setFetchSize(FETCH_SIZE);
        int row = 0;
        try (ResultSet rs = stmt.executeQuery("""
                SELECT variant_id, CAST(beatmap_id AS TEXT), beatmapset_id, mods,
                       hp_drain, circle_size, od, ar, star_rating, max_combo,
                       bpm, length_seconds, object_count, pp, pp_aim, pp_speed,
                       pp_acc, pp_flashlight, status, year
                FROM beatmap_variants
                ORDER BY rowid
                """)) {
            while (rs.next()) {
                int col = 1;
                long vid = rs.getLong(col++);
                if (variantIdsLong == null && (vid < 0 || vid > Integer.MAX_VALUE)) {
                    variantIdsLong = widenToLong(variantIdsInt, row, totalRows);
                    variantIdsInt = null;
                }
                if (variantIdsInt != null) {
                    variantIdsInt[row] = (int) vid;
                } else {
                    variantIdsLong[row] = vid;
                }

                int bmCode = beatmaps.intern(rs.getString(col++));
                beatmapCodes[row] = bmCode;
                if (bmCode >= bmSetCodes.length) {
                    int newCap = Math.max(bmCode + 1, bmSetCodes.length << 1);
                    bmSetCodes = Arrays.copyOf(bmSetCodes, newCap);
                    bmMaxCombo = Arrays.copyOf(bmMaxCombo, newCap);
                    bmObjectCount = Arrays.copyOf(bmObjectCount, newCap);
                    bmStatusCodes = Arrays.copyOf(bmStatusCodes, newCap);
                    bmYear = Arrays.copyOf(bmYear, newCap);
                }

                bmSetCodes[bmCode] = beatmapsets.intern(VariantTable.nonNull(rs.getString(col++)));
                String modStr = rs.getString(col++);
                modCodes[row] = toUnsignedByteCode(mods.intern(modStr == null ? "NM" : modStr), "mods");

                hpDrain[row] = getFloatOrNaN(rs, col++);
                circleSize[row] = getFloatOrNaN(rs, col++);
                od[row] = getFloatOrNaN(rs, col++);
                ar[row] = getFloatOrNaN(rs, col++);
                starRating[row] = getFloatOrNaN(rs, col++);
                int comboVal = rs.getInt(col++);
                bmMaxCombo[bmCode] = rs.wasNull() ? VariantTable.NULL_INT : comboVal;
                bpm[row] = getFloatOrNaN(rs, col++);
                lengthSeconds[row] = getFloatOrNaN(rs, col++);
                bmObjectCount[bmCode] = rs.getInt(col++);
                pp[row] = getFloatOrNaN(rs, col++);
                ppAim[row] = getFloatOrNaN(rs, col++);
                ppSpeed[row] = getFloatOrNaN(rs, col++);
                ppAcc[row] = getFloatOrNaN(rs, col++);
                ppFlashlight[row] = getFloatOrNaN(rs, col++);
                bmStatusCodes[bmCode] = toUnsignedByteCode(statuses.intern(VariantTable.nonNull(rs.getString(col++))), "status");
                bmYear[bmCode] = (short) rs.getInt(col);
                row++;
            }
        }

        String[] beatmapIdStrings = beatmaps.toArray();
        int beatmapCount = beatmapIdStrings.length;
        String[] modNames = mods.toArray();
        byte[] modFlags = ModStatFormulas.buildModFlags(modNames);
        int[] nmRows = buildNmRowIndex(row, beatmapCount, modNames, modCodes, beatmapCodes);

        // Extract NM pp components so ContentSimilarity never needs to touch cold per-variant pp arrays.
        float[] nmPpAim = extractNmColumn(ppAim, nmRows);
        float[] nmPpSpeed = extractNmColumn(ppSpeed, nmRows);
        float[] nmPpAcc = extractNmColumn(ppAcc, nmRows);

        // Compress any mod-scaled stat that matches osu!'s exact formula to a per-beatmap NM base array.
        int derivedMask = 0;
        float[] baseHp = extractNmColumn(hpDrain, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_HP, hpDrain, baseHp, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_HP;
            hpDrain = null;
        } else {
            baseHp = null;
        }
        float[] baseCs = extractNmColumn(circleSize, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_CS, circleSize, baseCs, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_CS;
            circleSize = null;
        } else {
            baseCs = null;
        }
        float[] baseOd = extractNmColumn(od, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_OD, od, baseOd, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_OD;
            od = null;
        } else {
            baseOd = null;
        }
        float[] baseAr = extractNmColumn(ar, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_AR, ar, baseAr, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_AR;
            ar = null;
        } else {
            baseAr = null;
        }
        float[] baseBpm = extractNmColumn(bpm, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_BPM, bpm, baseBpm, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_BPM;
            bpm = null;
        } else {
            baseBpm = null;
        }
        float[] baseLength = extractNmColumn(lengthSeconds, nmRows);
        if (ModStatFormulas.matchesFormula(ModStatFormulas.DERIVED_LENGTH, lengthSeconds, baseLength, beatmapCodes, modCodes, modFlags)) {
            derivedMask |= ModStatFormulas.DERIVED_LENGTH;
            lengthSeconds = null;
        } else {
            baseLength = null;
        }

        var columns = new VariantTable.VariantColumns(
                row, variantIdsInt, variantIdsLong, beatmapCodes, modCodes, starRating, pp, derivedMask,
                baseHp, baseCs, baseOd, baseAr, baseBpm, baseLength,
                hpDrain, circleSize, od, ar, bpm, lengthSeconds,
                null, ppAim, ppSpeed, ppAcc, ppFlashlight);
        var bmCols = new VariantTable.BeatmapColumns(
                Arrays.copyOf(bmSetCodes, beatmapCount),
                Arrays.copyOf(bmStatusCodes, beatmapCount),
                Arrays.copyOf(bmYear, beatmapCount),
                Arrays.copyOf(bmMaxCombo, beatmapCount),
                Arrays.copyOf(bmObjectCount, beatmapCount),
                nmRows, nmPpAim, nmPpSpeed, nmPpAcc);
        return new LoadedVariants(
                columns, bmCols, BeatmapIdIndex.fromStrings(beatmapIdStrings),
                beatmapsets.toArray(), modNames, statuses.toArray());
    }

    private static VariantTable.BeatmapDictionaries loadBeatmapMetadata(
            Statement stmt, LoadedVariants variants, int beatmapCount
    ) throws SQLException {
        String[] titles = new String[beatmapCount], artists = new String[beatmapCount];
        String[] creators = new String[beatmapCount], versions = new String[beatmapCount];
        Map<String, String> internPool = new HashMap<>(Math.max(64, beatmapCount));

        try (ResultSet rs = stmt.executeQuery(
                "SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version FROM beatmaps")) {
            while (rs.next()) {
                int code = variants.beatmapIdIndex().codeOf(rs.getString(1));
                if (code >= 0) {
                    titles[code] = intern(internPool, rs.getString(2));
                    artists[code] = intern(internPool, rs.getString(3));
                    creators[code] = intern(internPool, rs.getString(4));
                    versions[code] = intern(internPool, rs.getString(5));
                }
            }
        }
        return new VariantTable.BeatmapDictionaries(
                variants.beatmapIdIndex(), variants.beatmapsetIds(), variants.modNames(), variants.statusNames(),
                titles, artists, creators, versions);
    }

    private static VariantTable.NmPredictionColumns loadNmPredictions(
            Statement stmt, BeatmapIdIndex beatmapIdIndex, int beatmapCount
    ) throws SQLException {
        float[] nmPredictions = new float[beatmapCount * NM_CATEGORY_COUNT];
        boolean[] hasPrediction = new boolean[beatmapCount], hasComplete = new boolean[beatmapCount];

        try (ResultSet rs = stmt.executeQuery("""
                SELECT CAST(bv.beatmap_id AS TEXT), vp.nm1, vp.nm2, vp.nm3, vp.nm4, vp.nm5
                FROM beatmap_variants bv
                JOIN variant_predictions vp ON vp.variant_id = bv.variant_id
                WHERE bv.mods = 'NM'
                """)) {
            while (rs.next()) {
                int code = beatmapIdIndex.codeOf(rs.getString(1));
                if (code < 0) {
                    continue;
                }
                boolean complete = true;
                int base = code * NM_CATEGORY_COUNT;
                for (int i = 0; i < NM_CATEGORY_COUNT; i++) {
                    float value = rs.getFloat(i + 2);
                    if (rs.wasNull()) {
                        complete = false;
                    } else {
                        nmPredictions[base + i] = value;
                    }
                }
                hasPrediction[code] = true;
                hasComplete[code] = complete;
            }
        }
        return new VariantTable.NmPredictionColumns(nmPredictions, hasPrediction, hasComplete);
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

    private static float[] extractNmColumn(float[] full, int[] nmRows) {
        float[] base = new float[nmRows.length];
        for (int bm = 0; bm < nmRows.length; bm++) {
            int row = nmRows[bm];
            base[bm] = row >= 0 ? full[row] : Float.NaN;
        }
        return base;
    }

    private static long[] widenToLong(int[] ints, int filled, int totalRows) {
        long[] longs = new long[totalRows];
        for (int i = 0; i < filled; i++) {
            longs[i] = ints[i];
        }
        return longs;
    }

    private static String intern(Map<String, String> pool, String raw) {
        String s = VariantTable.nonNull(raw);
        return s.isEmpty() ? "" : pool.computeIfAbsent(s, k -> k);
    }

    /** Dictionary interner with a 1-element last-seen cache for clustered column scans. */
    private static final class CachedInterner {
        private final Map<String, Integer> map;
        private final List<String> list;
        private String lastValue;
        private int lastCode = -1;

        CachedInterner(int mapCapacity, int listCapacity) {
            this.map = new HashMap<>(mapCapacity);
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

    private static byte toUnsignedByteCode(int code, String columnName) {
        if (code < 0 || code > 255) {
            throw new IllegalStateException("Dictionary overflow for " + columnName + ": " + code);
        }
        return (byte) code;
    }

    private static float getFloatOrNaN(ResultSet rs, int col) throws SQLException {
        float value = rs.getFloat(col);
        return rs.wasNull() ? Float.NaN : value;
    }
}
