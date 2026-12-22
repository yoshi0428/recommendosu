package com.recommendosu.backend.recommend;

import com.recommendosu.backend.catalog.BeatmapSearchIndex;
import com.recommendosu.backend.catalog.VariantTable;
import com.recommendosu.shared.dto.Recommendation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * In-memory result cache (30-minute idle TTL, 1 cached result per owner, plus atomic
 * per-result caching of the most recent filtered search query and 0-based positions).
 */
public class ResultCache {
    /** Default sliding idle TTL before cached recommendation results are evicted (30 minutes). */
    public static final long RESULT_TTL_NANOS = Duration.ofMinutes(30).toNanos();

    private static final class CachedSearch {
        final String query;
        final VariantTable.VariantRows rows;
        final int[] positions;

        CachedSearch(String query, VariantTable.VariantRows rows, int[] positions) {
            this.query = query;
            this.rows = rows;
            this.positions = positions;
        }
    }

    private static final class CachedResult {
        final String ownerKey;
        final VariantTable.VariantRows rows;
        long lastAccessNanos;
        CachedSearch cachedSearch;

        CachedResult(String ownerKey, VariantTable.VariantRows rows, long now) {
            this.ownerKey = ownerKey;
            this.rows = rows;
            this.lastAccessNanos = now;
        }
    }

    /**
     * Sliced page returned by {@link #getPage}.
     *
     * @param totalCount total rows matching the current view (filtered count when a query is active)
     * @param recommendations materialized recommendations for the requested page
     * @param positions original 0-based unfiltered positions for each returned row when filtered, or {@code null}
     */
    public record PageResult(int totalCount, List<Recommendation> recommendations, List<Integer> positions) {}

    private final Map<String, CachedResult> results = new HashMap<>();
    private final long ttlNanos;
    private final LongSupplier clockNanos;

    /** Creates a cache with the default 30-minute idle TTL using {@link System#nanoTime()}. */
    public ResultCache() {
        this(RESULT_TTL_NANOS, System::nanoTime);
    }

    /**
     * Creates a cache with a custom TTL and monotonic clock (used by tests).
     *
     * @param ttlNanos idle expiration duration in nanoseconds
     * @param clockNanos monotonic nanosecond clock supplier
     * @return configured {@link ResultCache}
     */
    public static ResultCache withClock(long ttlNanos, LongSupplier clockNanos) {
        return new ResultCache(ttlNanos, clockNanos);
    }

    private ResultCache(long ttlNanos, LongSupplier clockNanos) {
        this.ttlNanos = ttlNanos;
        this.clockNanos = clockNanos;
    }

    /**
     * Stores a ranked recommendation result for {@code ownerKey}, replacing any previous entry
     * owned by that same key to bound heap usage to one active result set per user.
     *
     * @param recommendationId unique recommendation run identifier
     * @param ownerKey namespace-scoped owner key (e.g. player ID or {@code "discord:<id>"})
     * @param rows compact primitive row set to cache
     */
    public synchronized void store(String recommendationId, String ownerKey, VariantTable.VariantRows rows) {
        long now = clockNanos.getAsLong();
        evictExpired(now);
        results.entrySet().removeIf(e -> e.getValue().ownerKey.equals(ownerKey));
        results.put(recommendationId, new CachedResult(ownerKey, rows, now));
    }

    /**
     * Returns a paginated slice of a cached recommendation run, optionally filtered by a fuzzy search query.
     * Refreshes the entry's sliding TTL on access.
     *
     * @param recommendationId cached recommendation run identifier
     * @param ownerKey caller's owner key (must match the stored owner)
     * @param query optional fuzzy search string (blank or {@code null} returns unfiltered rows)
     * @param offset 0-based starting row index
     * @param limit maximum number of rows to materialize
     * @return sliced {@link PageResult}, or {@code null} if missing, expired, or owned by another caller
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
            BeatmapSearchIndex.FilterResult filtered = baseRows.table().searchIndex().filterRows(baseRows, normalizedQuery);
            searchHit = new CachedSearch(normalizedQuery, filtered.rows(), filtered.positions());
            synchronized (this) {
                if (results.get(recommendationId) == entry) {
                    entry.cachedSearch = searchHit;
                }
            }
        }
        return new PageResult(
                searchHit.rows.size(),
                searchHit.rows.slice(offset, limit),
                slicePositions(searchHit.positions, offset, limit)
        );
    }

    private static List<Integer> slicePositions(int[] positions, int offset, int limit) {
        if (positions == null) {
            return List.of();
        }
        int end = Math.min(positions.length, offset + limit);
        List<Integer> sliced = new ArrayList<>(Math.max(0, end - offset));
        for (int i = offset; i < end; i++) {
            sliced.add(positions[i]);
        }
        return sliced;
    }

    private void evictExpired(long now) {
        results.entrySet().removeIf(e -> (now - e.getValue().lastAccessNanos) > ttlNanos);
    }
}
