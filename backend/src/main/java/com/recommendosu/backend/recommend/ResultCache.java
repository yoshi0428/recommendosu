package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.shared.dto.Recommendation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * In-memory result cache with a 30-minute sliding idle TTL, a global byte-budget LRU eviction cap
 * (default 512 MB), 1 cached result per owner, and compact 4 B/row cached search positions.
 */
public class ResultCache {
    /** Default sliding idle TTL before cached recommendation results are evicted (30 minutes). */
    public static final long RESULT_TTL_NANOS = Duration.ofMinutes(30).toNanos();
    /** Default global heap budget across all cached recommendation runs and search indices (512 MB). */
    public static final long DEFAULT_MAX_BYTES = 512L * 1024L * 1024L;

    /** Compact 4 B/row cached fuzzy search hit storing only 0-based positions into {@code entry.rows}. */
    private static final class CachedSearch {
        final String query;
        final int[] positions;

        CachedSearch(String query, int[] positions) {
            this.query = query;
            this.positions = positions;
        }

        long estimatedBytes() {
            return positions.length * 4L + 64L;
        }
    }

    private static final class CachedResult {
        final String ownerKey;
        final VariantTable.VariantRows rows;
        final long baseBytes;
        long lastAccessNanos;
        CachedSearch cachedSearch;

        CachedResult(String ownerKey, VariantTable.VariantRows rows, long now) {
            this.ownerKey = ownerKey;
            this.rows = rows;
            this.baseBytes = rows.estimatedBytes();
            this.lastAccessNanos = now;
        }

        long totalBytes() {
            return baseBytes + (cachedSearch != null ? cachedSearch.estimatedBytes() : 0L);
        }
    }

    public record PageResult(int totalCount, List<Recommendation> recommendations, List<Integer> positions) {}

    // Access-order LinkedHashMap keeps LRU entries at the head for O(1) eviction.
    private final LinkedHashMap<String, CachedResult> results = new LinkedHashMap<>(16, 0.75f, true);
    private final long ttlNanos;
    private final long maxBytes;
    private final LongSupplier clockNanos;
    private long currentBytes;

    public ResultCache() {
        this(RESULT_TTL_NANOS, DEFAULT_MAX_BYTES, System::nanoTime);
    }

    public ResultCache(long maxBytes) {
        this(RESULT_TTL_NANOS, Math.max(0L, maxBytes), System::nanoTime);
    }

    public static ResultCache withClock(long ttlNanos, LongSupplier clockNanos) {
        return new ResultCache(ttlNanos, DEFAULT_MAX_BYTES, clockNanos);
    }

    public static ResultCache withClockAndMaxBytes(long ttlNanos, long maxBytes, LongSupplier clockNanos) {
        return new ResultCache(ttlNanos, Math.max(0L, maxBytes), clockNanos);
    }

    private ResultCache(long ttlNanos, long maxBytes, LongSupplier clockNanos) {
        this.ttlNanos = ttlNanos;
        this.maxBytes = maxBytes;
        this.clockNanos = clockNanos;
    }

    public synchronized long estimatedBytes() {
        return currentBytes;
    }

    public synchronized int size() {
        return results.size();
    }

    /** Stores ranked results for {@code ownerKey}, replacing prior runs for that owner and enforcing the byte budget. */
    public synchronized void store(String recommendationId, String ownerKey, VariantTable.VariantRows rows) {
        long now = clockNanos.getAsLong();
        evictExpired(now);
        removeOwnerEntries(ownerKey);
        CachedResult existing = results.remove(recommendationId);
        if (existing != null) {
            currentBytes -= existing.totalBytes();
        }
        CachedResult entry = new CachedResult(ownerKey, rows, now);
        results.put(recommendationId, entry);
        currentBytes += entry.totalBytes();
        evictLruOverBudget(recommendationId);
    }

    /**
     * Returns a paginated slice of a cached recommendation run, optionally filtered by a fuzzy search query.
     * Refreshes the entry's sliding TTL and LRU position on access.
     */
    public PageResult getPage(String recommendationId, String ownerKey, String query, int offset, int limit) {
        String normalizedQuery = query == null ? "" : query.trim();
        long now = clockNanos.getAsLong();
        CachedResult entry;
        VariantTable.VariantRows baseRows;
        CachedSearch searchHit = null;

        synchronized (this) {
            evictExpired(now);
            entry = results.get(recommendationId);
            if (entry == null || !entry.ownerKey.equals(ownerKey)) {
                return null;
            }
            entry.lastAccessNanos = now;
            baseRows = entry.rows;
            if (!normalizedQuery.isEmpty()
                    && entry.cachedSearch != null
                    && normalizedQuery.equals(entry.cachedSearch.query)) {
                searchHit = entry.cachedSearch;
            }
        }

        // Materialize unfiltered slices outside the cache monitor so concurrent reads/stores never block.
        if (normalizedQuery.isEmpty()) {
            return new PageResult(baseRows.size(), baseRows.slice(offset, limit), null);
        }

        // Run fuzzy filtering outside the cache monitor so other users' page reads are never blocked.
        if (searchHit == null) {
            int[] positions = baseRows.table().searchIndex().filterPositions(baseRows, normalizedQuery);
            searchHit = new CachedSearch(normalizedQuery, positions);
            attachCachedSearch(recommendationId, entry, searchHit);
        }
        return new PageResult(
                searchHit.positions.length,
                baseRows.sliceAtPositions(searchHit.positions, offset, limit),
                slicePositions(searchHit.positions, offset, limit)
        );
    }

    private synchronized void attachCachedSearch(String recommendationId, CachedResult entry, CachedSearch searchHit) {
        if (results.get(recommendationId) != entry) {
            return;
        }
        if (entry.cachedSearch != null) {
            currentBytes -= entry.cachedSearch.estimatedBytes();
        }
        entry.cachedSearch = searchHit;
        currentBytes += searchHit.estimatedBytes();
        evictLruOverBudget(recommendationId);
    }

    private void removeOwnerEntries(String ownerKey) {
        Iterator<Map.Entry<String, CachedResult>> it = results.entrySet().iterator();
        while (it.hasNext()) {
            CachedResult val = it.next().getValue();
            if (val.ownerKey.equals(ownerKey)) {
                currentBytes -= val.totalBytes();
                it.remove();
            }
        }
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, CachedResult>> it = results.entrySet().iterator();
        while (it.hasNext()) {
            CachedResult val = it.next().getValue();
            if ((now - val.lastAccessNanos) > ttlNanos) {
                currentBytes -= val.totalBytes();
                it.remove();
            }
        }
    }

    private void evictLruOverBudget(String protectedId) {
        if (currentBytes <= maxBytes || results.size() <= 1) {
            return;
        }
        Iterator<Map.Entry<String, CachedResult>> it = results.entrySet().iterator();
        while (currentBytes > maxBytes && results.size() > 1 && it.hasNext()) {
            Map.Entry<String, CachedResult> oldest = it.next();
            if (oldest.getKey().equals(protectedId)) {
                continue;
            }
            currentBytes -= oldest.getValue().totalBytes();
            it.remove();
        }
    }

    private static List<Integer> slicePositions(int[] positions, int offset, int limit) {
        if (positions == null || offset >= positions.length || limit <= 0) {
            return List.of();
        }
        int end = Math.min(positions.length, offset + limit);
        List<Integer> sliced = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
            sliced.add(positions[i]);
        }
        return sliced;
    }
}
