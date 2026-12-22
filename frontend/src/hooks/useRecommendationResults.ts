import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { CancelledError, useMutation, useQueryClient } from "@tanstack/react-query";

import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
  submitFeedback,
} from "../api/client";
import type {
  FeedbackEvent,
  FeedbackEventType,
  PlayerProfile,
  Recommendation,
  RecommendationPageResponse,
  RecommendationSettings,
  VariantKey,
} from "../types/recommendation";

// Matches DEFAULT_PAGE_SIZE in backend/.../controller/RecommendController.java.
export const RECOMMENDATION_PAGE_SIZE = 250;
// Prefetch adjacent pages once the viewport approaches within this many rows of a page boundary.
const PAGE_PREFETCH_MARGIN = 150;
const SEARCH_DEBOUNCE_MS = 200;
// Matches ResultCache.RESULT_TTL_NANOS on the backend (30 minutes).
const RESULT_STALE_TIME_MS = 30 * 60_000;
// Matches CSS collapse/fade-out transition on dismissed recommendation rows.
export const DISMISS_ANIMATION_MS = 180;
export const TOAST_DURATION_MS = 5000;

export interface RecommendationResultState {
  id: string | null;
  playerId: number | null;
  playerProfile: PlayerProfile | null;
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  loadedPages: Set<number>;
  version: number;
}

export interface SearchResultState {
  query: string;
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  positions: Array<number | undefined>;
  loadedPages: Set<number>;
  version: number;
  loading: boolean;
}

export interface UndoItem {
  recommendation: Recommendation;
  position: number;
}

export interface FeedbackToast {
  id: number;
  variant: "info" | "danger";
  message: string;
  undoItem?: UndoItem;
}

interface ActiveRun {
  controller: AbortController;
  id: string;
}

interface DismissMutationVars {
  recommendation: Recommendation;
  position: number;
  payload: FeedbackEvent;
}

interface DismissMutationContext {
  key: VariantKey;
  recommendation: Recommendation;
  undoToastId: number;
}

interface UndoDismissMutationVars {
  recommendation: Recommendation;
  position: number;
  payload: FeedbackEvent;
  toastId: number;
}

interface UndoDismissMutationContext {
  key: VariantKey;
  recommendation: Recommendation;
}

const EMPTY_RESULT: RecommendationResultState = {
  id: null,
  playerId: null,
  playerProfile: null,
  totalCount: 0,
  rows: [],
  loadedPages: new Set(),
  version: 0,
};

const EMPTY_SEARCH: SearchResultState = {
  query: "",
  totalCount: 0,
  rows: [],
  positions: [],
  loadedPages: new Set(),
  version: 0,
  loading: false,
};

const isAborted = (err: unknown): boolean =>
  (err instanceof Error && err.name === "AbortError") ||
  err instanceof CancelledError;

const getErrorMessage = (err: unknown, fallback: string): string =>
  err instanceof Error && err.message ? err.message : fallback;

const addToSet = <T,>(set: Set<T>, item: T): Set<T> => {
  if (set.has(item)) return set;
  const next = new Set(set);
  next.add(item);
  return next;
};

const removeFromSet = <T,>(set: Set<T>, item: T): Set<T> => {
  if (!set.has(item)) return set;
  const next = new Set(set);
  next.delete(item);
  return next;
};

const clearTimer = <K,>(
  timers: Map<K, ReturnType<typeof setTimeout>>,
  key: K
): void => {
  const timer = timers.get(key);
  if (timer !== undefined) {
    clearTimeout(timer);
    timers.delete(key);
  }
};

export const variantKeyOf = (
  recommendation: Pick<Recommendation, "variant_id" | "beatmap_id"> | null | undefined
): VariantKey | undefined =>
  recommendation?.variant_id ?? recommendation?.beatmap_id;

const formatBeatmapLabel = (recommendation: Recommendation | null | undefined): string =>
  recommendation?.title
    ? `${recommendation.artist} - ${recommendation.title}`
    : `Beatmap ${recommendation?.beatmap_id ?? ""}`.trim();

