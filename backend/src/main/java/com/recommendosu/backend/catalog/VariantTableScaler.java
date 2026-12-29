package com.recommendosu.backend.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Replicates a {@link VariantTable} by an integer factor for offline load benchmarking,
 * preserving copy 0 beatmap IDs for real player score matching and optionally populating
 * scaled beatmap labels/statuses from {@code ingest_state.db}.
 */
public final class VariantTableScaler {
    private static final Logger log = LoggerFactory.getLogger(VariantTableScaler.class);
    private static final String[] SIM_STATUSES = {"ranked", "loved", "graveyard", "wip", "pending", "qualified"};
    private static final Map<String, Byte> SIM_STATUS_BY_NAME = Map.of(
            "ranked", (byte) 0,
            "loved", (byte) 1,
            "graveyard", (byte) 2,
            "wip", (byte) 3,
            "pending", (byte) 4,
            "qualified", (byte) 5
    );

    private VariantTableScaler() {}

    private record SetMetadata(String title, String artist, String creator, byte statusCode) {}

    /**
     * Scales {@code base} by {@code factor}. When {@code stateDbPath} points to an existing
     * {@code ingest_state.db}, synthetic copies draw real titles, artists, creators, and statuses from it.
     */
    public static VariantTable scale(VariantTable base, int factor, Path stateDbPath) {
        if (factor <= 1) {
            return base;
        }
        List<SetMetadata> realMeta = loadSetMetadata(stateDbPath);
        ScaledBuffers buf = new ScaledBuffers(base, factor);
        byte[] statusRemap = buildStatusRemap(base.statusNames);
        for (int f = 0; f < factor; f++) {
            buf.appendCopy(base, f, statusRemap, realMeta);
        }
        return buf.toVariantTable(base);
    }

    private static final class ScaledBuffers {
        final int totalRows;
        final int totalBms;
        final int[] variantIds;
        final int[] beatmapCodes;
        final byte[] modCodes;
        final float[] starRating;
        final float[] pp;
        final float[] ppAim;
        final float[] ppSpeed;
        final float[] ppAcc;
        final float[] flPp;
        final int[] beatmapsetCodes;
        final byte[] statusCodes;
        final short[] year;
        final int[] lastUpdatedDate;
        final int[] maxCombo;
        final int[] objectCount;
        final float[] baseHp;
        final float[] baseCs;
        final float[] baseOd;
        final float[] baseAr;
        final float[] baseBpm;
        final float[] baseLen;
        final float[] nmPreds;
        final boolean[] hasPred;
        final boolean[] hasComplete;
        final int[] beatmapIdInts;
        final int[] beatmapsetIdInts;
        final IntIntMap bmIntMap;
        final String[] titles;
        final String[] artists;
        final String[] creators;
        final int[] versionCodes;

        ScaledBuffers(VariantTable base, int factor) {
            this.totalRows = base.rowCount * factor;
            this.totalBms = base.beatmapCount * factor;
            int totalSets = base.beatmapsetCount() * factor;

            this.variantIds = new int[totalRows];
            this.beatmapCodes = new int[totalRows];
            this.modCodes = new byte[totalRows];
            this.starRating = new float[totalRows];
            this.pp = new float[totalRows];
            this.ppAim = new float[totalRows];
            this.ppSpeed = new float[totalRows];
            this.ppAcc = new float[totalRows];
            this.flPp = new float[totalBms * base.flashlightPp.flModCount];

            this.beatmapsetCodes = new int[totalBms];
            this.statusCodes = new byte[totalBms];
            this.year = new short[totalBms];
            this.lastUpdatedDate = new int[totalBms];
            this.maxCombo = new int[totalBms];
            this.objectCount = new int[totalBms];
            this.baseHp = new float[totalBms];
            this.baseCs = new float[totalBms];
            this.baseOd = new float[totalBms];
            this.baseAr = new float[totalBms];
            this.baseBpm = new float[totalBms];
            this.baseLen = new float[totalBms];
            this.nmPreds = new float[totalBms * VariantTable.NM_CATEGORY_COUNT];
            this.hasPred = new boolean[totalBms];
            this.hasComplete = new boolean[totalBms];

            this.beatmapIdInts = new int[totalBms];
            this.beatmapsetIdInts = new int[totalSets];
            this.bmIntMap = new IntIntMap(totalBms);
            this.titles = new String[totalBms];
            this.artists = new String[totalBms];
            this.creators = new String[totalBms];
            this.versionCodes = new int[totalBms];
        }

