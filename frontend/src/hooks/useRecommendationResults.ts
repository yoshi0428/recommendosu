import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { CancelledError, type QueryClient, useQueryClient } from "@tanstack/react-query";

import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
} from "../api/client";
import { RECOMMENDATION_PAGE_GC_TIME_MS } from "../queryClient";
import type {
  EntityId,
  FeedbackEvent,
  FeedbackEventType,
  PlayerProfile,
  Recommendation,
  RecommendationPageResponse,
  RecommendationSettings,
} from "../types/recommendation";
import { getErrorMessage, variantKeyOf } from "../utils/recommendation";
import { useDismissMutations } from "./useDismissMutations";
import { useFeedbackToasts } from "./useFeedbackToasts";
import { useTimeout } from "./useTimerMap";

export { DISMISS_ANIMATION_MS } from "./useDismissMutations";
export { TOAST_DURATION_MS } from "./useFeedbackToasts";
export type { FeedbackToast, UndoItem } from "./useFeedbackToasts";

// Matches DEFAULT_PAGE_SIZE in backend/.../recommend/RecommendController.java.
export const RECOMMENDATION_PAGE_SIZE = 250;
// Cap retained pages (~9,000 rows ≈ 10-15 MB max heap) during long scrubbing sessions.
export const MAX_CACHED_PAGES = 36;
const PAGE_PREFETCH_MARGIN = 150;
const SEARCH_DEBOUNCE_MS = 200;
// Matches ResultCache.RESULT_TTL_NANOS on the backend (30 minutes).
const RESULT_STALE_TIME_MS = 30 * 60_000;

export interface SparsePageStore {
  totalCount: number;
  rows: Map<number, Recommendation>;
  positions?: Map<number, number>;
  loadedPages: Set<number>;
  dismissedSlots: Map<EntityId, Set<number>>;
  version: number;
}

export interface RecommendationResultState extends SparsePageStore {
  id: string | null;
  playerId: number | null;
  playerProfile: PlayerProfile | null;
  firstRow: Recommendation | null;
}

export interface SearchResultState extends SparsePageStore {
  query: string;
  loading: boolean;
}

interface ActiveRun {
  controller: AbortController;
  id: string;
}

interface PageWindow {
  centerPage: number;
  firstPage: number;
  lastPage: number;
}

const emptyStore = (includePositions = false): SparsePageStore => ({
  totalCount: 0,
  rows: new Map(),
  ...(includePositions ? { positions: new Map<number, number>() } : {}),
  loadedPages: new Set(),
  dismissedSlots: new Map(),
  version: 0,
});

function addDismissedSlot(
  slots: Map<EntityId, Set<number>>,
  key: EntityId,
  slot: number
): void {
  let set = slots.get(key);
  if (!set) {
    set = new Set();
    slots.set(key, set);
  }
  set.add(slot);
}

function collectDismissedIndices(
  store: SparsePageStore,
  dismissedIds: ReadonlySet<EntityId>
): number[] {
  const unique = new Set<number>();
  for (const key of dismissedIds) {
    store.dismissedSlots.get(key)?.forEach((slot) => unique.add(slot));
  }
  return Array.from(unique).sort((a, b) => a - b);
}

function toOriginalIndex(displayIndex: number, sortedDismissed: number[]): number {
  let shift = 0;
  for (const idx of sortedDismissed) {
    if (idx - shift <= displayIndex) shift += 1;
    else break;
  }
  return displayIndex + shift;
}

function isRowDismissed(
  row: Recommendation,
  dismissedIds: ReadonlySet<EntityId>
): boolean {
  const key = variantKeyOf(row);
  return key !== undefined && dismissedIds.has(key);
}

function collectVisiblePageRows(
  filtered: Map<number, Recommendation>,
  rawRows: ReadonlyMap<number, Recommendation>,
  start: number,
  end: number,
  dismissedIds: ReadonlySet<EntityId>,
  sortedDismissed: readonly number[],
  dIdxStart: number
): number {
  let dIdx = dIdxStart;
  for (let i = start; i < end; i++) {
    while (dIdx < sortedDismissed.length && sortedDismissed[dIdx] < i) {
      dIdx += 1;
    }
    if (sortedDismissed[dIdx] === i) {
      dIdx += 1;
      continue;
    }
    const row = rawRows.get(i);
    if (row !== undefined && !isRowDismissed(row, dismissedIds)) {
      filtered.set(i - dIdx, row);
    }
  }
  return dIdx;
}

