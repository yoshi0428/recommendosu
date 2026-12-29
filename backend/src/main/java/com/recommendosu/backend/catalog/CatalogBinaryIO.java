package com.recommendosu.backend.catalog;

import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * Native-endian binary I/O for {@code .jcache} v6 metadata and {@link BeatmapSearchIndex}:
 * {@link ChannelWriter} streams directly to a {@link FileChannel} via a 64 KB buffer;
 * {@link SegmentReader} reads directly from a mapped {@link MemorySegment}.
 */
final class CatalogBinaryIO {
    private static final int BUFFER_BYTES = 65_536;
    private static final int STRING_SCRATCH_BYTES = 4_096;

    private CatalogBinaryIO() {}

    static final class ChannelWriter {
        private final FileChannel channel;
        private final ByteBuffer buf = ByteBuffer.allocate(BUFFER_BYTES).order(ByteOrder.nativeOrder());
        private final MemorySegment bufSeg = MemorySegment.ofBuffer(buf);
        private long bytesWritten;

        ChannelWriter(FileChannel channel) {
            this.channel = channel;
        }

        long bytesWritten() {
            return bytesWritten;
        }

        void flush() throws IOException {
            buf.flip();
            while (buf.hasRemaining()) {
                bytesWritten += channel.write(buf);
            }
            buf.clear();
        }

        private void ensureRemaining(int bytes) throws IOException {
            if (buf.remaining() < bytes) {
                flush();
            }
        }

        void writeInt(int value) throws IOException {
            ensureRemaining(Integer.BYTES);
            buf.putInt(value);
        }

        void writeDouble(double value) throws IOException {
            ensureRemaining(Double.BYTES);
            buf.putDouble(value);
        }

        void writeBytes(byte[] src) throws IOException { writeSegment(MemorySegment.ofArray(src)); }
        void writeInts(int[] src) throws IOException { writeSegment(MemorySegment.ofArray(src)); }
        void writeLongs(long[] src) throws IOException { writeSegment(MemorySegment.ofArray(src)); }
        void writeFloats(float[] src) throws IOException { writeSegment(MemorySegment.ofArray(src)); }

        private void writeSegment(MemorySegment src) throws IOException {
            long pos = 0;
            long len = src.byteSize();
            while (pos < len) {
                if (buf.remaining() == 0) {
                    flush();
                }
                int chunk = (int) Math.min(len - pos, buf.remaining());
                MemorySegment.copy(src, pos, bufSeg, buf.position(), chunk);
                buf.position(buf.position() + chunk);
                pos += chunk;
            }
        }

        void writeStringArray(String[] arr) throws IOException {
            int[] lengths = new int[arr.length];
            long totalBytes = 0;
            for (int i = 0; i < arr.length; i++) {
                String s = arr[i];
                if (s != null && !s.isEmpty()) {
                    lengths[i] = utf8ByteLength(s);
                    totalBytes += lengths[i];
                }
            }
            if (totalBytes > Integer.MAX_VALUE) {
                throw new IOException("String array exceeds 2 GiB UTF-8 limit: " + totalBytes);
            }
            writeInts(lengths);
            writeInt((int) totalBytes);
            for (int i = 0; i < arr.length; i++) {
                if (lengths[i] > 0) {
                    writeBytes(arr[i].getBytes(StandardCharsets.UTF_8));
                }
            }
        }

        private static int utf8ByteLength(String s) {
            int len = s.length();
            int bytes = 0;
            int i = 0;
            while (i < len) {
                char ch = s.charAt(i++);
                if (ch < 0x80) {
                    bytes += 1;
                } else if (ch < 0x800) {
                    bytes += 2;
                } else if (Character.isHighSurrogate(ch) && i < len && Character.isLowSurrogate(s.charAt(i))) {
                    bytes += 4;
                    i++;
                } else {
                    bytes += 3;
                }
            }
            return bytes;
        }
    }

    static final class SegmentReader {
        private final MemorySegment seg;
        private final long limit;
        private long off;
        private final byte[] scratch = new byte[STRING_SCRATCH_BYTES];

        SegmentReader(MemorySegment seg, long startOffset, long endOffset) {
            this.seg = seg;
            this.off = startOffset;
            this.limit = endOffset;
        }

        long offset() {
            return off;
        }

        private void requireBytes(long count) throws EOFException {
            if (count < 0 || off + count > limit) {
                throw new EOFException("Unexpected end of mapped cache at offset " + off + " (needed " + count + ")");
            }
        }

        int readInt() throws IOException {
            requireBytes(Integer.BYTES);
            int v = seg.get(ValueLayout.JAVA_INT_UNALIGNED, off);
            off += Integer.BYTES;
            return v;
        }

        double readDouble() throws IOException {
            requireBytes(Double.BYTES);
            double v = seg.get(ValueLayout.JAVA_DOUBLE_UNALIGNED, off);
            off += Double.BYTES;
            return v;
        }

        byte[] readBytes(int len) throws IOException {
            byte[] out = new byte[requireCount(len, 1)];
            copyOut(out, ValueLayout.JAVA_BYTE, len);
            return out;
        }

        int[] readInts(int count) throws IOException {
            int[] out = new int[requireCount(count, Integer.BYTES)];
            copyOut(out, ValueLayout.JAVA_INT_UNALIGNED, count);
            return out;
        }

        long[] readLongs(int count) throws IOException {
            long[] out = new long[requireCount(count, Long.BYTES)];
            copyOut(out, ValueLayout.JAVA_LONG_UNALIGNED, count);
            return out;
        }

        float[] readFloats(int count) throws IOException {
            float[] out = new float[requireCount(count, Float.BYTES)];
            copyOut(out, ValueLayout.JAVA_FLOAT_UNALIGNED, count);
            return out;
        }

        private int requireCount(int count, int elemBytes) throws EOFException {
            if (count < 0) {
                throw new EOFException("Negative element count: " + count);
            }
            requireBytes((long) count * elemBytes);
            return count;
        }

        private void copyOut(Object dest, ValueLayout layout, int count) {
            if (count > 0) {
                MemorySegment.copy(seg, layout, off, dest, 0, count);
                off += count * layout.byteSize();
            }
        }

        String[] readStringArray(int count) throws IOException {
            int[] lengths = readInts(count);
            int totalBytes = readInt();
            requireBytes(totalBytes);
            long expectedEnd = off + totalBytes;
            String[] out = new String[count];
            for (int i = 0; i < count; i++) {
                int len = lengths[i];
                if (len == 0) {
                    out[i] = "";
                } else {
                    requireBytes(len);
                    byte[] buf = len <= scratch.length ? scratch : new byte[len];
                    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, off, buf, 0, len);
                    off += len;
                    out[i] = new String(buf, 0, len, StandardCharsets.UTF_8);
                }
            }
            if (off != expectedEnd) {
                throw new IOException("Corrupt string array payload");
            }
            return out;
        }
    }
}
