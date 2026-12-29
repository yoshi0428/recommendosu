package com.recommendosu.backend.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Approximate string search index over beatmap metadata (title, artist, creator, version)
 * backed by length-ordered Compressed Sparse Row (CSR) postings, 64-bit character-mask pruning,
 * and a flat UTF-8 text slab for raw/spaceless fallback queries.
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
    private final byte[] textSlab;
    private final int[] textOffsets;
    private final String[] words;
    private final long[] wordMasks;
    private final int[] postingOffsets;
    private final int[] allPostings;
    private final int[] lenOffsets;

    public BeatmapSearchIndex(int numBeatmaps, String[] titles, String[] artists, String[] creators, String[] versions) {
        this(numBeatmaps, i -> titles[i], i -> artists[i], i -> creators[i], i -> versions[i]);
    }

    BeatmapSearchIndex(
            int numBeatmaps,
            IntFunction<String> titleAt,
            IntFunction<String> artistAt,
            IntFunction<String> creatorAt,
            IntFunction<String> versionAt
    ) {
        long startNs = System.nanoTime();
        this.numBeatmaps = numBeatmaps;

        ByteArrayOutputStream slab = new ByteArrayOutputStream(Math.max(256, numBeatmaps * 48));
        int[] tOffsets = new int[numBeatmaps + 1];
        Map<String, IntList> postings = HashMap.newHashMap(Math.max(16, numBeatmaps / 3));
        StringBuilder combined = new StringBuilder(128);

        for (int code = 0; code < numBeatmaps; code++) {
            combined.setLength(0);
            appendPart(combined, titleAt.apply(code));
            appendPart(combined, artistAt.apply(code));
            appendPart(combined, creatorAt.apply(code));
            appendPart(combined, versionAt.apply(code));
            String normalized = normalizeText(combined.toString());
            if (!normalized.isEmpty()) {
                slab.writeBytes(normalized.getBytes(StandardCharsets.UTF_8));
                for (String token : extractIndexTokens(normalized)) {
                    postings.computeIfAbsent(token, _ -> new IntList()).add(code);
                }
            }
            tOffsets[code + 1] = slab.size();
        }

        BuiltVocabulary vocab = buildLengthSortedVocabulary(postings);
        this.textSlab = slab.toByteArray();
        this.textOffsets = tOffsets;
        this.words = vocab.words;
        this.wordMasks = vocab.wordMasks;
        this.postingOffsets = vocab.postingOffsets;
        this.allPostings = vocab.allPostings;
        this.maxWordLen = vocab.maxWordLen;
        this.lenOffsets = vocab.lenOffsets;

        if (log.isInfoEnabled()) {
            log.info("Built beatmap search index ({} beatmaps, {} words) in {}s",
                    numBeatmaps, words.length, String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
        }
    }

    private BeatmapSearchIndex(int numBeatmaps, byte[] textSlab, int[] textOffsets, BuiltVocabulary vocab) {
        this.numBeatmaps = numBeatmaps;
        this.maxWordLen = vocab.maxWordLen;
        this.textSlab = textSlab;
        this.textOffsets = textOffsets;
        this.words = vocab.words;
        this.wordMasks = vocab.wordMasks;
        this.postingOffsets = vocab.postingOffsets;
        this.allPostings = vocab.allPostings;
        this.lenOffsets = vocab.lenOffsets;
    }

    private static final class BuiltVocabulary {
        final String[] words;
        final long[] wordMasks;
        final int[] postingOffsets;
        final int[] allPostings;
        final int maxWordLen;
        final int[] lenOffsets;

        BuiltVocabulary(
                String[] words, long[] wordMasks, int[] postingOffsets,
                int[] allPostings, int maxWordLen, int[] lenOffsets
        ) {
            this.words = words;
            this.wordMasks = wordMasks;
            this.postingOffsets = postingOffsets;
            this.allPostings = allPostings;
            this.maxWordLen = maxWordLen;
            this.lenOffsets = lenOffsets;
        }
    }

    private static BuiltVocabulary buildLengthSortedVocabulary(Map<String, IntList> postings) {
        int wordCount = postings.size();
        int maxLen = 0;
        int totalPostings = 0;
        for (Map.Entry<String, IntList> e : postings.entrySet()) {
            maxLen = Math.max(maxLen, e.getKey().length());
            totalPostings += e.getValue().size;
        }

        int[] counts = new int[maxLen + 1];
        for (String word : postings.keySet()) {
            counts[word.length()]++;
        }
        int[] lenOff = new int[maxLen + 2];
        for (int len = 0; len <= maxLen; len++) {
            lenOff[len + 1] = lenOff[len] + counts[len];
        }

        String[] wordArr = new String[wordCount];
        long[] maskArr = new long[wordCount];
        IntList[] listsById = new IntList[wordCount];
        int[] cursor = Arrays.copyOf(lenOff, maxLen + 1);
        for (Map.Entry<String, IntList> e : postings.entrySet()) {
            String word = e.getKey();
            int wid = cursor[word.length()]++;
            wordArr[wid] = word;
            maskArr[wid] = charMask(word);
            listsById[wid] = e.getValue();
        }

        int[] offsets = new int[wordCount + 1];
        int[] flatPostings = new int[totalPostings];
        int pos = 0;
        for (int wid = 0; wid < wordCount; wid++) {
            offsets[wid] = pos;
            IntList list = listsById[wid];
            System.arraycopy(list.data, 0, flatPostings, pos, list.size);
            pos += list.size;
        }
        offsets[wordCount] = pos;
        return new BuiltVocabulary(wordArr, maskArr, offsets, flatPostings, maxLen, lenOff);
    }

    /** @return number of unique indexed vocabulary words */
    public int wordCount() {
        return words.length;
    }

    void writeTo(CatalogBinaryIO.ChannelWriter out) throws IOException {
        out.writeInt(numBeatmaps);
        out.writeInt(maxWordLen);
        out.writeInt(textSlab.length);
        out.writeBytes(textSlab);
        out.writeInts(textOffsets);
        out.writeInt(words.length);
        out.writeStringArray(words);
        out.writeLongs(wordMasks);
        out.writeInts(postingOffsets);
        out.writeInt(allPostings.length);
        out.writeInts(allPostings);
        out.writeInts(lenOffsets);
    }

    static BeatmapSearchIndex readFrom(CatalogBinaryIO.SegmentReader in) throws IOException {
        long startNs = System.nanoTime();
        int numBeatmaps = in.readInt();
        int maxWordLen = in.readInt();
        if (numBeatmaps < 0 || maxWordLen < 0) {
            throw new IOException("Invalid search index header");
        }
        byte[] textSlab = in.readBytes(in.readInt());
        int[] textOffsets = in.readInts(numBeatmaps + 1);
        int wordCount = in.readInt();
        if (wordCount < 0) {
            throw new IOException("Invalid search index word count");
        }
        var vocab = new BuiltVocabulary(
                in.readStringArray(wordCount), in.readLongs(wordCount), in.readInts(wordCount + 1),
                in.readInts(in.readInt()), maxWordLen, in.readInts(maxWordLen + 2));
        var index = new BeatmapSearchIndex(numBeatmaps, textSlab, textOffsets, vocab);
        if (log.isInfoEnabled()) {
            log.info("Loaded beatmap search index from cache ({} beatmaps, {} words) in {}s",
                    numBeatmaps, wordCount, String.format(Locale.US, "%.2f", (System.nanoTime() - startNs) / 1e9));
        }
        return index;
    }

    /** Lowercases text and strips diacritics via NFKD decomposition. */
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

    /** Normalizes a search query and splits it on whitespace, stripping outer wrapper punctuation. */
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

    /** Extracts cleaned whitespace words and inner alphanumeric subtokens for indexing. */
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

    /** Computes a 64-bit character-presence signature used to prune substring and fuzzy candidates. */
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

    /** Allowed Damerau-Levenshtein edit budget: 0 for len <= 3, 1 for 4..6, 2 for >= 7. */
    public static int maxEditsForToken(int length) {
        if (length <= EXACT_ONLY_MAX_LEN) {
            return 0;
        }
        return length <= ONE_EDIT_MAX_LEN ? 1 : 2;
    }

    /** Checks whether optimal string alignment (Damerau-Levenshtein) distance is at most {@code maxDist}. */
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
        for (int j = 0; j <= bLen; j++) {
            scratch[stride + j] = j;
        }
        for (int i = 1; i <= aLen; i++) {
            if (computeBandedRow(a, b, bLen, i, maxDist, scratch) > maxDist) {
                return false;
            }
        }
        int finalRow = ((aLen + 1) % 3) * stride;
        return scratch[finalRow + bLen] <= maxDist;
    }

    private static int computeBandedRow(String a, String b, int bLen, int i, int maxDist, int[] scratch) {
        int stride = bLen + 1;
        int prev2 = ((i - 1) % 3) * stride;
        int prev = (i % 3) * stride;
        int curr = ((i + 1) % 3) * stride;
        Arrays.fill(scratch, curr, curr + stride, maxDist + 1);
        int bandStart = Math.max(1, i - maxDist);
        int bandEnd = Math.min(bLen, i + maxDist);
        if (bandStart == 1) {
            scratch[curr] = i;
        }
        char charA = a.charAt(i - 1);
        int rowMin = scratch[curr];
        for (int j = bandStart; j <= bandEnd; j++) {
            int cost = charA == b.charAt(j - 1) ? 0 : 1;
            int best = Math.min(
                    Math.min(scratch[prev + j] + 1, scratch[curr + j - 1] + 1),
                    scratch[prev + j - 1] + cost);
            if (i > 1 && j > 1 && charA == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                best = Math.min(best, scratch[prev2 + j - 2] + 1);
            }
            scratch[curr + j] = best;
            rowMin = Math.min(rowMin, best);
        }
        return rowMin;
    }

    /** Evaluates a multi-token query with AND semantics and returns a per-beatmap match mask. */
    public boolean[] matchMask(String query) {
        return matchMask(tokenizeQuery(query));
    }

    private boolean[] matchMask(List<String> tokens) {
        if (numBeatmaps == 0) {
            return new boolean[0];
        }
        if (tokens.isEmpty()) {
            boolean[] all = new boolean[numBeatmaps];
            Arrays.fill(all, true);
            return all;
        }
        // Single-token fast path avoids the full-catalog Arrays.fill(true) + intersection pass.
        boolean[] mask = matchToken(tokens.getFirst());
        if (tokens.size() == 1) {
            return mask;
        }
        for (int t = 1; t < tokens.size(); t++) {
            if (!intersectMask(mask, matchToken(tokens.get(t)))) {
                return mask;
            }
        }
        return mask;
    }

    private static boolean intersectMask(boolean[] mask, boolean[] tokenMask) {
        boolean any = false;
        for (int i = 0; i < mask.length; i++) {
            mask[i] &= tokenMask[i];
            if (mask[i]) {
                any = true;
            }
        }
        return any;
    }

    /** Returns the 0-based positions in {@code input} matching {@code query} (all positions when blank). */
    public int[] filterPositions(VariantTable.VariantRows input, String query) {
        boolean[] bmMask = matchMask(tokenizeQuery(query));
        VariantTable table = input.table();
        int[] rows = input.rows();
        int[] matchedPositions = new int[rows.length];
        int count = 0;
        for (int pos = 0; pos < rows.length; pos++) {
            if (bmMask[table.beatmapCode(rows[pos])]) {
                matchedPositions[count++] = pos;
            }
        }
        return Arrays.copyOf(matchedPositions, count);
    }

    private boolean[] matchToken(String token) {
        boolean[] mask = new boolean[numBeatmaps];
        int tokenLen = token.length();
        long tokenMask = charMask(token);
        IntList wordIds = new IntList();

        if (tokenLen <= SHORT_PREFIX_MAX_LEN) {
            // 1-2 char queries only match prefixes to avoid matching almost the entire catalog via substrings.
            collectPrefixMatches(token, tokenLen, wordIds);
        } else {
            int maxDist = maxEditsForToken(tokenLen);
            if (maxDist == 0) {
                collectSubstringMatches(token, tokenLen, tokenMask, wordIds);
            } else {
                collectMergedSubstringAndFuzzy(token, tokenLen, tokenMask, maxDist, wordIds);
            }
        }

        markPostings(wordIds, mask);

        // Fall back to full-text (and spaceless for >= 5 chars) scan when a query spans word boundaries (e.g. "freedomdive").
        if (wordIds.size == 0 && tokenLen >= RAW_FALLBACK_MIN_LEN) {
            applyRawFallback(token, tokenLen, mask);
        }
        return mask;
    }

    private int lenStart(int len) {
        if (len <= 0) {
            return 0;
        }
        return len > maxWordLen ? words.length : lenOffsets[len];
    }

    private void collectPrefixMatches(String token, int tokenLen, IntList outWordIds) {
        for (int wid = lenStart(tokenLen), end = words.length; wid < end; wid++) {
            if (words[wid].startsWith(token)) {
                outWordIds.add(wid);
            }
        }
    }

    private void collectSubstringMatches(String token, int tokenLen, long tokenMask, IntList outWordIds) {
        for (int wid = lenStart(tokenLen), end = words.length; wid < end; wid++) {
            if ((tokenMask & ~wordMasks[wid]) == 0L && words[wid].contains(token)) {
                outWordIds.add(wid);
            }
        }
    }

    private void collectMergedSubstringAndFuzzy(
            String token, int tokenLen, long tokenMask, int maxDist, IntList outWordIds
    ) {
        int minLen = Math.max(1, tokenLen - maxDist);
        int maxFuzzyLen = Math.min(maxWordLen, tokenLen + maxDist);
        int[] scratch = maxDist > 1 ? new int[(maxFuzzyLen + 1) * 3] : null;

        int shortStart = lenStart(minLen);
        int midStart = lenStart(tokenLen);
        int longStart = lenStart(maxFuzzyLen + 1);

        // Band 1: shorter words [tokenLen - maxDist, tokenLen - 1] -> fuzzy only.
        for (int wid = shortStart; wid < midStart; wid++) {
            if (matchesFuzzyWord(token, tokenLen, tokenMask, maxDist, wid, scratch)) {
                outWordIds.add(wid);
            }
        }
        // Band 2: same-or-slightly-longer words [tokenLen, tokenLen + maxDist] -> substring OR fuzzy.
        for (int wid = midStart; wid < longStart; wid++) {
            if (matchesSubstringWord(token, tokenMask, wid)
                    || matchesFuzzyWord(token, tokenLen, tokenMask, maxDist, wid, scratch)) {
                outWordIds.add(wid);
            }
        }
        // Band 3: longer words [tokenLen + maxDist + 1, maxWordLen] -> substring OR 1-edit prefix fuzzy.
        for (int wid = longStart; wid < words.length; wid++) {
            if (matchesSubstringWord(token, tokenMask, wid)
                    || matchesPrefixFuzzyWord(token, tokenLen, tokenMask, wid)) {
                outWordIds.add(wid);
            }
        }
    }

    private boolean matchesSubstringWord(String token, long tokenMask, int wid) {
        return (tokenMask & ~wordMasks[wid]) == 0L && words[wid].contains(token);
    }

    private boolean matchesFuzzyWord(
            String token, int tokenLen, long tokenMask, int maxDist, int wid, int[] scratch
    ) {
        long wMask = wordMasks[wid];
        if (Long.bitCount(tokenMask & ~wMask) > maxDist || Long.bitCount(wMask & ~tokenMask) > maxDist) {
            return false;
        }
        String w = words[wid];
        return damerauWithin(token, tokenLen, w, w.length(), maxDist, scratch);
    }

    private boolean matchesPrefixFuzzyWord(String token, int tokenLen, long tokenMask, int wid) {
        if (Long.bitCount(tokenMask & ~wordMasks[wid]) > 1) {
            return false;
        }
        String w = words[wid];
        return damerauWithin(token, tokenLen, w, tokenLen, 1, null)
                || damerauWithin(token, tokenLen, w, tokenLen + 1, 1, null);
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
        byte[] needle = token.getBytes(StandardCharsets.UTF_8);
        if (needle.length == 0) {
            return;
        }
        boolean checkSpaceless = tokenLen >= SPACELESS_FALLBACK_MIN_LEN;
        for (int bm = 0; bm < numBeatmaps; bm++) {
            int start = textOffsets[bm];
            int end = textOffsets[bm + 1];
            if (end - start < needle.length) {
                continue;
            }
            if (containsBytes(textSlab, start, end, needle)
                    || (checkSpaceless && containsBytesIgnoringSpaces(textSlab, start, end, needle))) {
                mask[bm] = true;
            }
        }
    }

    private static boolean containsBytes(byte[] hay, int start, int end, byte[] needle) {
        int nLen = needle.length;
        byte first = needle[0];
        int lastStart = end - nLen;
        for (int i = start; i <= lastStart; i++) {
            if (hay[i] == first && matchesAt(hay, i + 1, needle, 1, nLen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAt(byte[] hay, int hayPos, byte[] needle, int needlePos, int nLen) {
        for (int k = needlePos; k < nLen; k++) {
            if (hay[hayPos++] != needle[k]) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsBytesIgnoringSpaces(byte[] hay, int start, int end, byte[] needle) {
        int nLen = needle.length;
        byte first = needle[0];
        for (int i = start; i < end; i++) {
            if (hay[i] == first && matchesIgnoringSpaces(hay, i + 1, end, needle, nLen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesIgnoringSpaces(byte[] hay, int pos, int end, byte[] needle, int nLen) {
        int k = 1;
        int p = pos;
        while (k < nLen && p < end) {
            byte b = hay[p++];
            if (b == ' ') {
                continue;
            }
            if (b != needle[k]) {
                return false;
            }
            k++;
        }
        return k == nLen;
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