// Pre-allocate a sparse array of length `totalCount` so the virtualizer knows
// the full scrollable extent immediately while later pages load on demand.
function buildSparseList(
  data: RecommendationPageResponse | null | undefined,
  includePositions: true
): {
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  positions: Array<number | undefined>;
  loadedPages: Set<number>;
};
function buildSparseList(
  data: RecommendationPageResponse | null | undefined,
  includePositions?: false
): {
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  loadedPages: Set<number>;
};
function buildSparseList(
  data: RecommendationPageResponse | null | undefined,
  includePositions = false
) {
  const firstPage = Array.isArray(data?.recommendations)
    ? data.recommendations
    : [];
  const totalCount = data?.total_count ?? firstPage.length;
  const rows: Array<Recommendation | undefined> = new Array(totalCount);
  const positions: Array<number | undefined> | null = includePositions
    ? new Array(totalCount)
    : null;
  const loadedPages = new Set<number>();
  firstPage.forEach((item, index) => {
    rows[index] = item;
    if (positions) {
      positions[index] = data?.positions?.[index] ?? index;
    }
  });
  const initialPageCount = Math.ceil(firstPage.length / RECOMMENDATION_PAGE_SIZE);
  for (let p = 0; p < initialPageCount; p++) {
    loadedPages.add(p);
  }
  return includePositions
    ? { totalCount, rows, positions, loadedPages }
    : { totalCount, rows, loadedPages };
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

  const [dismissedIds, setDismissedIds] = useState<Set<VariantKey>>(
    () => new Set()
  );
  const [dismissingIds, setDismissingIds] = useState<Set<VariantKey>>(
    () => new Set()
  );
  const [toasts, setToasts] = useState<FeedbackToast[]>([]);

  // Active POST /recommend request as { controller, id }, or null.
  const runRef = useRef<ActiveRun | null>(null);
  const searchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  // Monotonic token so a stale search response never overwrites a newer query.
  const searchTokenRef = useRef(0);
  // Per-variant timers for the 180ms dismiss fade-out transition.
  const dismissTimersRef = useRef<Map<VariantKey, ReturnType<typeof setTimeout>>>(
    new Map()
  );
  const toastTimersRef = useRef<Map<number, ReturnType<typeof setTimeout>>>(
    new Map()
  );
  const toastIdRef = useRef(0);

  const clearAllDismissTimers = useCallback(() => {
    dismissTimersRef.current.forEach((timerId) => clearTimeout(timerId));
    dismissTimersRef.current.clear();
  }, []);

  const clearAllToasts = useCallback(() => {
    toastTimersRef.current.forEach((timerId) => clearTimeout(timerId));
    toastTimersRef.current.clear();
    setToasts([]);
  }, []);

  const dismissToast = useCallback((id: number) => {
    clearTimer(toastTimersRef.current, id);
    setToasts((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const showToast = useCallback((nextToast: Omit<FeedbackToast, "id">) => {
    const id = ++toastIdRef.current;
    setToasts((prev) => {
      // Keep only the most recent Undo toast so rapid dismissals stay tidy,
      // while preserving any active error toasts so failures are never hidden.
      const kept =
        nextToast.variant === "info"
          ? prev.filter((item) => {
              if (item.variant === "info") {
                clearTimer(toastTimersRef.current, item.id);
                return false;
              }
              return true;
            })
          : prev;
      return [...kept, { id, ...nextToast }];
    });
    const timerId = setTimeout(() => {
      toastTimersRef.current.delete(id);
      setToasts((prev) => prev.filter((item) => item.id !== id));
    }, TOAST_DURATION_MS);
    toastTimersRef.current.set(id, timerId);
    return id;
  }, []);

  useEffect(() => {
    return () => {
      if (searchTimerRef.current !== null) {
        clearTimeout(searchTimerRef.current);
      }
      clearAllToasts();
      clearAllDismissTimers();
      runRef.current?.controller.abort();
      void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    };
  }, [queryClient, clearAllDismissTimers, clearAllToasts]);

  const finishRun = (run: ActiveRun) => {
    if (runRef.current === run) {
      runRef.current = null;
      setLoading(false);
    }
  };

  const clearSearchResults = useCallback(() => {
    if (searchTimerRef.current !== null) {
      clearTimeout(searchTimerRef.current);
      searchTimerRef.current = null;
    }
    searchTokenRef.current += 1;
    void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    setSearchResult(EMPTY_SEARCH);
  }, [queryClient]);

  const resetSearch = useCallback(() => {
    clearSearchResults();
    setSearchQuery("");
  }, [clearSearchResults]);

  const resetMutations = useCallback(() => {
    clearAllDismissTimers();
    clearAllToasts();
    setDismissedIds(new Set());
    setDismissingIds(new Set());
  }, [clearAllDismissTimers, clearAllToasts]);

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
      }),
    [queryClient]
  );

  const runRecommendations = useCallback(
    async (
      settings: RecommendationSettings,
      { onSuccess }: { onSuccess?: () => void } = {}
    ) => {
      runRef.current?.controller.abort();

      // Pre-generate the recommendation ID so /cancel can target this run
      // before POST /recommend returns response headers.
      const run: ActiveRun = {
        controller: new AbortController(),
        id: crypto.randomUUID(),
      };
      const { controller, id: recommendationId } = run;
      runRef.current = run;

      setLoading(true);
      setError(null);

      try {
        const data = await getRecommendations(settings, {
          signal: controller.signal,
          recommendationId,
        });

        if (data === null || controller.signal.aborted) {
          return;
        }

        const resolvedId = data?.recommendation_id ?? recommendationId;
        queryClient.removeQueries({ queryKey: ["recommendationPage"] });
        queryClient.setQueryData(
          ["recommendationPage", resolvedId, "", 0],
          data
        );
        resetSearch();
        resetMutations();

        setResult({
          id: resolvedId,
          playerId: data?.player_id ?? settings.player_id,
          playerProfile: data?.player_profile ?? null,
          ...buildSparseList(data),
          version: 0,
        });
        onSuccess?.();
      } catch (err) {
        if (err instanceof Error && err.name === "AbortError") {
          return;
        }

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
    if (!run) {
      return;
    }

    // Notify the backend to stop computing before aborting the client fetch;
    // aborting first alone would leave the server job running in the background.
    try {
      await cancelRecommendation(run.id);
    } catch (err) {
      console.error("Failed to send recommendation cancellation:", err);
    }

    run.controller.abort();
    finishRun(run);
  }, []);

  const hasResults = result.totalCount > 0;
  const isSearchActive =
    hasResults && searchQuery.trim() !== "" && searchResult.query !== "";

  // Fetch any unloaded pages overlapping [startIndex, endIndex + prefetchMargin] via TanStack Query
  // (deduplicates concurrent fetches and caches pages per recommendationId + query).
  const resultId = result.id;
  const targetTotalCount = isSearchActive ? searchResult.totalCount : result.totalCount;
  const targetRows = isSearchActive ? searchResult.rows : result.rows;
  const targetLoadedPages = isSearchActive ? searchResult.loadedPages : result.loadedPages;
  const targetPositions = searchResult.positions;
  const activeQuery = isSearchActive ? searchResult.query : "";

  const loadRange = useCallback(
    (startIndex: number, endIndex: number) => {
      if (!resultId || targetTotalCount === 0) {
        return;
      }

      // Prefetch in both directions so scrolling up from the bottom of a long list
      // loads previous pages before the viewport hits unloaded placeholder rows.
      const firstPage = Math.floor(
        Math.max(0, startIndex - PAGE_PREFETCH_MARGIN) / RECOMMENDATION_PAGE_SIZE
      );
      // Offset endIndex by dismissedIds.size (so dismissing rows from an earlier page still
      // triggers the next page) plus PAGE_PREFETCH_MARGIN for seamless lookahead loading.
      const lastPage = Math.floor(
        Math.min(
          endIndex + dismissedIds.size + PAGE_PREFETCH_MARGIN,
          targetTotalCount - 1
        ) / RECOMMENDATION_PAGE_SIZE
      );

      for (let page = firstPage; page <= lastPage; page++) {
        const offset = page * RECOMMENDATION_PAGE_SIZE;
        if (targetRows[offset] !== undefined) {
          continue;
        }

        fetchPage(resultId, page, activeQuery)
          .then((data) => {
            if (targetRows[offset] !== undefined) {
              return;
            }

            // Mutate the sparse array in place to avoid copying tens of thousands
            // of slots on every page fetch, then bump `version` to trigger a re-render.
            data.recommendations.forEach((recommendation, index) => {
              targetRows[offset + index] = recommendation;
              if (isSearchActive) {
                targetPositions[offset + index] =
                  data.positions?.[index] ?? offset + index;
              }
            });
            targetLoadedPages.add(page);

            if (isSearchActive) {
              setSearchResult((current) =>
                current.query === activeQuery
                  ? { ...current, version: current.version + 1 }
                  : current
              );
            } else {
              setResult((current) =>
                current.id === resultId
                  ? { ...current, version: current.version + 1 }
                  : current
              );
            }
          })
          .catch((err) => {
            if (!isAborted(err)) {
              console.error("Recommendation page request failed:", err);
              setError(
                getErrorMessage(
                  err,
                  isSearchActive
                    ? "Failed to load search results."
                    : "Failed to load recommendations."
                )
              );
            }
          });
      }
    },
    [
      fetchPage,
      resultId,
      targetTotalCount,
      targetRows,
      targetLoadedPages,
      targetPositions,
      activeQuery,
      isSearchActive,
      dismissedIds.size,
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
          if (searchTokenRef.current !== token) {
            return;
          }

          setSearchResult({
            query,
            ...buildSparseList(data, true),
            version: 0,
            loading: false,
          });
        })
        .catch((err) => {
          if (searchTokenRef.current !== token || isAborted(err)) {
            return;
          }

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

      if (searchTimerRef.current !== null) {
        clearTimeout(searchTimerRef.current);
      }
      setSearchResult((current) => ({ ...current, loading: true }));
      const recommendationId = result.id;
      searchTimerRef.current = setTimeout(() => {
        runSearch(recommendationId, trimmed);
      }, SEARCH_DEBOUNCE_MS);
    },
    [result.id, result.totalCount, clearSearchResults, runSearch]
  );

  const resolveOriginalPosition = useCallback(
    (recommendation: Recommendation): number => {
      const rows = isSearchActive ? searchResult.rows : result.rows;
      const index = rows.indexOf(recommendation);
      if (index === -1) {
        return -1;
      }
      return isSearchActive ? (searchResult.positions[index] ?? index) : index;
    },
    [result.rows, isSearchActive, searchResult.rows, searchResult.positions]
  );

  const buildFeedbackPayload = useCallback(
    (
      eventType: FeedbackEventType,
      recommendation: Recommendation,
      positionOverride?: number
    ): FeedbackEvent | null => {
      const position =
        positionOverride ?? resolveOriginalPosition(recommendation);
      if (!result.id || position === -1) {
        return null;
      }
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

  const handleFeedback = useCallback(
    (eventType: FeedbackEventType, recommendation: Recommendation) => {
      const payload = buildFeedbackPayload(eventType, recommendation);
      if (!payload) {
        return;
      }
      void sendFeedback(payload);
    },
    [buildFeedbackPayload]
  );

  const { mutate: dismissMutate } = useMutation<
    void,
    Error,
    DismissMutationVars,
    DismissMutationContext | undefined
  >({
    mutationFn: ({ payload }) => submitFeedback(payload),
    onMutate: async ({ recommendation, position }) => {
      await queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
      const key = variantKeyOf(recommendation);
      if (key === undefined) return undefined;

      clearTimer(dismissTimersRef.current, key);
      setDismissingIds((prev) => addToSet(prev, key));

      const timerId = setTimeout(() => {
        dismissTimersRef.current.delete(key);
        setDismissingIds((prev) => removeFromSet(prev, key));
        setDismissedIds((prev) => addToSet(prev, key));
      }, DISMISS_ANIMATION_MS);
      dismissTimersRef.current.set(key, timerId);

      const undoToastId = showToast({
        variant: "info",
        message: `Dismissed ${formatBeatmapLabel(recommendation)}`,
        undoItem: { recommendation, position },
      });

      return { key, recommendation, undoToastId };
    },
    onError: (_err, _vars, context) => {
      if (!context) return;
      const { key, recommendation, undoToastId } = context;

      clearTimer(dismissTimersRef.current, key);
      dismissToast(undoToastId);
      setDismissingIds((prev) => removeFromSet(prev, key));
      setDismissedIds((prev) => removeFromSet(prev, key));

      showToast({
        variant: "danger",
        message: `Couldn't dismiss ${formatBeatmapLabel(recommendation)}. Restored to list.`,
      });
    },
  });

  const { mutate: undoDismissMutate } = useMutation<
    void,
    Error,
    UndoDismissMutationVars,
    UndoDismissMutationContext | undefined
  >({
    mutationFn: ({ payload }) => submitFeedback(payload),
    onMutate: async ({ recommendation, toastId }) => {
      await queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
      const key = variantKeyOf(recommendation);
      if (key === undefined) return undefined;

      clearTimer(dismissTimersRef.current, key);
      setDismissingIds((prev) => removeFromSet(prev, key));
      setDismissedIds((prev) => removeFromSet(prev, key));
      if (toastId != null) {
        dismissToast(toastId);
      }

      return { key, recommendation };
    },
    onError: (_err, _vars, context) => {
      if (!context) return;
      const { key, recommendation } = context;

      setDismissedIds((prev) => addToSet(prev, key));
      showToast({
        variant: "danger",
        message: `Couldn't undo dismiss for ${formatBeatmapLabel(recommendation)}.`,
      });
    },
  });

  const handleDismiss = useCallback(
    (recommendation: Recommendation) => {
      const key = variantKeyOf(recommendation);
      if (key === undefined || dismissedIds.has(key) || dismissingIds.has(key)) {
        return;
      }
      const position = resolveOriginalPosition(recommendation);
      const payload = buildFeedbackPayload("dismiss", recommendation, position);
      if (!payload) {
        return;
      }
      dismissMutate({ recommendation, position, payload });
    },
    [
      dismissedIds,
      dismissingIds,
      resolveOriginalPosition,
      buildFeedbackPayload,
      dismissMutate,
    ]
  );

  const handleUndoDismiss = useCallback(
    (toastItem: FeedbackToast | null | undefined) => {
      const undoItem = toastItem?.undoItem;
      if (!undoItem || !toastItem) {
        return;
      }
      const { recommendation, position } = undoItem;
      const payload = buildFeedbackPayload(
        "undo_dismiss",
        recommendation,
        position
      );
      if (!payload) {
        dismissToast(toastItem.id);
        return;
      }
      undoDismissMutate({
        recommendation,
        position,
        payload,
        toastId: toastItem.id,
      });
    },
    [buildFeedbackPayload, dismissToast, undoDismissMutate]
  );

  const rawTarget = isSearchActive ? searchResult : result;

  // Memoized view selector: filters out dismissed variants without re-fetching.
  // Scans only loaded pages in O(loadedRows) instead of O(totalCount) so sparse
  // 100k+ result arrays stay fast after dismissing beatmaps.
  const { activeRows, activeTotalCount } = useMemo(() => {
    const { rows: rawRows, totalCount: rawTotalCount, loadedPages } = rawTarget;
    if (dismissedIds.size === 0) {
      return { activeRows: rawRows, activeTotalCount: rawTotalCount };
    }

    const filtered: Array<Recommendation | undefined> = new Array(rawTotalCount);
    let hiddenCount = 0;
    const sortedPages = Array.from(loadedPages).sort((a, b) => a - b);

    for (const page of sortedPages) {
      const start = page * RECOMMENDATION_PAGE_SIZE;
      const end = Math.min(rawTotalCount, start + RECOMMENDATION_PAGE_SIZE);
      for (let i = start; i < end; i++) {
        const row = rawRows[i];
        if (row === undefined) {
          continue;
        }

        const key = variantKeyOf(row);
        if (key !== undefined && dismissedIds.has(key)) {
          hiddenCount += 1;
          continue;
        }

        filtered[i - hiddenCount] = row;
      }
    }

    const activeTotalCount = Math.max(0, rawTotalCount - hiddenCount);
    filtered.length = activeTotalCount;
    return { activeRows: filtered, activeTotalCount };
  }, [rawTarget, dismissedIds]);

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
