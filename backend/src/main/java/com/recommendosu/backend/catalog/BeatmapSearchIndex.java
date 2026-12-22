package com.recommendosu.backend.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jspecify.annotations.NonNull;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Approximate string search index over beatmap metadata (title, artist, creator, version)
 * backed by Compressed Sparse Row (CSR) postings and 64-bit character-mask pruning.
 */
public final class BeatmapSearchIndex {
    private static final Logger log = LoggerFactory.getLogger(BeatmapSearchIndex.class);

    private static final String OUTER_PUNCTUATION = "()[]{}.,!?:;\"'~`“”‘’";
    private static final Pattern WORD_SUBTOKEN_RE = Pattern.compile("[\\p{L}\\p{N}]+");
    // 64-bit mask layout: 0..25 = 'a'..'z', 26..35 = '0'..'9', 36..63 = hashed other chars.
    private static final int DIGIT_BIT_OFFSET = 26;
    private static final int OTHER_BIT_OFFSET = 36;
    private static final int OTHER_BIT_BUCKETS = 28;
    private static final int SHORT_PREFIX_MAX_LEN = 2;
    private static final int EXACT_ONLY_MAX_LEN = 3;
    private static final int ONE_EDIT_MAX_LEN = 6;
    private static final int RAW_FALLBACK_MIN_LEN = 3;
    private static final int SPACELESS_FALLBACK_MIN_LEN = 5;

    private final int numBeatmaps;
    private final int maxWordLen;
    private final String[] texts;
    private final String[] words;
    private final long[] wordMasks;
    private final int[] postingOffsets;
    private final int[] allPostings;
    private final WordEntry[][] wordsByLen;

    private record WordEntry(String word, long mask, int wordId) {}

