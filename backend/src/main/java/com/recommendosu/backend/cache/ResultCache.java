package com.recommendosu.backend.cache;

import com.recommendosu.backend.core.BeatmapSearchIndex;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.shared.dto.Recommendation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * In-memory result cache (30-minute idle TTL, 1 cached result per owner, global LRU row cap,
 * periodic background eviction, and per-result caching of the most recent filtered search query).
 */
@Service
public class ResultCache {
    /** Default sliding idle TTL before cached recommendation results are evicted (30 minutes). */
    public static final long RESULT_TTL_NANOS = Duration.ofMinutes(30).toNanos();
    /** Default global cap across all cached results (~48 MB at 24 bytes/row) to bound heap under multi-user load. */
    public static final int DEFAULT_MAX_TOTAL_ROWS = 2_000_000;
    private static final long EVICT_INTERVAL_MS = 120_000L;

    private record CachedSearch(String query, VariantTable.VariantRows rows, int[] positions) {}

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

    // Access-order LinkedHashMap keeps the least recently used entries at the front for O(1) LRU eviction.
    private final Map<String, CachedResult> results = new LinkedHashMap<>(16, 0.75f, true);
    private final long ttlNanos;
    private final LongSupplier clockNanos;
    private final int maxTotalRows;
    private long totalCachedRows = 0;

    /** Creates a cache with the default 30-minute idle TTL and 2M-row global cap using {@link System#nanoTime()}. */
    @Autowired
    public ResultCache() {
        this(RESULT_TTL_NANOS, System::nanoTime, DEFAULT_MAX_TOTAL_ROWS);
    }

    /**
     * Creates a cache with a custom TTL and monotonic clock (used by tests).
     *
     * @param ttlNanos idle expiration duration in nanoseconds
     * @param clockNanos monotonic nanosecond clock supplier
     */
    public ResultCache(long ttlNanos, LongSupplier clockNanos) {
        this(ttlNanos, clockNanos, DEFAULT_MAX_TOTAL_ROWS);
    }

    /**
     * Creates a cache with a custom TTL, monotonic clock, and global row cap.
     *
     * @param ttlNanos idle expiration duration in nanoseconds
     * @param clockNanos monotonic nanosecond clock supplier
     * @param maxTotalRows maximum combined rows retained across all owners before LRU eviction
     */
    public ResultCache(long ttlNanos, LongSupplier clockNanos, int maxTotalRows) {
        this.ttlNanos = ttlNanos;
        this.clockNanos = clockNanos;
        this.maxTotalRows = maxTotalRows;
    }

    /**
     * Stores a ranked recommendation result for {@code ownerKey}, replacing any previous entry
     * owned by that same key and evicting least-recently-used entries if needed to stay within
     * {@code maxTotalRows}.
     *
     * @param recommendationId unique recommendation run identifier
     * @param ownerKey namespace-scoped owner key (e.g. player ID or {@code "discord:<id>"})
     * @param rows compact primitive row set to cache
     */
    public synchronized void store(String recommendationId, String ownerKey, VariantTable.VariantRows rows) {
        long now = clockNanos.getAsLong();
        evictExpired(now);
        Iterator<Map.Entry<String, CachedResult>> it = results.entrySet().iterator();
        while (it.hasNext()) {
            CachedResult existing = it.next().getValue();
            if (existing.ownerKey.equals(ownerKey)) {
                totalCachedRows -= existing.rows.size();
                it.remove();
            }
        }
        // Evict least-recently-used entries so multi-user traffic stays within budget while still allowing a single wide query.
        int incomingRows = rows.size();
        Iterator<Map.Entry<String, CachedResult>> lru = results.entrySet().iterator();
        while (totalCachedRows + incomingRows > maxTotalRows && lru.hasNext()) {
            totalCachedRows -= lru.next().getValue().rows.size();
            lru.remove();
        }
        results.put(recommendationId, new CachedResult(ownerKey, rows, now));
        totalCachedRows += incomingRows;
    }

    /**
     * Returns a paginated slice of a cached recommendation run, optionally filtered by a fuzzy search query.
     * Refreshes the entry's sliding TTL and LRU position on access.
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
            if (normalizedQuery.isEmpty()) {
                return new PageResult(baseRows.size(), baseRows.slice(offset, limit), null);
            }
            if (entry.cachedSearch != null && normalizedQuery.equals(entry.cachedSearch.query())) {
                searchHit = entry.cachedSearch;
            }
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
                searchHit.rows().size(),
                searchHit.rows().slice(offset, limit),
                slicePositions(searchHit.positions(), offset, limit)
        );
    }

    /** Periodically purges expired entries so idle servers release cached result arrays promptly. */
    @Scheduled(fixedDelay = EVICT_INTERVAL_MS)
    public synchronized void evictExpiredScheduled() {
        evictExpired(clockNanos.getAsLong());
    }

    private static List<Integer> slicePositions(int[] positions, int offset, int limit) {
        if (positions == null) {
            return null;
        }
        int end = Math.min(positions.length, offset + limit);
        List<Integer> sliced = new ArrayList<>(Math.max(0, end - offset));
        for (int i = offset; i < end; i++) {
            sliced.add(positions[i]);
        }
        return sliced;
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, CachedResult>> it = results.entrySet().iterator();
        while (it.hasNext()) {
            CachedResult entry = it.next().getValue();
            if ((now - entry.lastAccessNanos) > ttlNanos) {
                totalCachedRows -= entry.rows.size();
                it.remove();
            }
        }
    }
}
