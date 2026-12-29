package com.recommendosu.backend.catalog;

import com.recommendosu.backend.recommend.ContentSimilarity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Atomic native-endian binary sidecar cache ({@code <db>.jcache}, v6 compact streaming layout)
 * for {@link VariantTable}.
 *
 * <p>Bulk primitive batches are mapped via {@link MemorySegment}; metadata dictionaries and
 * {@link BeatmapSearchIndex} stream directly to {@link FileChannel} on save and directly from
 * {@link MemorySegment} on load, eliminating hundreds of megabytes of transient {@code byte[]} spikes.
 */
final class VariantTableCache {
    private static final Logger log = LoggerFactory.getLogger(VariantTableCache.class);

    private static final int CACHE_MAGIC = 0x524F5355; // "ROSU" (native-endian check)
    static final int CACHE_VERSION = 6;
    private static final int NM_COUNT = VariantTable.NM_CATEGORY_COUNT;
    private static final int HEADER_BYTES = 64;

    // Batch 3 fixed per-beatmap bytes:
    // beatmapIdInts(4) + beatmapsetCodes(4) + statusCodes(1) + year(2) + lastUpdatedDate(4)
    // + maxCombo(4) + objectCount(4) + 6 * baseStats(24) + 5 * nmPreds(20)
    // + hasPred(1) + hasComplete(1) + nmRow(4) + 4 * dictCodes(16) = 89 bytes/beatmap
    private static final long BATCH3_BM_BYTES =
            10L * Integer.BYTES + 3L * Byte.BYTES + Short.BYTES + (6L + NM_COUNT) * Float.BYTES;

    private VariantTableCache() {}

    private record DbFingerprint(long size, long mtimeNs, long inode) {}

    private record CacheHeader(
            int magic, int version, long dbSize, long dbMtimeNs, long dbInode,
            int rowCount, int beatmapCount, int uniformStride, int flModCount, long metadataBytes
    ) {
        static CacheHeader read(MemorySegment seg) {
            SegmentCursor c = new SegmentCursor(seg, 0);
            int magic = c.getInt();
            int version = c.getInt();
            long dbSize = c.getLong();
            long dbMtimeNs = c.getLong();
            long dbInode = c.getLong();
            int rowCount = c.getInt();
            int beatmapCount = c.getInt();
            int uniformStride = c.getInt();
            c.getInt(); // reserved
            int flModCount = c.getInt();
            c.getInt(); // reserved
            long metadataBytes = c.getLong();
            return new CacheHeader(magic, version, dbSize, dbMtimeNs, dbInode,
                    rowCount, beatmapCount, uniformStride, flModCount, metadataBytes);
        }

        void writeToChannel(FileChannel ch) throws IOException {
            ByteBuffer buf = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.nativeOrder());
            buf.putInt(magic).putInt(version).putLong(dbSize).putLong(dbMtimeNs).putLong(dbInode)
                    .putInt(rowCount).putInt(beatmapCount).putInt(uniformStride).putInt(0)
                    .putInt(flModCount).putInt(0).putLong(metadataBytes);
            buf.flip();
            long pos = 0;
            while (buf.hasRemaining()) {
                pos += ch.write(buf, pos);
            }
        }

        boolean matches(DbFingerprint fp) {
            return magic == CACHE_MAGIC && version == CACHE_VERSION
                    && dbSize == fp.size() && dbMtimeNs == fp.mtimeNs() && dbInode == fp.inode()
                    && rowCount >= 0 && beatmapCount >= 0 && uniformStride >= 0 && flModCount >= 0
                    && metadataBytes >= 0;
        }

        long batch1Bytes() {
            long rowBytes = (uniformStride > 0 ? 1L : 2L) * Integer.BYTES + Byte.BYTES + Float.BYTES;
            return rowCount * rowBytes;
        }

        long batch2Bytes() {
            return (rowCount * 4L + (long) beatmapCount * flModCount) * Float.BYTES;
        }