    /**
     * Builds an inverted CSR search index across all beatmap metadata columns.
     *
     * @param numBeatmaps number of unique beatmaps ({@code titles.length})
     * @param titles per-beatmap song titles
     * @param artists per-beatmap song artists
     * @param creators per-beatmap mapper usernames
     * @param versions per-beatmap difficulty names
     */
    public BeatmapSearchIndex(int numBeatmaps, String[] titles, String[] artists, String[] creators, String[] versions) {
        long startNs = System.nanoTime();
        this.numBeatmaps = numBeatmaps;
        this.texts = new String[numBeatmaps];

        Map<String, IntList> postings = HashMap.newHashMap(Math.max(16, numBeatmaps / 3));
        for (int code = 0; code < numBeatmaps; code++) {
            StringBuilder combined = new StringBuilder();
            appendPart(combined, titles[code]);
            appendPart(combined, artists[code]);
            appendPart(combined, creators[code]);
            appendPart(combined, versions[code]);
            String normalized = normalizeText(combined.toString());
            texts[code] = normalized;
            for (String token : extractIndexTokens(normalized)) {
                postings.computeIfAbsent(token, _ -> new IntList()).add(code);
            }
        }

        int wordCount = postings.size();
        int maxLen = 0;
        int totalPostings = 0;
        int idx = 0;
        String[] wordArr = new String[wordCount];
        long[] maskArr = new long[wordCount];
        int[] offsets = new int[wordCount + 1];
        for (Map.Entry<String, IntList> e : postings.entrySet()) {
            String word = e.getKey();
            wordArr[idx] = word;
            maskArr[idx] = charMask(word);
            offsets[idx++] = totalPostings;
            totalPostings += e.getValue().size;
            maxLen = Math.max(maxLen, word.length());
        }
        offsets[wordCount] = totalPostings;

        int[] flatPostings = new int[totalPostings];
        for (int i = 0; i < wordCount; i++) {
            IntList list = postings.get(wordArr[i]);
            System.arraycopy(list.data, 0, flatPostings, offsets[i], list.size);
        }

        this.words = wordArr;
        this.wordMasks = maskArr;
        this.postingOffsets = offsets;
        this.allPostings = flatPostings;
        this.maxWordLen = maxLen;
        this.wordsByLen = buildWordsByLen(wordArr, maskArr, maxLen);

        if (log.isInfoEnabled()) {
            log.info("Built beatmap search index ({} beatmaps, {} words) in {}s",
                    numBeatmaps, wordCount, String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
        }
    }

    private BeatmapSearchIndex(
            int numBeatmaps, String[] texts, String[] words, long[] wordMasks,
            int[] postingOffsets, int[] allPostings, int maxWordLen
    ) {
        this.numBeatmaps = numBeatmaps;
        this.texts = texts;
        this.words = words;
        this.wordMasks = wordMasks;
        this.postingOffsets = postingOffsets;
        this.allPostings = allPostings;
        this.maxWordLen = maxWordLen;
        this.wordsByLen = buildWordsByLen(words, wordMasks, maxWordLen);
    }

    /** @return number of unique indexed vocabulary words */
    public int wordCount() {
        return words.length;
    }

    private static WordEntry[][] buildWordsByLen(String[] words, long[] masks, int maxLen) {
        int[] counts = new int[maxLen + 1];
        for (String w : words) {
            counts[w.length()]++;
        }
        WordEntry[][] buckets = new WordEntry[maxLen + 1][];
        for (int len = 0; len <= maxLen; len++) {
            buckets[len] = new WordEntry[counts[len]];
        }
        int[] cursor = new int[maxLen + 1];
        for (int i = 0; i < words.length; i++) {
            int len = words[i].length();
            buckets[len][cursor[len]++] = new WordEntry(words[i], masks[i], i);
        }
        return buckets;
    }

    /**
     * Serializes the search index into the {@code .jcache} metadata stream using native-endian primitive arrays.
     *
     * @param out target binary output stream
     * @throws IOException if writing fails
     */
    public void writeTo(DataOutputStream out) throws IOException {
        out.writeInt(numBeatmaps);
        out.writeInt(maxWordLen);
        writeStringArray(out, texts);
        out.writeInt(words.length);
        writeStringArray(out, words);
        writeLongs(out, wordMasks);
        writeInts(out, postingOffsets);
        out.writeInt(allPostings.length);
        writeInts(out, allPostings);
    }

    /**
     * Deserializes a search index previously written by {@link #writeTo(DataOutputStream)}.
     *
     * @param in source binary input stream
     * @return reconstructed {@link BeatmapSearchIndex}
     * @throws IOException if the stream is truncated or unreadable
     */
    public static BeatmapSearchIndex readFrom(DataInputStream in) throws IOException {
        long startNs = System.nanoTime();
        int numBeatmaps = in.readInt();
        int maxWordLen = in.readInt();
        String[] texts = readStringArray(in, numBeatmaps);
        int wordCount = in.readInt();
        String[] words = readStringArray(in, wordCount);
        long[] wordMasks = readLongs(in, wordCount);
        int[] postingOffsets = readInts(in, wordCount + 1);
        int[] allPostings = readInts(in, in.readInt());
        var index = new BeatmapSearchIndex(numBeatmaps, texts, words, wordMasks, postingOffsets, allPostings, maxWordLen);
        if (log.isInfoEnabled()) {
            log.info("Loaded beatmap search index from cache ({} beatmaps, {} words) in {}s",
                    numBeatmaps, wordCount, String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
        }
        return index;
    }

    private static void writeInts(DataOutputStream out, int[] a) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(a.length * Integer.BYTES).order(ByteOrder.nativeOrder());
        buf.asIntBuffer().put(a);
        out.write(buf.array());
    }

    private static int[] readInts(DataInputStream in, int n) throws IOException {
        int[] a = new int[n];
        ByteBuffer.wrap(readExactly(in, n * Integer.BYTES)).order(ByteOrder.nativeOrder()).asIntBuffer().get(a);
        return a;
    }

    private static void writeLongs(DataOutputStream out, long[] a) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(a.length * Long.BYTES).order(ByteOrder.nativeOrder());
        buf.asLongBuffer().put(a);
        out.write(buf.array());
    }

    private static long[] readLongs(DataInputStream in, int n) throws IOException {
        long[] a = new long[n];
        ByteBuffer.wrap(readExactly(in, n * Long.BYTES)).order(ByteOrder.nativeOrder()).asLongBuffer().get(a);
        return a;
    }

