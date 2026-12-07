package com.recommendosu.backend.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Compact bidirectional mapping between catalog beatmap IDs and dense {@code 0..beatmapCount-1} codes.
 *
 * <p>Uses primitive {@code int[]} storage and an open-addressed hash table when all IDs are canonical
 * non-negative 32-bit integers (true for all osu! beatmap IDs), saving ~12 MB of String/Integer heap
 * over {@code String[] + Map<String, Integer>}. Automatically falls back to string maps otherwise.
 */
final class BeatmapIdIndex {
    private static final int EMPTY = -1;

    private final int[] numericIds;
    private final int[] hashKeys;
    private final int[] hashVals;
    private final int hashMask;

    private final String[] stringIds;
    private final Map<String, Integer> stringMap;

    private BeatmapIdIndex(int[] numericIds, int[] hashKeys, int[] hashVals, String[] stringIds, Map<String, Integer> stringMap) {
        this.numericIds = numericIds;
        this.hashKeys = hashKeys;
        this.hashVals = hashVals;
        this.hashMask = hashKeys != null ? hashKeys.length - 1 : 0;
        this.stringIds = stringIds;
        this.stringMap = stringMap;
    }

    static BeatmapIdIndex fromStrings(String[] ids) {
        int[] parsed = tryParseAllCanonicalInts(ids);
        if (parsed != null) {
            return fromInts(parsed);
        }
        Map<String, Integer> map = new HashMap<>(ids.length * 2);
        for (int i = 0; i < ids.length; i++) {
            map.put(ids[i], i);
        }
        return new BeatmapIdIndex(null, null, null, ids, Map.copyOf(map));
    }

    static BeatmapIdIndex fromInts(int[] ids) {
        int cap = tableCapacity(ids.length);
        int[] keys = new int[cap];
        int[] vals = new int[cap];
        Arrays.fill(keys, EMPTY);
        int mask = cap - 1;
        for (int code = 0; code < ids.length; code++) {
            int id = ids[code];
            int slot = mix(id) & mask;
            while (keys[slot] != EMPTY) {
                slot = (slot + 1) & mask;
            }
            keys[slot] = id;
            vals[slot] = code;
        }
        return new BeatmapIdIndex(ids, keys, vals, null, null);
    }

    boolean isNumeric() {
        return numericIds != null;
    }

    int[] numericIds() {
        return numericIds;
    }

    String[] stringIds() {
        return stringIds;
    }

    int size() {
        return numericIds != null ? numericIds.length : stringIds.length;
    }

    int codeOf(String beatmapId) {
        if (beatmapId == null) {
            return -1;
        }
        if (numericIds != null) {
            int id = parseCanonicalNonNegativeInt(beatmapId);
            if (id < 0) {
                return -1;
            }
            int slot = mix(id) & hashMask;
            while (true) {
                int k = hashKeys[slot];
                if (k == id) {
                    return hashVals[slot];
                }
                if (k == EMPTY) {
                    return -1;
                }
                slot = (slot + 1) & hashMask;
            }
        }
        Integer code = stringMap.get(beatmapId);
        return code != null ? code : -1;
    }

    String idAt(int code) {
        return numericIds != null ? Integer.toString(numericIds[code]) : stringIds[code];
    }

    private static int[] tryParseAllCanonicalInts(String[] ids) {
        int[] out = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            int parsed = parseCanonicalNonNegativeInt(ids[i]);
            if (parsed < 0) {
                return null;
            }
            out[i] = parsed;
        }
        return out;
    }

    /** Parses canonical base-10 non-negative int (no leading zeros except "0", no sign/spaces), or -1. */
    private static int parseCanonicalNonNegativeInt(String s) {
        int len = s.length();
        if (len == 0 || len > 10) {
            return -1;
        }
        char first = s.charAt(0);
        if (first < '0' || first > '9' || (len > 1 && first == '0')) {
            return -1;
        }
        long val = first - '0';
        for (int i = 1; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10 + (c - '0');
        }
        return val <= Integer.MAX_VALUE ? (int) val : -1;
    }

    private static int tableCapacity(int n) {
        int minCap = Math.max(16, (int) (n / 0.65) + 1);
        return Integer.highestOneBit(minCap - 1) << 1;
    }

    private static int mix(int x) {
        int h = x * 0x9E3779B9;
        return h ^ (h >>> 16);
    }
}
