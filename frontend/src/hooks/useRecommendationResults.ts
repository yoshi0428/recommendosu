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
  Recommendation,
  RecommendationPageResponse,
  RecommendationSettings,
  VariantKey,
} from "../types/recommendation";

// Matches DEFAULT_PAGE_SIZE in backend/.../controller/RecommendController.java.
const RECOMMENDATION_PAGE_SIZE = 1000;
const SEARCH_DEBOUNCE_MS = 200;
// Matches ResultCache.RESULT_TTL_NANOS on the backend (30 minutes).
const RESULT_STALE_TIME_MS = 30 * 60_000;
// Matches CSS collapse/fade-out transition on dismissed recommendation rows.
export const DISMISS_ANIMATION_MS = 180;
export const TOAST_DURATION_MS = 5000;

export interface RecommendationResultState {
  id: string | null;
  playerId: number | null;
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  version: number;
}

export interface SearchResultState {
  query: string;
  totalCount: number;
  rows: Array<Recommendation | undefined>;
  positions: Array<number | undefined>;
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
  totalCount: 0,
  rows: [],
  version: 0,
};

const EMPTY_SEARCH: SearchResultState = {
  query: "",
  totalCount: 0,
  rows: [],
  positions: [],
  version: 0,
  loading: false,
};

const isAborted = (err: unknown): boolean =>
  (err instanceof Error && err.name === "AbortError") ||
  err instanceof CancelledError;

