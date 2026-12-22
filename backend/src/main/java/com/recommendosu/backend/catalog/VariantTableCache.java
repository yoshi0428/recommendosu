package com.recommendosu.backend.catalog;

import com.recommendosu.backend.recommend.ContentSimilarity;

import com.recommendosu.shared.Mods;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Atomic native-endian binary sidecar cache ({@code <db>.jcache}) for {@link VariantTable},
 * read and written via memory-mapped {@link MemorySegment} bulk copies. Automatically invalidates
 * whenever the SQLite catalog file's size, nanosecond mtime, or POSIX inode changes.
 */
final class VariantTableCache {
    private static final Logger log = LoggerFactory.getLogger(VariantTableCache.class);

    private static final int CACHE_MAGIC = 0x524F5355; // "ROSU" (native-endian check)
    private static final int CACHE_VERSION = 2;
    private static final int NM_COUNT = Mods.NM_LABELS.size();
    private static final int HEADER_BYTES = 48;
    private static final long BATCH1_ROW_BYTES = Long.BYTES + 2L * Integer.BYTES + 2L * Byte.BYTES + Short.BYTES + 4L * Float.BYTES;
    private static final long BATCH2_ROW_BYTES = 10L * Float.BYTES;
    private static final long BATCH3_BM_BYTES = (long) NM_COUNT * Double.BYTES + 2L * Byte.BYTES + Integer.BYTES;
    private static final int STREAM_BUFFER_BYTES = 65_536;

    private VariantTableCache() {}

    private record DbFingerprint(long size, long mtimeNs, long inode) {}

    private record CacheHeader(
            int magic, int version, long dbSize, long dbMtimeNs, long dbInode,
            int rowCount, int beatmapCount, long metadataBytes
    ) {
        static CacheHeader read(MemorySegment seg) {
            SegmentCursor c = new SegmentCursor(seg, 0);
            return new CacheHeader(c.getInt(), c.getInt(), c.getLong(), c.getLong(), c.getLong(),
                    c.getInt(), c.getInt(), c.getLong());
        }

        void write(MemorySegment seg) {
            new SegmentCursor(seg, 0)
                    .putInt(magic).putInt(version).putLong(dbSize).putLong(dbMtimeNs).putLong(dbInode)
                    .putInt(rowCount).putInt(beatmapCount).putLong(metadataBytes);
        }

        boolean matches(DbFingerprint fp) {
            return magic == CACHE_MAGIC && version == CACHE_VERSION
                    && dbSize == fp.size() && dbMtimeNs == fp.mtimeNs() && dbInode == fp.inode()
                    && rowCount >= 0 && beatmapCount >= 0 && metadataBytes >= 0 && metadataBytes <= Integer.MAX_VALUE;
        }
    }

    static Path cachePathFor(Path dbPath) {
        Path resolved = dbPath.toAbsolutePath().normalize();
        return resolved.resolveSibling(resolved.getFileName() + ".jcache");
    }

    static boolean save(VariantTable table, Path dbPath) {
        long startNs = System.nanoTime();
        Path target = cachePathFor(dbPath);
        Path tmp = target.resolveSibling(
                target.getFileName() + ".tmp." + ProcessHandle.current().pid() + "." + Thread.currentThread().threadId());
        try {
            DbFingerprint fp = fingerprintOf(dbPath);
            byte[] metaBytes = serializeMetadata(table);
            long totalBytes = HEADER_BYTES + table.rowCount * (BATCH1_ROW_BYTES + BATCH2_ROW_BYTES) + table.beatmapCount * BATCH3_BM_BYTES + metaBytes.length;

            try (
                    FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                    Arena arena = Arena.ofConfined()
            ) {
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0, totalBytes, arena);
                new CacheHeader(CACHE_MAGIC, CACHE_VERSION, fp.size(), fp.mtimeNs(), fp.inode(), table.rowCount, table.beatmapCount, metaBytes.length).write(seg);

                double[] flatPreds = new double[table.beatmapCount * NM_COUNT];
                for (int bm = 0; bm < table.beatmapCount; bm++) {
                    System.arraycopy(table.nmPredictions[bm], 0, flatPreds, bm * NM_COUNT, NM_COUNT);
                }

                SegmentCursor cur = new SegmentCursor(seg, HEADER_BYTES)
                        // Batch 1
                        .put(table.variantIds).put(table.beatmapCodes).put(table.beatmapsetCodes)
                        .put(table.modCodes).put(table.statusCodes).put(table.year)
                        .put(table.hpDrain).put(table.circleSize).put(table.od).put(table.ar)
                        // Batch 2
                        .put(table.starRating).put(table.maxCombo).put(table.bpm).put(table.lengthSeconds)
                        .put(table.objectCount).put(table.pp).put(table.ppAim).put(table.ppSpeed)
                        .put(table.ppAcc).put(table.ppFlashlight)
                        // Batch 3 + metadata tail
                        .put(flatPreds).put(table.hasNmPrediction).put(table.hasCompleteNmPrediction)
                        .put(table.nmRowByBeatmapCode).put(metaBytes);
                if (cur.offset() != totalBytes) {
                    throw new IOException("Cache layout mismatch: wrote " + cur.offset() + " != " + totalBytes);
                }
            }

            moveAtomically(tmp, target);
            if (log.isInfoEnabled()) {
                log.info("Saved binary catalog cache {} ({} MB) in {}s",
                        target.getFileName(), Files.size(target) / (1024L * 1024L),
                        String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
            }
            return true;
        } catch (IOException e) {
            log.warn("Could not write catalog cache {}: {}", target, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException _) {
                // Best-effort cleanup of partially written temp file.
            }
            return false;
        }
    }