function filterDismissedRows(
  store: SparsePageStore,
  dismissedIds: ReadonlySet<EntityId>,
  sortedDismissed: readonly number[]
): { activeRows: Map<number, Recommendation>; activeTotalCount: number } {
  if (dismissedIds.size === 0) {
    return { activeRows: store.rows, activeTotalCount: store.totalCount };
  }
  const filtered = new Map<number, Recommendation>();
  const sortedPages = Array.from(store.loadedPages).sort((a, b) => a - b);
  let dIdx = 0;
  for (const page of sortedPages) {
    const start = page * RECOMMENDATION_PAGE_SIZE;
    const end = Math.min(store.totalCount, start + RECOMMENDATION_PAGE_SIZE);
    dIdx = collectVisiblePageRows(
      filtered,
      store.rows,
      start,
      end,
      dismissedIds,
      sortedDismissed,
      dIdx
    );
  }
  return {
    activeRows: filtered,
    activeTotalCount: Math.max(0, store.totalCount - sortedDismissed.length),
  };
}

const EMPTY_RESULT: RecommendationResultState = {
  ...emptyStore(),
  id: null,
  playerId: null,
  playerProfile: null,
  firstRow: null,
};

const EMPTY_SEARCH: SearchResultState = {
  ...emptyStore(true),
  query: "",
  loading: false,
};

const isAborted = (err: unknown): boolean =>
  err instanceof CancelledError ||
  (typeof err === "object" &&
    err !== null &&
    (err as { name?: unknown }).name === "AbortError");

function evictDistantPages(
  store: SparsePageStore,
  window: PageWindow
): number[] {
  const excess = store.loadedPages.size - MAX_CACHED_PAGES;
  if (excess <= 0) return [];
  const evicted = Array.from(store.loadedPages)
    .filter((p) => p < window.firstPage || p > window.lastPage)
    .sort(
      (a, b) =>
        Math.abs(b - window.centerPage) - Math.abs(a - window.centerPage)
    )
    .slice(0, excess);
  for (const page of evicted) {
    store.loadedPages.delete(page);
    const start = page * RECOMMENDATION_PAGE_SIZE;
    for (let i = start; i < start + RECOMMENDATION_PAGE_SIZE; i++) {
      store.rows.delete(i);
      store.positions?.delete(i);
    }
  }
  return evicted;
}

function cancelOutOfWindowPageQueries(
  queryClient: QueryClient,
  resultId: string,
  activeQuery: string,
  firstPage: number,
  lastPage: number
): void {
  void queryClient.cancelQueries({
    queryKey: ["recommendationPage", resultId, activeQuery],
    predicate: (query) => {
      const page = query.queryKey[3];
      return (
        query.state.fetchStatus === "fetching" &&
        typeof page === "number" &&
        (page < firstPage || page > lastPage)
      );
    },
  });
}

function populateSparsePage(
  store: SparsePageStore,
  data: RecommendationPageResponse | null | undefined,
  offset: number,
  dismissedIds?: ReadonlySet<EntityId>
): number {
  const items = Array.isArray(data?.recommendations) ? data.recommendations : [];
  items.forEach((item, index) => {
    const slot = offset + index;
    store.rows.set(slot, item);
    store.positions?.set(slot, data?.positions?.[index] ?? slot);
    if (dismissedIds && dismissedIds.size > 0) {
      const key = variantKeyOf(item);
      if (key !== undefined && dismissedIds.has(key)) {
        addDismissedSlot(store.dismissedSlots, key, slot);
      }
    }
  });
  return items.length;
}

// Store only loaded pages in O(loadedRows) Maps so 1M–10M+ result sets never
// allocate multi-million-element sparse arrays on load or dismissal.
function buildSparseStore(
  data: RecommendationPageResponse | null | undefined,
  includePositions = false,
  dismissedIds?: ReadonlySet<EntityId>
): SparsePageStore {
  const store = emptyStore(includePositions);
  const loadedCount = populateSparsePage(store, data, 0, dismissedIds);
  store.totalCount = data?.total_count ?? loadedCount;
  const initialPageCount = Math.ceil(loadedCount / RECOMMENDATION_PAGE_SIZE);
  for (let p = 0; p < initialPageCount; p++) {
    store.loadedPages.add(p);
  }
  return store;
}

