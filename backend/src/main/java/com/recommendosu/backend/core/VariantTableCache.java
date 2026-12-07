package com.recommendosu.backend.core;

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
 *
 * <p>Cold per-variant pp breakdown columns ({@code ppAim}, {@code ppSpeed}, {@code ppAcc},
 * {@code ppFlashlight}) remain off-heap in a read-only {@link Arena#ofAuto()} mmap slice so
 * they consume zero Java heap unless materialized.
 */
final class VariantTableCache {
    private static final Logger log = LoggerFactory.getLogger(VariantTableCache.class);

    private static final int CACHE_MAGIC = 0x524F5355; // "ROSU" (native-endian check)
    private static final int CACHE_VERSION = 3;
    private static final int NM_COUNT = Mods.NM_LABELS.size();
    private static final int HEADER_BYTES = 56;
    private static final int FLAG_VARIANT_IDS_INT = 1;
    private static final int FLAG_BEATMAP_IDS_INT = 1 << 1;
    private static final int NUM_MOD_STATS = 6;
    private static final int STREAM_BUFFER_BYTES = 65_536;

    private VariantTableCache() {}

    private record DbFingerprint(long size, long mtimeNs, long inode) {}

    private record CacheHeader(
            int magic, int version, long dbSize, long dbMtimeNs, long dbInode,
            int rowCount, int beatmapCount, int flags, int derivedStatMask, long metadataBytes
    ) {
        static CacheHeader read(MemorySegment seg) {
            SegmentCursor c = new SegmentCursor(seg, 0);
            return new CacheHeader(
                    c.getInt(), c.getInt(), c.getLong(), c.getLong(), c.getLong(),
                    c.getInt(), c.getInt(), c.getInt(), c.getInt(), c.getLong());
        }

        void write(MemorySegment seg) {
            new SegmentCursor(seg, 0)
                    .putInt(magic).putInt(version).putLong(dbSize).putLong(dbMtimeNs).putLong(dbInode)
                    .putInt(rowCount).putInt(beatmapCount).putInt(flags).putInt(derivedStatMask)
                    .putLong(metadataBytes);
        }

        boolean matches(DbFingerprint fp) {
            return magic == CACHE_MAGIC && version == CACHE_VERSION
                    && dbSize == fp.size() && dbMtimeNs == fp.mtimeNs() && dbInode == fp.inode()
                    && rowCount >= 0 && beatmapCount >= 0 && metadataBytes >= 0 && metadataBytes <= Integer.MAX_VALUE;
        }

        boolean variantIdsAreInt() { return (flags & FLAG_VARIANT_IDS_INT) != 0; }
        boolean beatmapIdsAreInt() { return (flags & FLAG_BEATMAP_IDS_INT) != 0; }
    }

    private record SectionOffsets(long bmOff, long coldPpOff, long coldPpBytes, long metaOff, long totalBytes) {
        static SectionOffsets compute(int rows, int bms, boolean variantIdsInt, int derivedMask, long metaBytes) {
            int derivedCount = Integer.bitCount(derivedMask & 0x3F);
            int explicitCount = NUM_MOD_STATS - derivedCount;
            long variantIdBytes = variantIdsInt ? Integer.BYTES : Long.BYTES;
            long hotVariantBytes = rows * (variantIdBytes + Integer.BYTES + Byte.BYTES + (2L + explicitCount) * Float.BYTES);
            long bmBytes = bms * (3L * Integer.BYTES + Byte.BYTES + Short.BYTES + Integer.BYTES
                    + (3L + derivedCount + NM_COUNT) * Float.BYTES + 2L * Byte.BYTES);
            long coldBytes = 4L * rows * Float.BYTES;

            long bmOff = HEADER_BYTES + hotVariantBytes;
            long coldOff = bmOff + bmBytes;
            long metaOff = coldOff + coldBytes;
            return new SectionOffsets(bmOff, coldOff, coldBytes, metaOff, metaOff + metaBytes);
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
            boolean variantIdsInt = table.variantIdsInt != null;
            int flags = (variantIdsInt ? FLAG_VARIANT_IDS_INT : 0)
                    | (table.beatmapIdIndex.isNumeric() ? FLAG_BEATMAP_IDS_INT : 0);
            SectionOffsets off = SectionOffsets.compute(
                    table.rowCount, table.beatmapCount, variantIdsInt, table.derivedStatMask, metaBytes.length);

            try (
                    FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                    Arena arena = Arena.ofConfined()
            ) {
                MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0, off.totalBytes(), arena);
                new CacheHeader(
                        CACHE_MAGIC, CACHE_VERSION, fp.size(), fp.mtimeNs(), fp.inode(),
                        table.rowCount, table.beatmapCount, flags, table.derivedStatMask, metaBytes.length
                ).write(seg);

                SegmentCursor cur = new SegmentCursor(seg, HEADER_BYTES);
                if (variantIdsInt) {
                    cur.put(table.variantIdsInt);
                } else {
                    cur.put(table.variantIdsLong);
                }
                cur.put(table.beatmapCodes).put(table.modCodes).put(table.starRating).put(table.pp);
                putIfNotNull(cur, table.explicitHpDrain);
                putIfNotNull(cur, table.explicitCircleSize);
                putIfNotNull(cur, table.explicitOd);
                putIfNotNull(cur, table.explicitAr);
                putIfNotNull(cur, table.explicitBpm);
                putIfNotNull(cur, table.explicitLengthSeconds);

                cur.put(table.beatmapsetCodes).put(table.statusCodes).put(table.year)
                        .put(table.maxCombo).put(table.objectCount).put(table.nmRowByBeatmapCode)
                        .put(table.nmPpAim).put(table.nmPpSpeed).put(table.nmPpAcc);
                putIfNotNull(cur, table.baseHpDrain);
                putIfNotNull(cur, table.baseCircleSize);
                putIfNotNull(cur, table.baseOd);
                putIfNotNull(cur, table.baseAr);
                putIfNotNull(cur, table.baseBpm);
                putIfNotNull(cur, table.baseLengthSeconds);
                cur.put(table.nmPredictions).put(table.hasNmPrediction).put(table.hasCompleteNmPrediction);

                for (int i = 0; i < 4; i++) {
                    cur.put(table.copyColdPpColumn(i));
                }
                cur.put(metaBytes);

                if (cur.offset() != off.totalBytes()) {
                    throw new IOException("Cache layout mismatch: wrote " + cur.offset() + " != " + off.totalBytes());
                }
            }

            moveAtomically(tmp, target);
            // Switch cold pp columns to off-heap mmap immediately so even a cold-build boot frees ~47 MB of heap.
            try (FileChannel ch = FileChannel.open(target, StandardOpenOption.READ)) {
                table.attachColdPpSegment(mapColdPp(ch, off.coldPpOff(), off.coldPpBytes()));
            }
            log.info("Saved binary catalog cache {} ({} MB) in {}s",
                    target.getFileName(), Files.size(target) / (1024L * 1024L),
                    String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
            return true;
        } catch (IOException e) {
            log.warn("Could not write catalog cache {}: {}", target, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {}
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
                SectionOffsets off = SectionOffsets.compute(
                        header.rowCount(), header.beatmapCount(), header.variantIdsAreInt(),
                        header.derivedStatMask(), header.metadataBytes());
                if (off.totalBytes() != fileSize) {
                    log.info("Catalog cache {} size mismatch ({} != {}); rebuilding from SQLite.",
                            cachePath.getFileName(), fileSize, off.totalBytes());
                    return null;
                }

                MemorySegment coldPpSeg = mapColdPp(ch, off.coldPpOff(), off.coldPpBytes());
                VariantTable table = readMappedTable(seg, header, off, coldPpSeg);
                log.info("Loaded {} variants ({} beatmaps) + search index from mmap binary cache in {}s",
                        header.rowCount(), header.beatmapCount(),
                        String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
                return table;
            }
        } catch (Exception e) {
            log.warn("Failed to load catalog cache {} ({}); rebuilding from SQLite.", cachePath.getFileName(), e.getMessage());
            return null;
        }
    }

    private static MemorySegment mapColdPp(FileChannel ch, long offset, long byteSize) throws IOException {
        if (byteSize <= 0) {
            return MemorySegment.NULL;
        }
        return ch.map(FileChannel.MapMode.READ_ONLY, offset, byteSize, Arena.ofAuto());
    }

    private static VariantTable readMappedTable(
            MemorySegment seg, CacheHeader header, SectionOffsets off, MemorySegment coldPpSeg
    ) throws IOException {
        int rows = header.rowCount(), bms = header.beatmapCount(), mask = header.derivedStatMask();
        int[] variantIdsInt = header.variantIdsAreInt() ? new int[rows] : null;
        long[] variantIdsLong = header.variantIdsAreInt() ? null : new long[rows];
        int[] beatmapCodes = new int[rows];
        byte[] modCodes = new byte[rows];
        float[] starRating = new float[rows], pp = new float[rows];

        float[] explicitHp = hasBit(mask, ModStatFormulas.DERIVED_HP) ? null : new float[rows];
        float[] explicitCs = hasBit(mask, ModStatFormulas.DERIVED_CS) ? null : new float[rows];
        float[] explicitOd = hasBit(mask, ModStatFormulas.DERIVED_OD) ? null : new float[rows];
        float[] explicitAr = hasBit(mask, ModStatFormulas.DERIVED_AR) ? null : new float[rows];
        float[] explicitBpm = hasBit(mask, ModStatFormulas.DERIVED_BPM) ? null : new float[rows];
        float[] explicitLen = hasBit(mask, ModStatFormulas.DERIVED_LENGTH) ? null : new float[rows];

        int[] bmSetCodes = new int[bms], maxCombo = new int[bms], objectCount = new int[bms], nmRows = new int[bms];
        byte[] statusCodes = new byte[bms];
        short[] year = new short[bms];
        float[] nmPpAim = new float[bms], nmPpSpeed = new float[bms], nmPpAcc = new float[bms];
        float[] baseHp = hasBit(mask, ModStatFormulas.DERIVED_HP) ? new float[bms] : null;
        float[] baseCs = hasBit(mask, ModStatFormulas.DERIVED_CS) ? new float[bms] : null;
        float[] baseOd = hasBit(mask, ModStatFormulas.DERIVED_OD) ? new float[bms] : null;
        float[] baseAr = hasBit(mask, ModStatFormulas.DERIVED_AR) ? new float[bms] : null;
        float[] baseBpm = hasBit(mask, ModStatFormulas.DERIVED_BPM) ? new float[bms] : null;
        float[] baseLen = hasBit(mask, ModStatFormulas.DERIVED_LENGTH) ? new float[bms] : null;
        float[] nmPreds = new float[bms * NM_COUNT];
        boolean[] hasPred = new boolean[bms], hasComplete = new boolean[bms];

        var variantBatch = CompletableFuture.runAsync(() -> {
            SegmentCursor cur = new SegmentCursor(seg, HEADER_BYTES);
            if (variantIdsInt != null) {
                cur.get(variantIdsInt);
            } else {
                cur.get(variantIdsLong);
            }
            cur.get(beatmapCodes).get(modCodes).get(starRating).get(pp);
            getIfNotNull(cur, explicitHp);
            getIfNotNull(cur, explicitCs);
            getIfNotNull(cur, explicitOd);
            getIfNotNull(cur, explicitAr);
            getIfNotNull(cur, explicitBpm);
            getIfNotNull(cur, explicitLen);
        });

        var bmBatch = CompletableFuture.runAsync(() -> {
            SegmentCursor cur = new SegmentCursor(seg, off.bmOff());
            cur.get(bmSetCodes).get(statusCodes).get(year).get(maxCombo).get(objectCount).get(nmRows)
                    .get(nmPpAim).get(nmPpSpeed).get(nmPpAcc);
            getIfNotNull(cur, baseHp);
            getIfNotNull(cur, baseCs);
            getIfNotNull(cur, baseOd);
            getIfNotNull(cur, baseAr);
            getIfNotNull(cur, baseBpm);
            getIfNotNull(cur, baseLen);
            cur.get(nmPreds).get(hasPred).get(hasComplete);
        });

        MetaPayload meta;
        try {
            byte[] metaBytes = new byte[(int) header.metadataBytes()];
            new SegmentCursor(seg, off.metaOff()).get(metaBytes);
            meta = deserializeMetadata(metaBytes, bms, header.beatmapIdsAreInt());
        } finally {
            CompletableFuture.allOf(variantBatch, bmBatch).join();
        }

        var cols = new VariantTable.VariantColumns(
                rows, variantIdsInt, variantIdsLong, beatmapCodes, modCodes, starRating, pp, mask,
                baseHp, baseCs, baseOd, baseAr, baseBpm, baseLen,
                explicitHp, explicitCs, explicitOd, explicitAr, explicitBpm, explicitLen,
                coldPpSeg, null, null, null, null);
        var bmCols = new VariantTable.BeatmapColumns(
                bmSetCodes, statusCodes, year, maxCombo, objectCount, nmRows, nmPpAim, nmPpSpeed, nmPpAcc);
        var preds = new VariantTable.NmPredictionColumns(nmPreds, hasPred, hasComplete);
        return VariantTable.fromCache(cols, bmCols, meta.dicts(), preds, meta.searchIndex(), meta.scaling());
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicUnsupported) {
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
            if (table.beatmapIdIndex.isNumeric()) {
                BeatmapSearchIndex.writeInts(out, table.beatmapIdIndex.numericIds());
            } else {
                BeatmapSearchIndex.writeStringArray(out, table.beatmapIdIndex.stringIds());
            }
            for (String[] col : new String[][]{
                    table.beatmapsetIds, table.modNames, table.statusNames,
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

    private static MetaPayload deserializeMetadata(byte[] metaBytes, int bms, boolean beatmapIdsNumeric) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(new ByteArrayInputStream(metaBytes), STREAM_BUFFER_BYTES))) {
            int setCount = in.readInt(), modCount = in.readInt(), statusCount = in.readInt();
            BeatmapIdIndex bmIdIndex = beatmapIdsNumeric
                    ? BeatmapIdIndex.fromInts(BeatmapSearchIndex.readInts(in, bms))
                    : BeatmapIdIndex.fromStrings(BeatmapSearchIndex.readStringArray(in, bms));
            String[] beatmapsetIds = BeatmapSearchIndex.readStringArray(in, setCount);
            String[] modNames = BeatmapSearchIndex.readStringArray(in, modCount);
            String[] statusNames = BeatmapSearchIndex.readStringArray(in, statusCount);

            // Deduplicate metadata strings across difficulties of the same beatmapset (~524k fewer String instances).
            Map<String, String> internPool = new HashMap<>(Math.max(64, bms));
            String[] titles = BeatmapSearchIndex.readInternedStringArray(in, bms, internPool);
            String[] artists = BeatmapSearchIndex.readInternedStringArray(in, bms, internPool);
            String[] creators = BeatmapSearchIndex.readInternedStringArray(in, bms, internPool);
            String[] versions = BeatmapSearchIndex.readInternedStringArray(in, bms, internPool);

            double[] means = new double[ContentSimilarity.NUM_FEATURES];
            double[] stds = new double[ContentSimilarity.NUM_FEATURES];
            for (int i = 0; i < means.length; i++) {
                means[i] = in.readDouble();
            }
            for (int i = 0; i < stds.length; i++) {
                stds[i] = in.readDouble();
            }
            BeatmapSearchIndex searchIndex = BeatmapSearchIndex.readFrom(in, titles, artists, creators, versions);
            var dicts = new VariantTable.BeatmapDictionaries(
                    bmIdIndex, beatmapsetIds, modNames, statusNames, titles, artists, creators, versions);
            return new MetaPayload(dicts, new ContentSimilarity.ReferenceScaling(means, stds), searchIndex);
        }
    }

    private static boolean hasBit(int mask, int bit) {
        return (mask & bit) != 0;
    }

    private static void putIfNotNull(SegmentCursor cur, float[] arr) {
        if (arr != null) {
            cur.put(arr);
        }
    }

    private static void getIfNotNull(SegmentCursor cur, float[] arr) {
        if (arr != null) {
            cur.get(arr);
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
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException ignored) {}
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
                off += (long) len * layout.byteSize();
            }
            return this;
        }

        private SegmentCursor copyFrom(Object array, ValueLayout layout, int len) {
            if (len > 0) {
                MemorySegment.copy(seg, layout, off, array, 0, len);
                off += (long) len * layout.byteSize();
            }
            return this;
        }
    }
}