    static VariantTable tryLoad(Path dbPath) {
        Path cachePath = cachePathFor(dbPath);
        if (!Files.isRegularFile(cachePath)) {
            return null;
        }
        long startNs = System.nanoTime();
        try {
            DbFingerprint expected = fingerprintOf(dbPath);
            try (
                    FileChannel ch = FileChannel.open(cachePath, StandardOpenOption.READ);
                    Arena arena = Arena.ofShared()
            ) {
                long fileSize = ch.size();
                if (fileSize < HEADER_BYTES) {
                    log.info("Catalog cache {} truncated; rebuilding from SQLite.", cachePath.getFileName());
                    return null;
                }
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, fileSize, arena);
                CacheHeader header = CacheHeader.read(seg);
                if (!header.matches(expected)) {
                    log.info("Catalog cache {} invalidated; rebuilding from SQLite.", cachePath.getFileName());
                    return null;
                }
                int rows = header.rowCount();
                int bms = header.beatmapCount();
                long batch2Off = HEADER_BYTES + rows * BATCH1_ROW_BYTES;
                long batch3Off = batch2Off + rows * BATCH2_ROW_BYTES;
                long metaOff = batch3Off + bms * BATCH3_BM_BYTES;
                if (metaOff + header.metadataBytes() != fileSize) {
                    log.info("Catalog cache {} size mismatch ({} != {}); rebuilding from SQLite.",
                            cachePath.getFileName(), fileSize, metaOff + header.metadataBytes());
                    return null;
                }

                VariantTable table = readMappedTable(seg, rows, bms, batch2Off, batch3Off, metaOff, (int) header.metadataBytes());
                if (log.isInfoEnabled()) {
                    log.info("Loaded {} variants ({} beatmaps) + search index from mmap binary cache in {}s",
                            rows, bms, String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
                }
                return table;
            }
        } catch (Exception e) {
            log.warn("Failed to load catalog cache {} ({}); rebuilding from SQLite.", cachePath.getFileName(), e.getMessage());
            return null;
        }
    }

