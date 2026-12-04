package com.recommendosu.backend.cache;

import com.recommendosu.backend.core.BeatmapSearchIndex;
import com.recommendosu.backend.core.VariantTable;
import com.recommendosu.shared.dto.Recommendation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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
@Service
public class ResultCache {
    public static final long RESULT_TTL_NANOS = Duration.ofMinutes(30).toNanos();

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

    public record PageResult(int totalCount, List<Recommendation> recommendations, List<Integer> positions) {}

    private final Map<String, CachedResult> results = new HashMap<>();
    private final long ttlNanos;
    private final LongSupplier clockNanos;

    @Autowired
    public ResultCache() {
        this(RESULT_TTL_NANOS, System::nanoTime);
    }

    public ResultCache(long ttlNanos, LongSupplier clockNanos) {
        this.ttlNanos = ttlNanos;
        this.clockNanos = clockNanos;
    }

    public synchronized void store(String recommendationId, String ownerKey, VariantTable.VariantRows rows) {
        long now = clockNanos.getAsLong();
        evictExpired(now);
        results.entrySet().removeIf(e -> e.getValue().ownerKey.equals(ownerKey));
        results.put(recommendationId, new CachedResult(ownerKey, rows, now));
    }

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

        if (searchHit == null) {
            BeatmapSearchIndex.FilterResult filtered =
                    baseRows.table().searchIndex().filterRows(baseRows, normalizedQuery);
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
                slicePositions(searchHit.positions(), offset, limit));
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
        results.entrySet().removeIf(e -> (now - e.getValue().lastAccessNanos) > ttlNanos);
    }
}
