package com.recommendosu.backend.catalog;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cold SQLite loader that scans {@code beatmap_variants}, {@code beatmaps}, and
 * {@code variant_predictions} read-only into {@link VariantTable}'s primitive columnar arrays.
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
            int beatmapCount = variants.beatmapIds.length;

            VariantTable.BeatmapDictionaries dicts =
                    loadBeatmapMetadata(stmt, variants, beatmapCount);
            VariantTable.NmPredictionColumns predictions =
                    loadNmPredictions(stmt, variants.beatmapCodeById, beatmapCount);

            VariantTable table = VariantTable.fromSqlite(variants.columns, dicts, predictions);
            if (log.isInfoEnabled()) {
                log.info("Loaded {} variants ({} beatmaps) into primitive columns from SQLite in {}s",
                        variants.columns.rowCount, beatmapCount,
                        String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
            }
            return table;
        }
    }

    private static final class LoadedVariants {
        final VariantTable.VariantColumns columns;
        final String[] beatmapIds;
        final String[] beatmapsetIds;
        final String[] modNames;
        final String[] statusNames;
        final Map<String, Integer> beatmapCodeById;

        LoadedVariants(
                VariantTable.VariantColumns columns,
                String[] beatmapIds, String[] beatmapsetIds, String[] modNames, String[] statusNames,
                Map<String, Integer> beatmapCodeById
        ) {
            this.columns = columns;
            this.beatmapIds = beatmapIds;
            this.beatmapsetIds = beatmapsetIds;
            this.modNames = modNames;
            this.statusNames = statusNames;
            this.beatmapCodeById = beatmapCodeById;
        }
    }

    private static LoadedVariants loadVariants(Statement stmt, int totalRows) throws SQLException {
        long[] variantIds = new long[totalRows];
        int[] beatmapCodes = new int[totalRows];
        int[] beatmapsetCodes = new int[totalRows];
        int[] maxCombo = new int[totalRows];
        int[] objectCount = new int[totalRows];
        byte[] modCodes = new byte[totalRows];
        byte[] statusCodes = new byte[totalRows];
        short[] year = new short[totalRows];
        float[] hpDrain = new float[totalRows];
        float[] circleSize = new float[totalRows];
        float[] od = new float[totalRows];
        float[] ar = new float[totalRows];
        float[] starRating = new float[totalRows];
        float[] bpm = new float[totalRows];
        float[] lengthSeconds = new float[totalRows];
        float[] pp = new float[totalRows];
        float[] ppAim = new float[totalRows];
        float[] ppSpeed = new float[totalRows];
        float[] ppAcc = new float[totalRows];
        float[] ppFlashlight = new float[totalRows];

        // ~20 variants/beatmap and ~2-3 beatmaps/set; last-seen interning skips ~95% of map lookups.
        CachedInterner beatmaps = new CachedInterner(Math.max(16, totalRows / 12), Math.max(16, totalRows / 15));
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
                variantIds[row] = rs.getLong(col++);
                beatmapCodes[row] = beatmaps.intern(rs.getString(col++));
                beatmapsetCodes[row] = beatmapsets.intern(VariantTable.nonNull(rs.getString(col++)));
                String modStr = rs.getString(col++);
                modCodes[row] = toUnsignedByteCode(mods.intern(modStr == null ? "NM" : modStr), "mods");

                hpDrain[row] = getFloatOrNaN(rs, col++);
                circleSize[row] = getFloatOrNaN(rs, col++);
                od[row] = getFloatOrNaN(rs, col++);
                ar[row] = getFloatOrNaN(rs, col++);
                starRating[row] = getFloatOrNaN(rs, col++);
                int comboVal = rs.getInt(col++);
                maxCombo[row] = rs.wasNull() ? VariantTable.NULL_INT : comboVal;
                bpm[row] = getFloatOrNaN(rs, col++);
                lengthSeconds[row] = getFloatOrNaN(rs, col++);
                objectCount[row] = rs.getInt(col++);
                pp[row] = getFloatOrNaN(rs, col++);
                ppAim[row] = getFloatOrNaN(rs, col++);
                ppSpeed[row] = getFloatOrNaN(rs, col++);
                ppAcc[row] = getFloatOrNaN(rs, col++);
                ppFlashlight[row] = getFloatOrNaN(rs, col++);
                statusCodes[row] = toUnsignedByteCode(statuses.intern(VariantTable.nonNull(rs.getString(col++))), "status");
                year[row] = (short) rs.getInt(col);
                row++;
            }
        }

        var columns = VariantTable.VariantColumns.builder(row)
                .ids(variantIds, beatmapCodes, beatmapsetCodes, modCodes, statusCodes, year)
                .difficulty(hpDrain, circleSize, od, ar, starRating)
                .rhythm(maxCombo, bpm, lengthSeconds, objectCount)
                .pp(pp, ppAim, ppSpeed, ppAcc, ppFlashlight)
                .build();
        return new LoadedVariants(
                columns, beatmaps.toArray(), beatmapsets.toArray(), mods.toArray(), statuses.toArray(), beatmaps.map);
    }

    private static VariantTable.BeatmapDictionaries loadBeatmapMetadata(
            Statement stmt, LoadedVariants variants, int beatmapCount
    ) throws SQLException {
        String[] titles = new String[beatmapCount];
        String[] artists = new String[beatmapCount];
        String[] creators = new String[beatmapCount];
        String[] versions = new String[beatmapCount];

        try (ResultSet rs = stmt.executeQuery(
                "SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version FROM beatmaps")) {
            while (rs.next()) {
                Integer code = variants.beatmapCodeById.get(rs.getString(1));
                if (code != null) {
                    titles[code] = VariantTable.nonNull(rs.getString(2));
                    artists[code] = VariantTable.nonNull(rs.getString(3));
                    creators[code] = VariantTable.nonNull(rs.getString(4));
                    versions[code] = VariantTable.nonNull(rs.getString(5));
                }
            }
        }
        return VariantTable.BeatmapDictionaries.builder()
                .codes(variants.beatmapIds, variants.beatmapsetIds, variants.modNames, variants.statusNames, Map.copyOf(variants.beatmapCodeById))
                .metadata(titles, artists, creators, versions)
                .build();
    }

    private static VariantTable.NmPredictionColumns loadNmPredictions(
            Statement stmt, Map<String, Integer> beatmapCodeById, int beatmapCount
    ) throws SQLException {
        double[][] nmPredictions = new double[beatmapCount][NM_CATEGORY_COUNT];
        boolean[] hasPrediction = new boolean[beatmapCount];
        boolean[] hasComplete = new boolean[beatmapCount];

        try (ResultSet rs = stmt.executeQuery("""
                SELECT CAST(bv.beatmap_id AS TEXT), vp.nm1, vp.nm2, vp.nm3, vp.nm4, vp.nm5
                FROM beatmap_variants bv
                JOIN variant_predictions vp ON vp.variant_id = bv.variant_id
                WHERE bv.mods = 'NM'
                """)) {
            while (rs.next()) {
                Integer code = beatmapCodeById.get(rs.getString(1));
                if (code == null) {
                    continue;
                }
                boolean complete = true;
                for (int i = 0; i < NM_CATEGORY_COUNT; i++) {
                    double value = rs.getDouble(i + 2);
                    if (rs.wasNull()) {
                        complete = false;
                    } else {
                        nmPredictions[code][i] = value;
                    }
                }
                hasPrediction[code] = true;
                hasComplete[code] = complete;
            }
        }
        return new VariantTable.NmPredictionColumns(nmPredictions, hasPrediction, hasComplete);
    }

    /** Dictionary interner with a 1-element last-seen cache for clustered column scans. */
    private static final class CachedInterner {
        final Map<String, Integer> map;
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