    private static VariantTable readMappedTable(
            MemorySegment seg, int rows, int bms, long batch2Off, long batch3Off, long metaOff, int metaLen
    ) throws IOException {
        long[] variantIds = new long[rows];
        int[] beatmapCodes = new int[rows];
        int[] beatmapsetCodes = new int[rows];
        int[] maxCombo = new int[rows];
        int[] objectCount = new int[rows];
        byte[] modCodes = new byte[rows];
        byte[] statusCodes = new byte[rows];
        short[] year = new short[rows];
        float[] hpDrain = new float[rows];
        float[] circleSize = new float[rows];
        float[] od = new float[rows];
        float[] ar = new float[rows];
        float[] starRating = new float[rows];
        float[] bpm = new float[rows];
        float[] lengthSeconds = new float[rows];
        float[] pp = new float[rows];
        float[] ppAim = new float[rows];
        float[] ppSpeed = new float[rows];
        float[] ppAcc = new float[rows];
        float[] ppFlashlight = new float[rows];
        double[][] nmPreds = new double[bms][NM_COUNT];
        boolean[] hasPred = new boolean[bms];
        boolean[] hasComplete = new boolean[bms];
        int[] nmRows = new int[bms];

        var batch1 = CompletableFuture.runAsync(() -> new SegmentCursor(seg, HEADER_BYTES)
                .get(variantIds).get(beatmapCodes).get(beatmapsetCodes).get(modCodes)
                .get(statusCodes).get(year).get(hpDrain).get(circleSize).get(od).get(ar));

        var batch2 = CompletableFuture.runAsync(() -> new SegmentCursor(seg, batch2Off)
                .get(starRating).get(maxCombo).get(bpm).get(lengthSeconds).get(objectCount)
                .get(pp).get(ppAim).get(ppSpeed).get(ppAcc).get(ppFlashlight));

        var batch3 = CompletableFuture.runAsync(() -> {
            double[] flatPreds = new double[bms * NM_COUNT];
            new SegmentCursor(seg, batch3Off).get(flatPreds).get(hasPred).get(hasComplete).get(nmRows);
            for (int bm = 0; bm < bms; bm++) {
                System.arraycopy(flatPreds, bm * NM_COUNT, nmPreds[bm], 0, NM_COUNT);
            }
        });

        MetaPayload meta;
        try {
            byte[] metaBytes = new byte[metaLen];
            new SegmentCursor(seg, metaOff).get(metaBytes);
            meta = deserializeMetadata(metaBytes, bms);
        } finally {
            CompletableFuture.allOf(batch1, batch2, batch3).join();
        }

        var cols = VariantTable.VariantColumns.builder(rows)
                .ids(variantIds, beatmapCodes, beatmapsetCodes, modCodes, statusCodes, year)
                .difficulty(hpDrain, circleSize, od, ar, starRating)
                .rhythm(maxCombo, bpm, lengthSeconds, objectCount)
                .pp(pp, ppAim, ppSpeed, ppAcc, ppFlashlight)
                .build();
        var preds = new VariantTable.NmPredictionColumns(nmPreds, hasPred, hasComplete);
        return VariantTable.fromCache(cols, meta.dicts(), preds, nmRows, meta.searchIndex(), meta.scaling());
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException _) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record MetaPayload(
            VariantTable.BeatmapDictionaries dicts,
            ContentSimilarity.ReferenceScaling scaling,
            BeatmapSearchIndex searchIndex) {}

    private static byte[] serializeMetadata(VariantTable table) throws IOException {
        try (var baos = new ByteArrayOutputStream(8 * 1024 * 1024);
             var out = new DataOutputStream(new BufferedOutputStream(baos, STREAM_BUFFER_BYTES))) {
            out.writeInt(table.beatmapsetIds.length);
            out.writeInt(table.modNames.length);
            out.writeInt(table.statusNames.length);
            for (String[] col : new String[][]{
                    table.beatmapIds, table.beatmapsetIds, table.modNames, table.statusNames,
                    table.titles, table.artists, table.creators, table.versions}) {
                BeatmapSearchIndex.writeStringArray(out, col);
            }
            ContentSimilarity.ReferenceScaling scaling = table.referenceScaling();
            for (double v : scaling.means()) {
                out.writeDouble(v);
            }
            for (double v : scaling.stds()) {
                out.writeDouble(v);
            }
            table.searchIndex().writeTo(out);
            out.flush();
            return baos.toByteArray();
        }
    }