    private static byte[] readExactly(DataInputStream in, int byteCount) throws IOException {
        byte[] bytes = in.readNBytes(byteCount);
        if (bytes.length != byteCount) {
            throw new EOFException("Expected " + byteCount + " bytes, got " + bytes.length);
        }
        return bytes;
    }

    static void writeStringArray(DataOutputStream out, String[] arr) throws IOException {
        byte[][] encoded = new byte[arr.length][];
        int[] lengths = new int[arr.length];
        int totalBytes = 0;
        for (int i = 0; i < arr.length; i++) {
            String s = arr[i];
            if (s != null && !s.isEmpty()) {
                encoded[i] = s.getBytes(StandardCharsets.UTF_8);
                lengths[i] = encoded[i].length;
                totalBytes += lengths[i];
            }
        }
        writeInts(out, lengths);
        out.writeInt(totalBytes);
        for (int i = 0; i < arr.length; i++) {
            if (lengths[i] > 0) {
                out.write(encoded[i]);
            }
        }
    }

    static String[] readStringArray(DataInputStream in, int count) throws IOException {
        int[] lengths = readInts(in, count);
        byte[] blob = readExactly(in, in.readInt());
        String[] out = new String[count];
        int pos = 0;
        for (int i = 0; i < count; i++) {
            int len = lengths[i];
            out[i] = len == 0 ? "" : new String(blob, pos, len, StandardCharsets.UTF_8);
            pos += len;
        }
        return out;
    }

    /**
     * Lowercases text and strips diacritics via NFKD decomposition so accented characters match ASCII queries.
     *
     * @param text raw string (may be {@code null})
     * @return normalized lowercase string without combining marks
     */
    public static String normalizeText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String decomposed = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char ch = decomposed.charAt(i);
            if (Character.getType(ch) != Character.NON_SPACING_MARK) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * Normalizes a user search query and splits it on whitespace, stripping outer wrapper punctuation per token.
     *
     * @param query raw search query string (may be {@code null})
     * @return list of normalized query tokens
     */
    public static List<String> tokenizeQuery(String query) {
        String normalized = normalizeText(query);
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        for (String piece : normalized.split("\\s+")) {
            if (!piece.isEmpty()) {
                tokens.add(cleanPiece(piece));
            }
        }
        return tokens;
    }

    /**
     * Extracts both whitespace-delimited cleaned words and inner alphanumeric subtokens
     * (e.g. {@code "re:zero"} -> {@code "re:zero"}, {@code "re"}, {@code "zero"}) for indexing.
     *
     * @param normalizedText output of {@link #normalizeText(String)}
     * @return set of unique index tokens
     */
    public static Set<String> extractIndexTokens(String normalizedText) {
        Set<String> tokens = new HashSet<>();
        if (normalizedText.isEmpty()) {
            return tokens;
        }
        for (String piece : normalizedText.split("\\s+")) {
            if (piece.isEmpty()) {
                continue;
            }
            String cleaned = cleanPiece(piece);
            if (!cleaned.isEmpty()) {
                tokens.add(cleaned);
            }
            Matcher m = WORD_SUBTOKEN_RE.matcher(piece);
            while (m.find()) {
                tokens.add(m.group());
            }
        }
        return tokens;
    }

    /**
     * Computes a 64-bit character-presence signature used to prune substring and edit-distance candidates
     * before inspecting strings.
     *
     * @param text normalized token
     * @return 64-bit presence bitmask
     */
    public static long charMask(String text) {
        long mask = 0L;
        for (int i = 0; i < text.length(); i++) {
            int ch = text.charAt(i);
            if (ch >= 'a' && ch <= 'z') {
                mask |= 1L << (ch - 'a');
            } else if (ch >= '0' && ch <= '9') {
                mask |= 1L << (DIGIT_BIT_OFFSET + ch - '0');
            } else {
                mask |= 1L << (OTHER_BIT_OFFSET + (ch % OTHER_BIT_BUCKETS));
            }
        }
        return mask;
    }

