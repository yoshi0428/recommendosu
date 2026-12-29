package com.recommendosu.backend.catalog;

import java.util.Arrays;

/** Compact open-addressing primitive {@code int -> int} map for non-negative keys and values. */
public final class IntIntMap {
    private static final long EMPTY = -1L;
    private static final double MAX_LOAD_FACTOR = 0.75;

    private long[] table;
    private int mask;
    private int size;
    private int resizeThreshold;

    public IntIntMap(int expectedSize) {
        int required = Math.max(16, (int) Math.ceil(Math.max(1, expectedSize) / MAX_LOAD_FACTOR) + 1);
        int cap = Integer.highestOneBit(required - 1) << 1;
        cap = cap > 0 ? cap : (1 << 30);
        this.table = new long[cap];
        Arrays.fill(this.table, EMPTY);
        this.mask = cap - 1;
        this.resizeThreshold = (int) (cap * MAX_LOAD_FACTOR);
    }

    public void put(int key, int value) {
        if (key < 0 || value < 0) {
            throw new IllegalArgumentException("IntIntMap requires non-negative key and value");
        }
        if (size >= resizeThreshold) {
            rehash(table.length << 1);
        }
        long packed = (((long) key) << 32) | (value & 0xFFFFFFFFL);
        int slot = mix(key) & mask;
        while (true) {
            long existing = table[slot];
            if (existing == EMPTY) {
                table[slot] = packed;
                size++;
                return;
            }
            if ((int) (existing >>> 32) == key) {
                table[slot] = packed;
                return;
            }
            slot = (slot + 1) & mask;
        }
    }

    public int getOrDefault(int key, int defaultValue) {
        if (key < 0) {
            return defaultValue;
        }
        int slot = mix(key) & mask;
        while (true) {
            long entry = table[slot];
            if (entry == EMPTY) {
                return defaultValue;
            }
            if ((int) (entry >>> 32) == key) {
                return (int) entry;
            }
            slot = (slot + 1) & mask;
        }
    }

    public boolean containsKey(int key) {
        return getOrDefault(key, -1) >= 0;
    }

    public int size() {
        return size;
    }

    private void rehash(int newCap) {
        long[] next = new long[newCap];
        Arrays.fill(next, EMPTY);
        int nextMask = newCap - 1;
        for (long entry : table) {
            if (entry != EMPTY) {
                int slot = mix((int) (entry >>> 32)) & nextMask;
                while (next[slot] != EMPTY) {
                    slot = (slot + 1) & nextMask;
                }
                next[slot] = entry;
            }
        }
        this.table = next;
        this.mask = nextMask;
        this.resizeThreshold = (int) (newCap * MAX_LOAD_FACTOR);
    }

    private static int mix(int key) {
        int h = key * 0x9E3779B9;
        return h ^ (h >>> 16);
    }
}