        long batch3Bytes() {
            long offsetsBytes = uniformStride == 0 ? (beatmapCount + 1L) * Integer.BYTES : 0L;
            return offsetsBytes + beatmapCount * BATCH3_BM_BYTES;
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
            int flModCount = table.flashlightPp.flModCount;
            CacheHeader provisional = new CacheHeader(
                    CACHE_MAGIC, CACHE_VERSION, fp.size(), fp.mtimeNs(), fp.inode(),
                    table.rowCount, table.beatmapCount, table.uniformStride, flModCount, 0L);
            long fixedBytes = HEADER_BYTES + provisional.batch1Bytes() + provisional.batch2Bytes() + provisional.batch3Bytes();

            try (FileChannel ch = FileChannel.open(tmp,
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFixedBatches(ch, table, fixedBytes);
                long metaBytes = streamMetadata(ch, table, fixedBytes);
                CacheHeader finalHeader = new CacheHeader(
                        CACHE_MAGIC, CACHE_VERSION, fp.size(), fp.mtimeNs(), fp.inode(),
                        table.rowCount, table.beatmapCount, table.uniformStride, flModCount, metaBytes);
                finalHeader.writeToChannel(ch);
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
            deleteQuietly(tmp);
            return false;
        }
    }

    private static void writeFixedBatches(FileChannel ch, VariantTable table, long fixedBytes) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0, fixedBytes, arena);
            SegmentCursor cur = new SegmentCursor(seg, HEADER_BYTES);
            // Batch 1 (per-variant)
            cur.put(table.variantIds);
            if (table.uniformStride == 0) {
                cur.put(table.beatmapCodes);
            }
            cur.put(table.modCodes).put(table.starRating);
            // Batch 2 (per-variant + sparse FL)
            cur.put(table.pp).put(table.ppAim).put(table.ppSpeed).put(table.ppAcc)
                    .put(table.flashlightPp.flPpByBmSlot);
            // Batch 3 (per-beatmap)
            if (table.uniformStride == 0) {
                cur.put(table.bmRowOffsets);
            }
            cur.put(table.beatmapIdInts).put(table.beatmapsetCodes).put(table.statusCodes).put(table.year)
                    .put(table.lastUpdatedDate).put(table.maxCombo).put(table.objectCount)
                    .put(table.baseHpDrain).put(table.baseCircleSize).put(table.baseOd)
                    .put(table.baseAr).put(table.baseBpm).put(table.baseLengthSeconds)
                    .put(table.nmPredictions).put(table.hasNmPrediction).put(table.hasCompleteNmPrediction)
                    .put(table.nmRowByBeatmapCode)
                    .put(table.titles.codes).put(table.artists.codes)
                    .put(table.creators.codes).put(table.versions.codes);
            if (cur.offset() != fixedBytes) {
                throw new IOException("Cache layout mismatch: wrote " + cur.offset() + " != " + fixedBytes);
            }
        }
    }

    private static long streamMetadata(FileChannel ch, VariantTable table, long metaOffset) throws IOException {
        ch.position(metaOffset);
        CatalogBinaryIO.ChannelWriter out = new CatalogBinaryIO.ChannelWriter(ch);
        out.writeInt(table.beatmapsetIdInts.length);
        out.writeInt(table.modNames.length);
        out.writeInt(table.statusNames.length);
        out.writeBytes(table.flashlightPp.modSlot);
        out.writeFloats(table.flashlightPp.modDefault);
        out.writeInts(table.beatmapsetIdInts);
        out.writeStringArray(table.modNames);
        out.writeStringArray(table.statusNames);
        writeDict(out, table.titles.dict);
        writeDict(out, table.artists.dict);
        writeDict(out, table.creators.dict);
        writeDict(out, table.versions.dict);

        ContentSimilarity.ReferenceScaling scaling = table.referenceScaling();
        for (double v : scaling.means()) {
            out.writeDouble(v);
        }
        for (double v : scaling.stds()) {
            out.writeDouble(v);
        }
        table.searchIndex().writeTo(out);
        out.flush();
        return out.bytesWritten();
    }

    private static void writeDict(CatalogBinaryIO.ChannelWriter out, String[] dict) throws IOException {
        out.writeInt(dict.length);
        out.writeStringArray(dict);
    }

    static VariantTable tryLoad(Path dbPath) {
        Path cachePath = cachePathFor(dbPath);
        if (!Files.isRegularFile(cachePath)) {
            return null;
        }
        long startNs = System.nanoTime();
        try {
            DbFingerprint expected = fingerprintOf(dbPath);
            try (FileChannel ch = FileChannel.open(cachePath, StandardOpenOption.READ);
                 Arena arena = Arena.ofShared()) {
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
                long batch2Off = HEADER_BYTES + header.batch1Bytes();
                long batch3Off = batch2Off + header.batch2Bytes();
                long metaOff = batch3Off + header.batch3Bytes();
                if (metaOff + header.metadataBytes() != fileSize) {
                    log.info("Catalog cache {} size mismatch ({} != {}); rebuilding from SQLite.",
                            cachePath.getFileName(), fileSize, metaOff + header.metadataBytes());
                    return null;
                }

                VariantTable table = readMappedTable(seg, header, batch2Off, batch3Off, metaOff, fileSize);
                if (log.isInfoEnabled()) {
                    log.info("Loaded {} variants ({} beatmaps) + search index from mmap binary cache in {}s",
                            header.rowCount(), header.beatmapCount(),
                            String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
                }
                return table;
            }
        } catch (Exception e) {
            log.warn("Failed to load catalog cache {} ({}); rebuilding from SQLite.", cachePath.getFileName(), e.getMessage());
            return null;
        }
    }

    private static VariantTable readMappedTable(
            MemorySegment seg, CacheHeader h, long batch2Off, long batch3Off, long metaOff, long fileSize
    ) throws IOException {
        int rows = h.rowCount();
        int bms = h.beatmapCount();

        int[] variantIds = new int[rows];
        int[] beatmapCodes = h.uniformStride() > 0 ? null : new int[rows];
        byte[] modCodes = new byte[rows];
        float[] starRating = new float[rows];
        float[] pp = new float[rows];
        float[] ppAim = new float[rows];
        float[] ppSpeed = new float[rows];
        float[] ppAcc = new float[rows];
        float[] flArray = new float[bms * h.flModCount()];

        int[] bmRowOffsets = h.uniformStride() == 0 ? new int[bms + 1] : null;
        int[] beatmapIdInts = new int[bms];
        int[] beatmapsetCodes = new int[bms];
        byte[] statusCodes = new byte[bms];
        short[] year = new short[bms];
        int[] lastUpdatedDate = new int[bms];
        int[] maxCombo = new int[bms];
        int[] objectCount = new int[bms];
        float[] baseHpDrain = new float[bms];
        float[] baseCircleSize = new float[bms];
        float[] baseOd = new float[bms];
        float[] baseAr = new float[bms];
        float[] baseBpm = new float[bms];
        float[] baseLengthSeconds = new float[bms];
        float[] nmPreds = new float[bms * NM_COUNT];
        boolean[] hasPred = new boolean[bms];
        boolean[] hasComplete = new boolean[bms];
        int[] nmRows = new int[bms];
        int[] titleCodes = new int[bms];
        int[] artistCodes = new int[bms];
        int[] creatorCodes = new int[bms];
        int[] versionCodes = new int[bms];

        var batch1 = CompletableFuture.runAsync(() -> {
            SegmentCursor c = new SegmentCursor(seg, HEADER_BYTES).get(variantIds);
            if (beatmapCodes != null) {
                c.get(beatmapCodes);
            }
            c.get(modCodes).get(starRating);
        });

        var batch2 = CompletableFuture.runAsync(() -> new SegmentCursor(seg, batch2Off)
                .get(pp).get(ppAim).get(ppSpeed).get(ppAcc).get(flArray));

        var batch3 = CompletableFuture.runAsync(() -> {
            SegmentCursor c = new SegmentCursor(seg, batch3Off);
            if (bmRowOffsets != null) {
                c.get(bmRowOffsets);
            }
            c.get(beatmapIdInts).get(beatmapsetCodes).get(statusCodes).get(year)
                    .get(lastUpdatedDate).get(maxCombo).get(objectCount)
                    .get(baseHpDrain).get(baseCircleSize).get(baseOd)
                    .get(baseAr).get(baseBpm).get(baseLengthSeconds)
                    .get(nmPreds).get(hasPred).get(hasComplete).get(nmRows)
                    .get(titleCodes).get(artistCodes).get(creatorCodes).get(versionCodes);
        });

        RawMeta meta;
        try {
            meta = readMetadata(seg, metaOff, fileSize);
        } finally {
            CompletableFuture.allOf(batch1, batch2, batch3).join();
        }

        IntIntMap bmIntMap = new IntIntMap(bms);
        for (int i = 0; i < bms; i++) {
            if (beatmapIdInts[i] != VariantTable.NULL_INT) {
                bmIntMap.put(beatmapIdInts[i], i);
            }
        }

        var flashlightPp = new VariantTable.FlashlightPp(meta.flModSlot, meta.flModDefault, h.flModCount(), flArray);
        var layout = new VariantTable.RowLayout(h.uniformStride(), bmRowOffsets, beatmapCodes);
        var cols = new VariantTable.VariantColumns(rows)
                .ids(variantIds, beatmapCodes, modCodes)
                .rowLayout(layout)
                .difficulty(starRating)
                .ppColumnsSparse(pp, ppAim, ppSpeed, ppAcc, flashlightPp);
        var bmCols = new VariantTable.BeatmapColumns()
                .identity(beatmapsetCodes, statusCodes, year, lastUpdatedDate, maxCombo, objectCount)
                .baseStats(baseHpDrain, baseCircleSize, baseOd, baseAr, baseBpm, baseLengthSeconds);
        var dicts = new VariantTable.BeatmapDictionaries()
                .ids(beatmapIdInts, bmIntMap, meta.beatmapsetIdInts, meta.modNames, meta.statusNames)
                .metadata(
                        new VariantTable.StringColumn(meta.titleDict, titleCodes),
                        new VariantTable.StringColumn(meta.artistDict, artistCodes),
                        new VariantTable.StringColumn(meta.creatorDict, creatorCodes),
                        new VariantTable.StringColumn(meta.versionDict, versionCodes));
        var preds = new VariantTable.NmPredictionColumns(nmPreds, hasPred, hasComplete);
        return VariantTable.fromCache(cols, bmCols, dicts, preds, nmRows, meta.searchIndex, meta.scaling);
    }

    private static final class RawMeta {
        byte[] flModSlot;
        float[] flModDefault;
        int[] beatmapsetIdInts;
        String[] modNames;
        String[] statusNames;
        String[] titleDict;
        String[] artistDict;
        String[] creatorDict;
        String[] versionDict;
        ContentSimilarity.ReferenceScaling scaling;
        BeatmapSearchIndex searchIndex;
    }

    private static RawMeta readMetadata(MemorySegment seg, long metaOff, long fileSize) throws IOException {
        CatalogBinaryIO.SegmentReader in = new CatalogBinaryIO.SegmentReader(seg, metaOff, fileSize);
        int setCount = in.readInt();
        int modCount = in.readInt();
        int statusCount = in.readInt();
        RawMeta m = new RawMeta();
        m.flModSlot = in.readBytes(modCount);
        m.flModDefault = in.readFloats(modCount);
        m.beatmapsetIdInts = in.readInts(setCount);
        m.modNames = in.readStringArray(modCount);
        m.statusNames = in.readStringArray(statusCount);
        m.titleDict = in.readStringArray(in.readInt());
        m.artistDict = in.readStringArray(in.readInt());
        m.creatorDict = in.readStringArray(in.readInt());
        m.versionDict = in.readStringArray(in.readInt());

        double[] means = new double[ContentSimilarity.NUM_FEATURES];
        double[] stds = new double[ContentSimilarity.NUM_FEATURES];
        for (int i = 0; i < means.length; i++) {
            means[i] = in.readDouble();
        }
        for (int i = 0; i < stds.length; i++) {
            stds[i] = in.readDouble();
        }
        m.scaling = new ContentSimilarity.ReferenceScaling(means, stds);
        m.searchIndex = BeatmapSearchIndex.readFrom(in);
        if (in.offset() != fileSize) {
            throw new IOException("Trailing bytes in metadata section: " + (fileSize - in.offset()));
        }
        return m;
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException _) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException _) {
            // Best-effort cleanup of partially written temp file.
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

        int getInt() { int v = seg.get(ValueLayout.JAVA_INT_UNALIGNED, off); off += Integer.BYTES; return v; }
        long getLong() { long v = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, off); off += Long.BYTES; return v; }

        SegmentCursor put(byte[] a) { return copyTo(a, ValueLayout.JAVA_BYTE, a.length); }
        SegmentCursor get(byte[] a) { return copyFrom(a, ValueLayout.JAVA_BYTE, a.length); }
        SegmentCursor put(short[] a) { return copyTo(a, ValueLayout.JAVA_SHORT_UNALIGNED, a.length); }
        SegmentCursor get(short[] a) { return copyFrom(a, ValueLayout.JAVA_SHORT_UNALIGNED, a.length); }
        SegmentCursor put(int[] a) { return copyTo(a, ValueLayout.JAVA_INT_UNALIGNED, a.length); }
        SegmentCursor get(int[] a) { return copyFrom(a, ValueLayout.JAVA_INT_UNALIGNED, a.length); }
        SegmentCursor put(float[] a) { return copyTo(a, ValueLayout.JAVA_FLOAT_UNALIGNED, a.length); }
        SegmentCursor get(float[] a) { return copyFrom(a, ValueLayout.JAVA_FLOAT_UNALIGNED, a.length); }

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
