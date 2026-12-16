import { useCallback, useEffect, useRef, useState } from "react";
import { CancelledError, useQueryClient } from "@tanstack/react-query";

import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
} from "../api/client";

// Matches DEFAULT_PAGE_SIZE in backend/.../controller/RecommendController.java.
const RECOMMENDATION_PAGE_SIZE = 1000;
const SEARCH_DEBOUNCE_MS = 200;
// Matches ResultCache.RESULT_TTL_NANOS on the backend (30 minutes).
const RESULT_STALE_TIME_MS = 30 * 60_000;

const EMPTY_RESULT = {
  id: null,
  playerId: null,
  totalCount: 0,
  rows: [],
  version: 0,
};

const EMPTY_SEARCH = {
  query: "",
  totalCount: 0,
  rows: [],
  positions: [],
  version: 0,
  loading: false,
};

const isAborted = (err) => err?.name === "AbortError" || err instanceof CancelledError;

// Pre-allocate a sparse array of length `totalCount` so the virtualizer knows
// the full scrollable extent immediately while later pages load on demand.
function buildSparseList(data, includePositions = false) {
  const firstPage = Array.isArray(data?.recommendations) ? data.recommendations : [];
  const totalCount = data?.total_count ?? firstPage.length;
  const rows = new Array(totalCount);
  const positions = includePositions ? new Array(totalCount) : null;
  firstPage.forEach((item, index) => {
    rows[index] = item;
    if (positions) {
      positions[index] = data?.positions?.[index] ?? index;
    }
  });
  return includePositions ? { totalCount, rows, positions } : { totalCount, rows };
}

/**
 * Orchestrates recommendation generation, cancellation, paginated lazy loading,
 * debounced server-side search, and interaction feedback telemetry.
 *
 * @returns {{
 *   result: { id: string | null, playerId: number | null, totalCount: number, rows: Array<object | undefined>, version: number },
 *   searchQuery: string,
 *   searchResult: { query: string, totalCount: number, rows: Array<object | undefined>, positions: Array<number | undefined>, version: number, loading: boolean },
 *   loading: boolean,
 *   error: string | null,
 *   setError: import("react").Dispatch<import("react").SetStateAction<string | null>>,
 *   hasResults: boolean,
 *   isSearchActive: boolean,
 *   activeRows: Array<object | undefined>,
 *   activeTotalCount: number,
 *   runRecommendations: (settings: object, options?: { onSuccess?: () => void }) => Promise<void>,
 *   cancelRecommendations: () => Promise<void>,
 *   loadRange: (startIndex: number, endIndex: number) => void,
 *   handleSearchChange: (nextQuery: string) => void,
 *   resetSearch: () => void,
 *   handleFeedback: (eventType: string, recommendation: object) => void
 * }} Recommendation results state and action handlers.
 */