    private static MetaPayload deserializeMetadata(byte[] metaBytes, int bms) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(new ByteArrayInputStream(metaBytes), STREAM_BUFFER_BYTES))) {
            int setCount = in.readInt();
            int modCount = in.readInt();
            int statusCount = in.readInt();
            String[] beatmapIds = BeatmapSearchIndex.readStringArray(in, bms);
            String[] beatmapsetIds = BeatmapSearchIndex.readStringArray(in, setCount);
            String[] modNames = BeatmapSearchIndex.readStringArray(in, modCount);
            String[] statusNames = BeatmapSearchIndex.readStringArray(in, statusCount);
            String[] titles = BeatmapSearchIndex.readStringArray(in, bms);
            String[] artists = BeatmapSearchIndex.readStringArray(in, bms);
            String[] creators = BeatmapSearchIndex.readStringArray(in, bms);
            String[] versions = BeatmapSearchIndex.readStringArray(in, bms);

            double[] means = new double[ContentSimilarity.NUM_FEATURES];
            double[] stds = new double[ContentSimilarity.NUM_FEATURES];
            for (int i = 0; i < means.length; i++) {
                means[i] = in.readDouble();
            }
            for (int i = 0; i < stds.length; i++) {
                stds[i] = in.readDouble();
            }
            BeatmapSearchIndex searchIndex = BeatmapSearchIndex.readFrom(in);
            Map<String, Integer> bmIdx = HashMap.newHashMap(bms);
            for (int i = 0; i < bms; i++) {
                bmIdx.put(beatmapIds[i], i);
            }
            var dicts = VariantTable.BeatmapDictionaries.builder()
                    .codes(beatmapIds, beatmapsetIds, modNames, statusNames, Map.copyOf(bmIdx))
                    .metadata(titles, artists, creators, versions)
                    .build();
            return new MetaPayload(dicts, new ContentSimilarity.ReferenceScaling(means, stds), searchIndex);
        }
    }

    private static DbFingerprint fingerprintOf(Path dbPath) throws IOException {
        Path resolved = dbPath.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(resolved, BasicFileAttributes.class);
        Instant mtime = attrs.lastModifiedTime().toInstant();
        long mtimeNs = mtime.getEpochSecond() * 1_000_000_000L + mtime.getNano();
        long inode = 0L;
        try {
            if (Files.getAttribute(resolved, "unix:ino") instanceof Number n) {
                inode = n.longValue();
            }
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException _) {
            // POSIX inode attribute is unavailable on this filesystem; fall back to 0.
        }
        return new DbFingerprint(attrs.size(), mtimeNs, inode);
    }

    private static final class SegmentCursor {
        private final MemorySegment seg;
        private long off;

        SegmentCursor(MemorySegment seg, long off) {
            this.seg = seg;
            this.off = off;
        }

        long offset() { return off; }

        SegmentCursor putInt(int v) { seg.set(ValueLayout.JAVA_INT_UNALIGNED, off, v); off += Integer.BYTES; return this; }
        int getInt() { int v = seg.get(ValueLayout.JAVA_INT_UNALIGNED, off); off += Integer.BYTES; return v; }
        SegmentCursor putLong(long v) { seg.set(ValueLayout.JAVA_LONG_UNALIGNED, off, v); off += Long.BYTES; return this; }
        long getLong() { long v = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, off); off += Long.BYTES; return v; }

        SegmentCursor put(byte[] a) { return copyTo(a, ValueLayout.JAVA_BYTE, a.length); }
        SegmentCursor get(byte[] a) { return copyFrom(a, ValueLayout.JAVA_BYTE, a.length); }
        SegmentCursor put(short[] a) { return copyTo(a, ValueLayout.JAVA_SHORT_UNALIGNED, a.length); }
        SegmentCursor get(short[] a) { return copyFrom(a, ValueLayout.JAVA_SHORT_UNALIGNED, a.length); }
        SegmentCursor put(int[] a) { return copyTo(a, ValueLayout.JAVA_INT_UNALIGNED, a.length); }
        SegmentCursor get(int[] a) { return copyFrom(a, ValueLayout.JAVA_INT_UNALIGNED, a.length); }
        SegmentCursor put(long[] a) { return copyTo(a, ValueLayout.JAVA_LONG_UNALIGNED, a.length); }
        SegmentCursor get(long[] a) { return copyFrom(a, ValueLayout.JAVA_LONG_UNALIGNED, a.length); }
        SegmentCursor put(float[] a) { return copyTo(a, ValueLayout.JAVA_FLOAT_UNALIGNED, a.length); }
        SegmentCursor get(float[] a) { return copyFrom(a, ValueLayout.JAVA_FLOAT_UNALIGNED, a.length); }
        SegmentCursor put(double[] a) { return copyTo(a, ValueLayout.JAVA_DOUBLE_UNALIGNED, a.length); }
        SegmentCursor get(double[] a) { return copyFrom(a, ValueLayout.JAVA_DOUBLE_UNALIGNED, a.length); }

        SegmentCursor put(boolean[] a) {
            byte[] tmp = new byte[a.length];
            for (int i = 0; i < a.length; i++) {
                tmp[i] = a[i] ? (byte) 1 : 0;
            }
            return put(tmp);
        }

        SegmentCursor get(boolean[] a) {
            byte[] tmp = new byte[a.length];
            get(tmp);
            for (int i = 0; i < a.length; i++) {
                a[i] = tmp[i] != 0;
            }
            return this;
        }

        private SegmentCursor copyTo(Object array, ValueLayout layout, int len) {
            if (len > 0) {
                MemorySegment.copy(array, 0, seg, layout, off, len);
                off += len * layout.byteSize();
            }
            return this;
        }

        private SegmentCursor copyFrom(Object array, ValueLayout layout, int len) {
            if (len > 0) {
                MemorySegment.copy(seg, layout, off, array, 0, len);
                off += len * layout.byteSize();
            }
            return this;
        }
    }
}