        void appendCopy(VariantTable base, int copyIdx, byte[] statusRemap, List<SetMetadata> realMeta) {
            int bmOff = copyIdx * base.beatmapCount;
            int setOff = copyIdx * base.beatmapsetCount();
            int rowOff = copyIdx * base.rowCount;
            copyBeatmaps(base, copyIdx, bmOff, setOff, statusRemap, realMeta);
            copyBeatmapPrimitives(base, bmOff);
            copyVariants(base, copyIdx, rowOff, bmOff);
        }

        private void copyBeatmaps(
                VariantTable base, int copyIdx, int bmOff, int setOff, byte[] statusRemap, List<SetMetadata> realMeta
        ) {
            int baseSetCount = base.beatmapsetCount();
            for (int s = 0; s < baseSetCount; s++) {
                beatmapsetIdInts[setOff + s] = copyIdx == 0 ? base.beatmapsetIdInts[s] : 3_000_000 + setOff + s;
            }
            int metaSize = realMeta.size();
            for (int b = 0; b < base.beatmapCount; b++) {
                int nb = bmOff + b;
                int id = copyIdx == 0 ? base.beatmapIdInts[b] : 10_000_000 + nb;
                beatmapIdInts[nb] = id;
                if (id != VariantTable.NULL_INT) {
                    bmIntMap.put(id, nb);
                }
                beatmapsetCodes[nb] = setOff + base.beatmapsetCodes[b];
                versionCodes[nb] = base.versions.codes[b];
                assignBeatmapLabels(base, b, nb, copyIdx, statusRemap, realMeta, metaSize);
            }
        }

        private void assignBeatmapLabels(
                VariantTable base, int srcBm, int dstBm, int copyIdx,
                byte[] statusRemap, List<SetMetadata> realMeta, int metaSize
        ) {
            if (copyIdx == 0) {
                titles[dstBm] = base.title(srcBm);
                artists[dstBm] = base.artist(srcBm);
                creators[dstBm] = base.creator(srcBm);
                statusCodes[dstBm] = statusRemap[Byte.toUnsignedInt(base.statusCodes[srcBm])];
            } else if (metaSize > 0) {
                SetMetadata m = realMeta.get(dstBm % metaSize);
                titles[dstBm] = m.title();
                artists[dstBm] = m.artist();
                creators[dstBm] = m.creator();
                statusCodes[dstBm] = m.statusCode();
            } else {
                titles[dstBm] = base.title(srcBm) + " #" + copyIdx;
                artists[dstBm] = base.artist(srcBm);
                creators[dstBm] = base.creator(srcBm);
                statusCodes[dstBm] = 2; // graveyard
            }
        }

        private void copyBeatmapPrimitives(VariantTable base, int bmOff) {
            int n = base.beatmapCount;
            System.arraycopy(base.year, 0, year, bmOff, n);
            System.arraycopy(base.lastUpdatedDate, 0, lastUpdatedDate, bmOff, n);
            System.arraycopy(base.maxCombo, 0, maxCombo, bmOff, n);
            System.arraycopy(base.objectCount, 0, objectCount, bmOff, n);
            System.arraycopy(base.baseHpDrain, 0, baseHp, bmOff, n);
            System.arraycopy(base.baseCircleSize, 0, baseCs, bmOff, n);
            System.arraycopy(base.baseOd, 0, baseOd, bmOff, n);
            System.arraycopy(base.baseAr, 0, baseAr, bmOff, n);
            System.arraycopy(base.baseBpm, 0, baseBpm, bmOff, n);
            System.arraycopy(base.baseLengthSeconds, 0, baseLen, bmOff, n);
            System.arraycopy(base.nmPredictions, 0, nmPreds, bmOff * VariantTable.NM_CATEGORY_COUNT,
                    n * VariantTable.NM_CATEGORY_COUNT);
            System.arraycopy(base.hasNmPrediction, 0, hasPred, bmOff, n);
            System.arraycopy(base.hasCompleteNmPrediction, 0, hasComplete, bmOff, n);
            if (base.flashlightPp.flModCount > 0) {
                int flChunk = n * base.flashlightPp.flModCount;
                System.arraycopy(base.flashlightPp.flPpByBmSlot, 0, flPp, bmOff * base.flashlightPp.flModCount, flChunk);
            }
        }