const getErrorMessage = (err: unknown, fallback: string): string =>
  err instanceof Error && err.message ? err.message : fallback;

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
};
function buildSparseList(
  data: RecommendationPageResponse | null | undefined,
  includePositions?: false
): {
  totalCount: number;
  rows: Array<Recommendation | undefined>;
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
  firstPage.forEach((item, index) => {
    rows[index] = item;
    if (positions) {
      positions[index] = data?.positions?.[index] ?? index;
    }
  });
  return includePositions
    ? { totalCount, rows, positions }
    : { totalCount, rows };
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
    const timer = toastTimersRef.current.get(id);
    if (timer !== undefined) {
      clearTimeout(timer);
      toastTimersRef.current.delete(id);
    }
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
                const timer = toastTimersRef.current.get(item.id);
                if (timer !== undefined) {
                  clearTimeout(timer);
                  toastTimersRef.current.delete(item.id);
                }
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
      queryClient.fetchQuery({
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

  // Fetch any unloaded pages overlapping [startIndex, endIndex] via TanStack Query
  // (deduplicates concurrent fetches and caches pages per recommendationId + query).
  const loadRange = useCallback(
    (startIndex: number, endIndex: number) => {
      const { id } = result;
      const target = isSearchActive ? searchResult : result;
      const { totalCount, rows } = target;
      const query = isSearchActive ? searchResult.query : "";

      if (!id || totalCount === 0) {
        return;
      }

      const firstPage = Math.floor(startIndex / RECOMMENDATION_PAGE_SIZE);
      // Offset endIndex by dismissedIds.size so dismissing rows from an earlier page
      // still triggers fetching the next page as soon as its shifted slots enter view.
      const lastPage = Math.floor(
        Math.min(endIndex + dismissedIds.size, totalCount - 1) /
          RECOMMENDATION_PAGE_SIZE
      );

      for (let page = firstPage; page <= lastPage; page++) {
        const offset = page * RECOMMENDATION_PAGE_SIZE;
        if (rows[offset] !== undefined) {
          continue;
        }

        fetchPage(id, page, query)
          .then((data) => {
            if (rows[offset] !== undefined) {
              return;
            }

            // Mutate the sparse array in place to avoid copying tens of thousands
            // of slots on every page fetch, then bump `version` to trigger a re-render.
            data.recommendations.forEach((recommendation, index) => {
              rows[offset + index] = recommendation;
              if (isSearchActive) {
                searchResult.positions[offset + index] =
                  data.positions?.[index] ?? offset + index;
              }
            });

            if (isSearchActive) {
              setSearchResult((current) =>
                current.query === query
                  ? { ...current, version: current.version + 1 }
                  : current
              );
            } else {
              setResult((current) =>
                current.id === id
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
    [fetchPage, result, searchResult, isSearchActive, dismissedIds.size]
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
      const target = isSearchActive ? searchResult : result;
      const index = target.rows.indexOf(recommendation);
      if (index === -1) {
        return -1;
      }
      return isSearchActive ? (searchResult.positions[index] ?? index) : index;
    },
    [result, isSearchActive, searchResult]
  );

  const buildFeedbackPayload = useCallback(
    (
      eventType: FeedbackEventType,
      recommendation: Recommendation,
      positionOverride?: number
    ): FeedbackEvent | null => {
      const position =
        positionOverride !== undefined
          ? positionOverride
          : resolveOriginalPosition(recommendation);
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

  const dismissMutation = useMutation<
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

      const existingTimer = dismissTimersRef.current.get(key);
      if (existingTimer !== undefined) {
        clearTimeout(existingTimer);
      }
      setDismissingIds((prev) => {
        const next = new Set(prev);
        next.add(key);
        return next;
      });

      const timerId = setTimeout(() => {
        dismissTimersRef.current.delete(key);
        setDismissingIds((prev) => {
          if (!prev.has(key)) return prev;
          const next = new Set(prev);
          next.delete(key);
          return next;
        });
        setDismissedIds((prev) => {
          if (prev.has(key)) return prev;
          const next = new Set(prev);
          next.add(key);
          return next;
        });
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

      const existingTimer = dismissTimersRef.current.get(key);
      if (existingTimer !== undefined) {
        clearTimeout(existingTimer);
        dismissTimersRef.current.delete(key);
      }
      dismissToast(undoToastId);

      setDismissingIds((prev) => {
        if (!prev.has(key)) return prev;
        const next = new Set(prev);
        next.delete(key);
        return next;
      });
      setDismissedIds((prev) => {
        if (!prev.has(key)) return prev;
        const next = new Set(prev);
        next.delete(key);
        return next;
      });

      showToast({
        variant: "danger",
        message: `Couldn't dismiss ${formatBeatmapLabel(recommendation)}. Restored to list.`,
      });
    },
  });

  const undoDismissMutation = useMutation<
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

      const existingTimer = dismissTimersRef.current.get(key);
      if (existingTimer !== undefined) {
        clearTimeout(existingTimer);
        dismissTimersRef.current.delete(key);
      }

      setDismissingIds((prev) => {
        if (!prev.has(key)) return prev;
        const next = new Set(prev);
        next.delete(key);
        return next;
      });
      setDismissedIds((prev) => {
        if (!prev.has(key)) return prev;
        const next = new Set(prev);
        next.delete(key);
        return next;
      });
      if (toastId != null) {
        dismissToast(toastId);
      }

      return { key, recommendation };
    },
    onError: (_err, _vars, context) => {
      if (!context) return;
      const { key, recommendation } = context;

      setDismissedIds((prev) => {
        const next = new Set(prev);
        next.add(key);
        return next;
      });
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
      dismissMutation.mutate({ recommendation, position, payload });
    },
    [
      dismissedIds,
      dismissingIds,
      resolveOriginalPosition,
      buildFeedbackPayload,
      dismissMutation,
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
      undoDismissMutation.mutate({
        recommendation,
        position,
        payload,
        toastId: toastItem.id,
      });
    },
    [buildFeedbackPayload, dismissToast, undoDismissMutation]
  );

  const rawTarget = isSearchActive ? searchResult : result;

  // Memoized view selector: filters out dismissed variants without re-fetching.
  // Depends on `rawTarget` (whose reference changes whenever `version` bumps on
  // in-place sparse-array page loads) so newly fetched pages re-enter the view.
  const { activeRows, activeTotalCount } = useMemo(() => {
    const { rows: rawRows, totalCount: rawTotalCount } = rawTarget;
    if (dismissedIds.size === 0) {
      return { activeRows: rawRows, activeTotalCount: rawTotalCount };
    }

    const filtered: Array<Recommendation | undefined> = [];
    let hiddenCount = 0;

    for (let i = 0; i < rawTotalCount; i++) {
      const row = rawRows[i];
      if (row === undefined) {
        filtered.push(undefined);
        continue;
      }

      const key = variantKeyOf(row);
      if (key !== undefined && dismissedIds.has(key)) {
        hiddenCount += 1;
        continue;
      }

      filtered.push(row);
    }

    return {
      activeRows: filtered,
      activeTotalCount: Math.max(0, rawTotalCount - hiddenCount),
    };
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