    /**
     * Returns the maximum allowed Damerau-Levenshtein edit distance for a query token of {@code length}:
     * {@code 0} for length {@code <= 3}, {@code 1} for {@code 4..6}, and {@code 2} for {@code >= 7}.
     *
     * @param length token character length
     * @return allowed edit budget ({@code 0}, {@code 1}, or {@code 2})
     */
    public static int maxEditsForToken(int length) {
        if (length <= EXACT_ONLY_MAX_LEN) {
            return 0;
        }
        return length <= ONE_EDIT_MAX_LEN ? 1 : 2;
    }

    /**
     * Checks whether optimal string alignment (Damerau-Levenshtein) distance between {@code a} and {@code b}
     * is at most {@code maxDist}.
     *
     * @param a first string
     * @param b second string
     * @param maxDist maximum edit distance inclusive
     * @return {@code true} if {@code distance(a, b) <= maxDist}
     */
    public static boolean damerauWithin(String a, String b, int maxDist) {
        int[] scratch = maxDist > 1 ? new int[(b.length() + 1) * 3] : null;
        return damerauWithin(a, a.length(), b, b.length(), maxDist, scratch);
    }

    /** Allocation-free Damerau-Levenshtein check over {@code a[0..aLen)} and {@code b[0..bLen)}. */
    private static boolean damerauWithin(String a, int aLen, String b, int bLen, int maxDist, int[] scratch) {
        if (Math.abs(aLen - bLen) > maxDist) {
            return false;
        }
        if (aLen == bLen && a.regionMatches(0, b, 0, aLen)) {
            return true;
        }
        if (maxDist <= 0) {
            return false;
        }
        return maxDist == 1 ? damerauWithinOne(a, aLen, b, bLen) : damerauWithinBanded(a, aLen, b, bLen, maxDist, scratch);
    }

    private static boolean damerauWithinOne(String a, int aLen, String b, int bLen) {
        if (aLen == bLen) {
            return damerauWithinOneSameLength(a, b, aLen);
        }
        String shorter = aLen < bLen ? a : b;
        String longer = aLen < bLen ? b : a;
        int shorterLen = Math.min(aLen, bLen);
        int i = 0;
        while (i < shorterLen && shorter.charAt(i) == longer.charAt(i)) {
            i++;
        }
        while (i < shorterLen && shorter.charAt(i) == longer.charAt(i + 1)) {
            i++;
        }
        return i == shorterLen;
    }

    private static boolean damerauWithinOneSameLength(String a, String b, int len) {
        int firstDiff = -1;
        int secondDiff = -1;
        for (int i = 0; i < len; i++) {
            if (a.charAt(i) != b.charAt(i)) {
                if (firstDiff < 0) {
                    firstDiff = i;
                } else if (secondDiff < 0) {
                    secondDiff = i;
                } else {
                    return false;
                }
            }
        }
        if (secondDiff < 0) {
            return firstDiff >= 0;
        }
        return secondDiff == firstDiff + 1
                && a.charAt(firstDiff) == b.charAt(secondDiff)
                && a.charAt(secondDiff) == b.charAt(firstDiff);
    }

    /** Banded 3-row rolling DP; requires {@code scratch.length >= (bLen + 1) * 3}. */
    private static boolean damerauWithinBanded(String a, int aLen, String b, int bLen, int maxDist, int[] scratch) {
        int stride = bLen + 1;
        int prev2 = 0;
        int prev = stride;
        int curr = stride * 2;
        int sentinel = maxDist + 1;
        for (int j = 0; j <= bLen; j++) {
            scratch[prev + j] = j;
        }
        for (int i = 1; i <= aLen; i++) {
            char charA = a.charAt(i - 1);
            int bandStart = Math.max(1, i - maxDist);
            int bandEnd = Math.min(bLen, i + maxDist);
            Arrays.fill(scratch, curr, curr + stride, sentinel);
            if (bandStart == 1) {
                scratch[curr] = i;
            }
            int rowMin = scratch[curr];
            for (int j = bandStart; j <= bandEnd; j++) {
                int cost = charA == b.charAt(j - 1) ? 0 : 1;
                int best = Math.min(Math.min(scratch[prev + j] + 1, scratch[curr + j - 1] + 1), scratch[prev + j - 1] + cost);
                if (i > 1 && j > 1 && charA == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    best = Math.min(best, scratch[prev2 + j - 2] + 1);
                }
                scratch[curr + j] = best;
                rowMin = Math.min(rowMin, best);
            }
            if (rowMin > maxDist) {
                return false;
            }
            int rotated = prev2;
            prev2 = prev;
            prev = curr;
            curr = rotated;
        }
        return scratch[prev + bLen] <= maxDist;
    }