        private void copyVariants(VariantTable base, int copyIdx, int rowOff, int bmOff) {
            int n = base.rowCount;
            System.arraycopy(base.modCodes, 0, modCodes, rowOff, n);
            System.arraycopy(base.starRating, 0, starRating, rowOff, n);
            System.arraycopy(base.pp, 0, pp, rowOff, n);
            System.arraycopy(base.ppAim, 0, ppAim, rowOff, n);
            System.arraycopy(base.ppSpeed, 0, ppSpeed, rowOff, n);
            System.arraycopy(base.ppAcc, 0, ppAcc, rowOff, n);
            int idStride = Math.max(n + 1, 10_000_000);
            for (int r = 0; r < n; r++) {
                int nr = rowOff + r;
                variantIds[nr] = copyIdx * idStride + base.variantIds[r];
                beatmapCodes[nr] = bmOff + base.beatmapCode(r);
            }
        }

        VariantTable toVariantTable(VariantTable base) {
            var fl = new VariantTable.FlashlightPp(
                    base.flashlightPp.modSlot, base.flashlightPp.modDefault, base.flashlightPp.flModCount, flPp);
            var cols = new VariantTable.VariantColumns(totalRows)
                    .ids(variantIds, beatmapCodes, modCodes)
                    .difficulty(starRating)
                    .ppColumnsSparse(pp, ppAim, ppSpeed, ppAcc, fl);
            var bmCols = new VariantTable.BeatmapColumns()
                    .identity(beatmapsetCodes, statusCodes, year, lastUpdatedDate, maxCombo, objectCount)
                    .baseStats(baseHp, baseCs, baseOd, baseAr, baseBpm, baseLen);
            var dicts = new VariantTable.BeatmapDictionaries()
                    .ids(beatmapIdInts, bmIntMap, beatmapsetIdInts, base.modNames, SIM_STATUSES)
                    .metadata(
                            VariantTable.StringColumn.encode(titles),
                            VariantTable.StringColumn.encode(artists),
                            VariantTable.StringColumn.encode(creators),
                            new VariantTable.StringColumn(base.versions.dict, versionCodes));
            return VariantTable.fromSqlite(cols, bmCols, dicts, new VariantTable.NmPredictionColumns(nmPreds, hasPred, hasComplete));
        }
    }

    private static byte[] buildStatusRemap(String[] sourceStatuses) {
        byte[] remap = new byte[sourceStatuses.length];
        for (int i = 0; i < sourceStatuses.length; i++) {
            remap[i] = SIM_STATUS_BY_NAME.getOrDefault(sourceStatuses[i].toLowerCase(Locale.ROOT), (byte) 2);
        }
        return remap;
    }

    private static List<SetMetadata> loadSetMetadata(Path stateDbPath) {
        if (stateDbPath == null || !Files.isRegularFile(stateDbPath)) {
            return List.of();
        }
        List<SetMetadata> out = new ArrayList<>(65_536);
        String url = "jdbc:sqlite:file:" + stateDbPath.toAbsolutePath() + "?mode=ro";
        try (Connection conn = DriverManager.getConnection(url);
             Statement st = conn.createStatement()) {
            st.setFetchSize(65_536);
            try (ResultSet rs = st.executeQuery(
                    "SELECT COALESCE(title,''), COALESCE(artist,''), COALESCE(creator,''), COALESCE(status,'graveyard') FROM beatmapsets")) {
                while (rs.next()) {
                    byte code = SIM_STATUS_BY_NAME.getOrDefault(rs.getString(4).toLowerCase(Locale.ROOT), (byte) 2);
                    out.add(new SetMetadata(rs.getString(1), rs.getString(2), rs.getString(3), code));
                }
            }
            log.info("Loaded {} real beatmapset metadata rows from {}", out.size(), stateDbPath);
        } catch (SQLException e) {
            log.warn("Could not read {}; falling back to synthetic metadata ({})", stateDbPath, e.getMessage());
            return List.of();
        }
        return out;
    }
}