export function useRecommendationResults() {
  const queryClient = useQueryClient();

  const [result, setResult] = useState(EMPTY_RESULT);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchResult, setSearchResult] = useState(EMPTY_SEARCH);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);

  // Active POST /recommend request as { controller, id }, or null.
  const runRef = useRef(null);
  const searchTimerRef = useRef(null);
  // Monotonic token so a stale search response never overwrites a newer query.
  const searchTokenRef = useRef(0);

  useEffect(() => {
    return () => {
      clearTimeout(searchTimerRef.current);
      runRef.current?.controller.abort();
      void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    };
  }, [queryClient]);

  const finishRun = (run) => {
    if (runRef.current === run) {
      runRef.current = null;
      setLoading(false);
    }
  };

  const clearSearchResults = useCallback(() => {
    clearTimeout(searchTimerRef.current);
    searchTimerRef.current = null;
    searchTokenRef.current += 1;
    void queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    setSearchResult(EMPTY_SEARCH);
  }, [queryClient]);

  const resetSearch = useCallback(() => {
    clearSearchResults();
    setSearchQuery("");
  }, [clearSearchResults]);

  const fetchPage = useCallback(
    (recommendationId, page, query = "") =>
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
    async (settings, { onSuccess } = {}) => {
      runRef.current?.controller.abort();

      // Pre-generate the recommendation ID so /cancel can target this run
      // before POST /recommend returns response headers.
      const run = { controller: new AbortController(), id: crypto.randomUUID() };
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
        queryClient.setQueryData(["recommendationPage", resolvedId, "", 0], data);
        resetSearch();

        setResult({
          id: resolvedId,
          playerId: data?.player_id ?? settings.player_id,
          ...buildSparseList(data),
          version: 0,
        });
        onSuccess?.();
      } catch (err) {
        if (err.name === "AbortError") {
          return;
        }

        console.error("Recommendation request failed:", err);
        setError(err.message || "Failed to generate recommendations.");
        queryClient.removeQueries({ queryKey: ["recommendationPage"] });
        resetSearch();
        setResult(EMPTY_RESULT);
      } finally {
        finishRun(run);
      }
    },
    [queryClient, resetSearch]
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
    (startIndex, endIndex) => {
      const { id } = result;
      const target = isSearchActive ? searchResult : result;
      const { totalCount, rows } = target;
      const query = isSearchActive ? searchResult.query : "";

      if (!id || totalCount === 0) {
        return;
      }

      const firstPage = Math.floor(startIndex / RECOMMENDATION_PAGE_SIZE);
      const lastPage = Math.floor(
        Math.min(endIndex, totalCount - 1) / RECOMMENDATION_PAGE_SIZE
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

            const setTarget = isSearchActive ? setSearchResult : setResult;
            const matchKey = isSearchActive ? "query" : "id";
            const matchVal = isSearchActive ? query : id;
            setTarget((current) =>
              current[matchKey] === matchVal
                ? { ...current, version: current.version + 1 }
                : current
            );
          })
          .catch((err) => {
            if (!isAborted(err)) {
              console.error("Recommendation page request failed:", err);
              setError(
                err.message ||
                  (isSearchActive
                    ? "Failed to load search results."
                    : "Failed to load recommendations.")
              );
            }
          });
      }
    },
    [fetchPage, result, searchResult, isSearchActive]
  );

  const runSearch = useCallback(
    (recommendationId, query) => {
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
          setError(err.message || "Failed to search recommendations.");
          setSearchResult((current) => ({ ...current, loading: false }));
        });
    },
    [queryClient, fetchPage]
  );

  const handleSearchChange = useCallback(
    (nextQuery) => {
      setSearchQuery(nextQuery);

      const trimmed = nextQuery.trim();
      if (!trimmed || !result.id || result.totalCount === 0) {
        clearSearchResults();
        return;
      }

      clearTimeout(searchTimerRef.current);
      setSearchResult((current) => ({ ...current, loading: true }));
      const recommendationId = result.id;
      searchTimerRef.current = setTimeout(() => {
        runSearch(recommendationId, trimmed);
      }, SEARCH_DEBOUNCE_MS);
    },
    [result.id, result.totalCount, clearSearchResults, runSearch]
  );

  const handleFeedback = useCallback(
    (eventType, recommendation) => {
      const target = isSearchActive ? searchResult : result;
      const index = target.rows.indexOf(recommendation);
      let position = -1;
      if (index !== -1) {
        position = isSearchActive ? (searchResult.positions[index] ?? index) : index;
      }

      if (!result.id || position === -1) {
        return;
      }

      void sendFeedback({
        event_type: eventType,
        recommendation_id: result.id,
        variant_id: recommendation.variant_id,
        position,
        for_player_id: result.playerId,
        final_score: recommendation.final_score,
      });
    },
    [result, isSearchActive, searchResult]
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
    activeRows: isSearchActive ? searchResult.rows : result.rows,
    activeTotalCount: isSearchActive
      ? searchResult.totalCount
      : result.totalCount,
    runRecommendations,
    cancelRecommendations,
    loadRange,
    handleSearchChange,
    resetSearch,
    handleFeedback,
  };
}