    /**
     * Evaluates a multi-token query with AND semantics across tokens and returns a per-beatmap match mask.
     *
     * @param query raw search query string (blank matches every beatmap)
     * @return boolean array of length {@code numBeatmaps}
     */
    public boolean[] matchMask(String query) {
        return matchMask(tokenizeQuery(query));
    }

    private boolean[] matchMask(List<String> tokens) {
        boolean[] mask = new boolean[numBeatmaps];
        Arrays.fill(mask, true);
        if (tokens.isEmpty() || numBeatmaps == 0) {
            return mask;
        }
        for (String token : tokens) {
            boolean[] tokenMask = matchToken(token);
            boolean any = false;
            for (int i = 0; i < numBeatmaps; i++) {
                mask[i] &= tokenMask[i];
                if (mask[i]) {
                    any = true;
                }
            }
            if (!any) {
                return mask;
            }
        }
        return mask;
    }

    /**
     * Filtered recommendation subset paired with original 0-based rank positions for feedback attribution.
     *
     * @param rows matching recommendation rows in their original relative order
     * @param positions original 0-based indices into the unfiltered input, or {@code null} when the query was blank
     */
    public record FilterResult(VariantTable.VariantRows rows, int[] positions) {
        @Override
        public boolean equals(Object obj) {
            return obj instanceof FilterResult(var otherRows, var otherPositions)
                    && java.util.Objects.equals(rows, otherRows)
                    && Arrays.equals(positions, otherPositions);
        }

        @Override
        public int hashCode() {
            return 31 * java.util.Objects.hashCode(rows) + Arrays.hashCode(positions);
        }

        @Override
        @NonNull
        public String toString() {
            return "FilterResult[rows=" + rows + ", positions=" + Arrays.toString(positions) + "]";
        }
    }

    /**
     * Filters ranked recommendation rows against {@code query} while preserving original rank order and positions.
     *
     * @param input ranked unfiltered recommendation rows
     * @param query raw search query string
     * @return filtered {@link FilterResult}
     */
    public FilterResult filterRows(VariantTable.VariantRows input, String query) {
        List<String> tokens = tokenizeQuery(query);
        if (tokens.isEmpty()) {
            return new FilterResult(input, null);
        }
        boolean[] bmMask = matchMask(tokens);
        int[] bmCodes = input.table().beatmapCodes;
        int[] rows = input.rows();
        int[] matchedPositions = new int[rows.length];
        int count = 0;
        for (int pos = 0; pos < rows.length; pos++) {
            if (bmMask[bmCodes[rows[pos]]]) {
                matchedPositions[count++] = pos;
            }
        }
        int[] trimmed = Arrays.copyOf(matchedPositions, count);
        return new FilterResult(input.select(trimmed), trimmed);
    }

    private boolean[] matchToken(String token) {
        boolean[] mask = new boolean[numBeatmaps];
        if (numBeatmaps == 0) {
            return mask;
        }
        int tokenLen = token.length();
        long tokenMask = charMask(token);
        IntList wordIds = new IntList();

        if (tokenLen <= SHORT_PREFIX_MAX_LEN) {
            // 1-2 char queries only match prefixes to avoid matching almost the entire catalog via substrings.
            collectPrefixMatches(token, tokenLen, wordIds);
        } else {
            collectSubstringMatches(token, tokenLen, tokenMask, wordIds);
            int maxDist = maxEditsForToken(tokenLen);
            if (maxDist > 0) {
                collectFuzzyMatches(token, tokenLen, tokenMask, maxDist, wordIds);
            }
        }

        markPostings(wordIds, mask);

        // Fall back to full-text (and spaceless for >= 5 chars) scan when a query spans word boundaries (e.g. "freedomdive").
        if (wordIds.size == 0 && tokenLen >= RAW_FALLBACK_MIN_LEN) {
            applyRawFallback(token, tokenLen, mask);
        }
        return mask;
    }