/**
 * Orchestrates recommendation generation, cancellation, paginated lazy loading,
 * debounced server-side search, and optimistic dismiss/undo feedback mutations.
 */
export function useRecommendationResults() {
  const queryClient = useQueryClient();

  const [result, setResult] = useState<RecommendationResultState>(EMPTY_RESULT);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchResult, setSearchResult] = useState<SearchResultState>(EMPTY_SEARCH);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const runRef = useRef<ActiveRun | null>(null);
  const searchTokenRef = useRef(0);
  const visibleWindowRef = useRef<PageWindow>({ centerPage: 0, firstPage: 0, lastPage: 0 });
  const { schedule: scheduleSearch, clear: clearSearchTimer } = useTimeout();

  const { toasts, showToast, dismissToast, clearAllToasts } = useFeedbackToasts();

  const hasResults = result.totalCount > 0;
  const isSearchActive =
    hasResults && searchQuery.trim() !== "" && searchResult.query !== "";
  const activeTarget: SparsePageStore = isSearchActive ? searchResult : result;
  const activeQuery = isSearchActive ? searchResult.query : "";

  const resolveOriginalPosition = useCallback(
    (recommendation: Recommendation): number => {
      for (const [index, row] of activeTarget.rows) {
        if (row === recommendation) {
          return activeTarget.positions?.get(index) ?? index;
        }
      }
      return -1;
    },
    [activeTarget.rows, activeTarget.positions]
  );

  const buildFeedbackPayload = useCallback(
    (
      eventType: FeedbackEventType,
      recommendation: Recommendation,
      positionOverride?: number
    ): FeedbackEvent | null => {
      const position = positionOverride ?? resolveOriginalPosition(recommendation);
      if (!result.id || position === -1) return null;
      return {
        event_type: eventType,
        recommendation_id: result.id,
        variant_id: recommendation.variant_id,
        position,
        for_player_id: result.playerId,
        final_score: recommendation.final_score,
      };
    },
    [result.id, result.playerId, resolveOriginalPosition]
  );

  const {
    dismissedIds,
    dismissingIds,
    resetDismissals,
    handleDismiss: dismissRow,
    handleUndoDismiss,
  } = useDismissMutations({
    resolveOriginalPosition,
    buildFeedbackPayload,
    showToast,
    dismissToast,
  });

  const dismissedIdsRef = useRef(dismissedIds);
  useEffect(() => {
    dismissedIdsRef.current = dismissedIds;
  }, [dismissedIds]);

  const handleDismiss = useCallback(
    (recommendation: Recommendation) => {
      const key = variantKeyOf(recommendation);
      if (key !== undefined) {
        for (const [slot, row] of activeTarget.rows) {
          if (row !== recommendation) continue;
          addDismissedSlot(activeTarget.dismissedSlots, key, slot);
          const origPos = isSearchActive ? activeTarget.positions?.get(slot) : undefined;
          if (origPos !== undefined) {
            addDismissedSlot(result.dismissedSlots, key, origPos);
          }
          break;
        }
      }
      dismissRow(recommendation);
    },
    [activeTarget.rows, activeTarget.dismissedSlots, activeTarget.positions, isSearchActive, result.dismissedSlots, dismissRow]
  );

  useEffect(() => {
    return () => {
      runRef.current?.controller.abort();
      void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    };
  }, [queryClient]);

  const finishRun = (run: ActiveRun) => {
    if (runRef.current === run) {
      runRef.current = null;
      setLoading(false);
    }
  };

  const clearSearchResults = useCallback(() => {
    clearSearchTimer();
    searchTokenRef.current += 1;
    void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    setSearchResult(EMPTY_SEARCH);
  }, [clearSearchTimer, queryClient]);

  const resetSearch = useCallback(() => {
    clearSearchResults();
    setSearchQuery("");
  }, [clearSearchResults]);

  const resetMutations = useCallback(() => {
    resetDismissals();
    clearAllToasts();
  }, [resetDismissals, clearAllToasts]);

  const fetchPage = useCallback(
    (recommendationId: string, page: number, query = "") =>
      queryClient.query({
        queryKey: ["recommendationPage", recommendationId, query, page],
        queryFn: ({ signal }) =>
          getRecommendationPage(
            recommendationId,
            page * RECOMMENDATION_PAGE_SIZE,
            RECOMMENDATION_PAGE_SIZE,
            { signal, ...(query ? { query } : {}) }
          ),
        staleTime: RESULT_STALE_TIME_MS,
        gcTime: RECOMMENDATION_PAGE_GC_TIME_MS,
      }),
    [queryClient]
  );

  const runRecommendations = useCallback(
    async (
      settings: RecommendationSettings,
      { onSuccess }: { onSuccess?: () => void } = {}
    ) => {
      runRef.current?.controller.abort();

      // Pre-generate recommendation ID so /cancel can target this run before response headers arrive.
      const run: ActiveRun = {
        controller: new AbortController(),
        id: crypto.randomUUID(),
      };
      runRef.current = run;
      setLoading(true);
      setError(null);

      try {
        const data = await getRecommendations(settings, {
          signal: run.controller.signal,
          recommendationId: run.id,
        });
        if (data === null || run.controller.signal.aborted) return;

        const resolvedId = data?.recommendation_id ?? run.id;
        queryClient.removeQueries({ queryKey: ["recommendationPage"] });
        queryClient.setQueryData(["recommendationPage", resolvedId, "", 0], data);
        resetSearch();
        resetMutations();

        const store = buildSparseStore(data);
        setResult({
          ...store,
          id: resolvedId,
          playerId: data?.player_id ?? settings.player_id,
          playerProfile: data?.player_profile ?? null,
          firstRow: store.rows.get(0) ?? null,
        });
        onSuccess?.();
      } catch (err) {
        if (isAborted(err)) return;
        console.error("Recommendation request failed:", err);
        setError(getErrorMessage(err, "Failed to generate recommendations."));
        queryClient.removeQueries({ queryKey: ["recommendationPage"] });
        resetSearch();
        resetMutations();
        setResult(EMPTY_RESULT);
      } finally {
        finishRun(run);
      }
    },
    [queryClient, resetSearch, resetMutations]
  );

  const cancelRecommendations = useCallback(async () => {
    const run = runRef.current;
    if (!run) return;
    // Notify backend to stop computing before aborting client fetch.
    try {
      await cancelRecommendation(run.id);
    } catch (err) {
      console.error("Failed to send recommendation cancellation:", err);
    }
    run.controller.abort();
    finishRun(run);
  }, []);

  const resultId = result.id;
  const {
    totalCount: targetTotalCount,
    rows: targetRows,
    loadedPages: targetLoadedPages,
    positions: targetPositions,
    dismissedSlots: targetDismissedSlots,
  } = activeTarget;

  const sortedDismissed = useMemo(
    () => (dismissedIds.size === 0 ? [] : collectDismissedIndices(activeTarget, dismissedIds)),
    [activeTarget, dismissedIds]
  );

  const bumpPageVersion = useCallback(() => {
    const bump = <T extends SparsePageStore>(current: T, matches: boolean): T =>
      matches ? { ...current, version: current.version + 1 } : current;
    if (isSearchActive) {
      setSearchResult((cur) => bump(cur, cur.query === activeQuery));
    } else {
      setResult((cur) => bump(cur, cur.id === resultId));
    }
  }, [isSearchActive, activeQuery, resultId]);

  const loadRange = useCallback(
    (startIndex: number, endIndex: number) => {
      if (!resultId || targetTotalCount === 0) return;

      const store: SparsePageStore = {
        totalCount: targetTotalCount,
        rows: targetRows,
        loadedPages: targetLoadedPages,
        positions: targetPositions,
        dismissedSlots: targetDismissedSlots,
        version: 0,
      };
      const origStart = toOriginalIndex(startIndex, sortedDismissed);
      const origEnd = toOriginalIndex(endIndex, sortedDismissed);
      const firstPage = Math.floor(
        Math.max(0, origStart - PAGE_PREFETCH_MARGIN) / RECOMMENDATION_PAGE_SIZE
      );
      const lastPage = Math.floor(
        Math.min(origEnd + PAGE_PREFETCH_MARGIN, targetTotalCount - 1) /
          RECOMMENDATION_PAGE_SIZE
      );
      visibleWindowRef.current = {
        centerPage: Math.floor((origStart + origEnd) / 2 / RECOMMENDATION_PAGE_SIZE),
        firstPage,
        lastPage,
      };
      cancelOutOfWindowPageQueries(
        queryClient,
        resultId,
        activeQuery,
        firstPage,
        lastPage
      );

      const errorFallback = isSearchActive
        ? "Failed to load search results."
        : "Failed to load recommendations.";

      for (let page = firstPage; page <= lastPage; page++) {
        const offset = page * RECOMMENDATION_PAGE_SIZE;
        if (targetRows.has(offset)) continue;

        fetchPage(resultId, page, activeQuery)
          .then((data) => {
            if (targetRows.has(offset)) return;
            populateSparsePage(store, data, offset, dismissedIdsRef.current);
            targetLoadedPages.add(page);
            for (const evictedPage of evictDistantPages(
              store,
              visibleWindowRef.current
            )) {
              queryClient.removeQueries({
                queryKey: ["recommendationPage", resultId, activeQuery, evictedPage],
                exact: true,
              });
            }
            bumpPageVersion();
          })
          .catch((err) => {
            if (!isAborted(err)) {
              console.error("Recommendation page request failed:", err);
              setError(getErrorMessage(err, errorFallback));
            }
          });
      }
    },
    [
      queryClient,
      fetchPage,
      resultId,
      targetTotalCount,
      targetRows,
      targetLoadedPages,
      targetPositions,
      targetDismissedSlots,
      sortedDismissed,
      activeQuery,
      isSearchActive,
      bumpPageVersion,
    ]
  );

  const runSearch = useCallback(
    (recommendationId: string, query: string) => {
      const token = ++searchTokenRef.current;
      void queryClient.cancelQueries({
        queryKey: ["recommendationPage", recommendationId],
      });

      fetchPage(recommendationId, 0, query)
        .then((data) => {
          if (searchTokenRef.current !== token) return;
          setSearchResult({
            ...buildSparseStore(data, true, dismissedIdsRef.current),
            query,
            loading: false,
          });
        })
        .catch((err) => {
          if (searchTokenRef.current !== token || isAborted(err)) return;
          console.error("Recommendation search failed:", err);
          setError(getErrorMessage(err, "Failed to search recommendations."));
          setSearchResult((current) => ({ ...current, loading: false }));
        });
    },
    [queryClient, fetchPage]
  );

  const handleSearchChange = useCallback(
    (nextQuery: string) => {
      setSearchQuery(nextQuery);
      const trimmed = nextQuery.trim();
      if (!trimmed || !result.id || result.totalCount === 0) {
        clearSearchResults();
        return;
      }
      setSearchResult((current) => ({ ...current, loading: true }));
      const recommendationId = result.id;
      scheduleSearch(() => runSearch(recommendationId, trimmed), SEARCH_DEBOUNCE_MS);
    },
    [result.id, result.totalCount, clearSearchResults, scheduleSearch, runSearch]
  );

  const handleFeedback = useCallback(
    (eventType: FeedbackEventType, recommendation: Recommendation) => {
      const payload = buildFeedbackPayload(eventType, recommendation);
      if (payload) void sendFeedback(payload);
    },
    [buildFeedbackPayload]
  );

  // Memoized view selector: filters out dismissed variants in O(loadedRows) without re-fetching,
  // preserving exact totalCount and index offsets even after LRU page eviction or unloaded search dismissals.
  const { activeRows, activeTotalCount } = useMemo(
    () => filterDismissedRows(activeTarget, dismissedIds, sortedDismissed),
    [activeTarget, dismissedIds, sortedDismissed]
  );

  return {
    result,
    searchQuery,
    searchResult,
    loading,
    error,
    setError,
    hasResults,
    isSearchActive,
    activeRows,
    activeTotalCount,
    dismissingIds,
    toasts,
    dismissToast,
    runRecommendations,
    cancelRecommendations,
    loadRange,
    handleSearchChange,
    resetSearch,
    handleFeedback,
    handleDismiss,
    handleUndoDismiss,
  };
}