    private void collectPrefixMatches(String token, int tokenLen, IntList outWordIds) {
        for (int len = tokenLen; len <= maxWordLen; len++) {
            for (WordEntry e : wordsByLen[len]) {
                if (e.word.startsWith(token)) {
                    outWordIds.add(e.wordId);
                }
            }
        }
    }

    private void collectSubstringMatches(String token, int tokenLen, long tokenMask, IntList outWordIds) {
        for (int len = tokenLen; len <= maxWordLen; len++) {
            for (WordEntry e : wordsByLen[len]) {
                if ((tokenMask & ~e.mask) == 0L && e.word.contains(token)) {
                    outWordIds.add(e.wordId);
                }
            }
        }
    }

    private void markPostings(IntList wordIds, boolean[] mask) {
        for (int i = 0; i < wordIds.size; i++) {
            int wid = wordIds.data[i];
            int end = postingOffsets[wid + 1];
            for (int p = postingOffsets[wid]; p < end; p++) {
                mask[allPostings[p]] = true;
            }
        }
    }

    private void applyRawFallback(String token, int tokenLen, boolean[] mask) {
        boolean checkSpaceless = tokenLen >= SPACELESS_FALLBACK_MIN_LEN;
        for (int bm = 0; bm < numBeatmaps; bm++) {
            String text = texts[bm];
            if (text.contains(token) || (checkSpaceless && text.replace(" ", "").contains(token))) {
                mask[bm] = true;
            }
        }
    }

    private void collectFuzzyMatches(String token, int tokenLen, long tokenMask, int maxDist, IntList outWordIds) {
        int minLen = Math.max(1, tokenLen - maxDist);
        int maxLen = Math.min(maxWordLen, tokenLen + maxDist);
        int[] scratch = maxDist > 1 ? new int[(maxLen + 1) * 3] : null;
        for (int len = minLen; len <= maxLen; len++) {
            for (WordEntry e : wordsByLen[len]) {
                // Each missing unique character requires at least 1 edit in either direction.
                if (Long.bitCount(tokenMask & ~e.mask) <= maxDist
                        && Long.bitCount(e.mask & ~tokenMask) <= maxDist
                        && damerauWithin(token, tokenLen, e.word, len, maxDist, scratch)) {
                    outWordIds.add(e.wordId);
                }
            }
        }
        collectPrefixFuzzyMatches(token, tokenLen, tokenMask, maxDist, outWordIds);
    }

    private void collectPrefixFuzzyMatches(String token, int tokenLen, long tokenMask, int maxDist, IntList outWordIds) {
        // Prefix-fuzzy match against longer words (<= 1 edit in leading tokenLen or tokenLen+1 chars).
        for (int len = tokenLen + maxDist + 1; len <= maxWordLen; len++) {
            for (WordEntry e : wordsByLen[len]) {
                if (Long.bitCount(tokenMask & ~e.mask) <= 1
                        && (damerauWithin(token, tokenLen, e.word, tokenLen, 1, null)
                        || damerauWithin(token, tokenLen, e.word, tokenLen + 1, 1, null))) {
                    outWordIds.add(e.wordId);
                }
            }
        }
    }

    private static String cleanPiece(String piece) {
        int start = 0;
        int end = piece.length();
        while (start < end && OUTER_PUNCTUATION.indexOf(piece.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && OUTER_PUNCTUATION.indexOf(piece.charAt(end - 1)) >= 0) {
            end--;
        }
        return start == end ? piece : piece.substring(start, end);
    }

    private static void appendPart(StringBuilder sb, String part) {
        if (part != null && !part.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(part);
        }
    }

    private static final class IntList {
        int[] data = new int[4];
        int size = 0;

        void add(int value) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = value;
        }
    }
}
