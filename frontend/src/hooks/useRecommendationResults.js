import { useCallback, useEffect, useRef, useState } from "react";
import { isCancelledError, useQueryClient } from "@tanstack/react-query";

import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
} from "../api/client";

// Matches RECOMMENDATION_PAGE_SIZE in beatmap_recommender/routes/common.py.
const RECOMMENDATION_PAGE_SIZE = 1000;
const SEARCH_DEBOUNCE_MS = 200;
// Matches RESULT_TTL_SECONDS on the backend (30 minutes).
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

const isAborted = (err) => err?.name === "AbortError" || isCancelledError(err);

function buildSparseRows(firstPage, totalCount) {
  const rows = new Array(totalCount);
  firstPage.forEach((item, index) => {
    rows[index] = item;
  });
  return rows;
}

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
      queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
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
    queryClient.cancelQueries({ queryKey: ["recommendationPage"] });
    setSearchResult(EMPTY_SEARCH);
  }, [queryClient]);

  const resetSearch = useCallback(() => {
    clearSearchResults();
    setSearchQuery("");
  }, [clearSearchResults]);

  const runRecommendations = useCallback(
    async (settings, { onSuccess } = {}) => {
      runRef.current?.controller.abort();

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

        const firstPage = Array.isArray(data?.recommendations)
          ? data.recommendations
          : [];
        const totalCount = data?.total_count ?? firstPage.length;
        const resolvedId = data?.recommendation_id ?? recommendationId;

        queryClient.removeQueries({ queryKey: ["recommendationPage"] });
        queryClient.setQueryData(
          ["recommendationPage", resolvedId, "", 0],
          data
        );
        resetSearch();

        setResult({
          id: resolvedId,
          playerId: data?.player_id ?? settings.player_id,
          totalCount,
          rows: buildSparseRows(firstPage, totalCount),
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

        queryClient
          .fetchQuery({
            queryKey: ["recommendationPage", id, query, page],
            queryFn: ({ signal }) =>
              getRecommendationPage(id, offset, RECOMMENDATION_PAGE_SIZE, {
                signal,
                ...(query ? { query } : {}),
              }),
            staleTime: RESULT_STALE_TIME_MS,
          })
          .then((data) => {
            if (rows[offset] !== undefined) {
              return;
            }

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
                err.message ||
                  (isSearchActive
                    ? "Failed to load search results."
                    : "Failed to load recommendations.")
              );
            }
          });
      }
    },
    [queryClient, result, searchResult, isSearchActive]
  );

  const runSearch = useCallback(
    (recommendationId, query) => {
      const token = ++searchTokenRef.current;
      queryClient.cancelQueries({
        queryKey: ["recommendationPage", recommendationId],
      });

      queryClient
        .fetchQuery({
          queryKey: ["recommendationPage", recommendationId, query, 0],
          queryFn: ({ signal }) =>
            getRecommendationPage(
              recommendationId,
              0,
              RECOMMENDATION_PAGE_SIZE,
              { signal, query }
            ),
          staleTime: RESULT_STALE_TIME_MS,
        })
        .then((data) => {
          if (searchTokenRef.current !== token) {
            return;
          }

          const firstPage = Array.isArray(data?.recommendations)
            ? data.recommendations
            : [];
          const totalCount = data?.total_count ?? firstPage.length;
          const positions = new Array(totalCount);

          firstPage.forEach((_, index) => {
            positions[index] = data?.positions?.[index] ?? index;
          });

          setSearchResult({
            query,
            totalCount,
            rows: buildSparseRows(firstPage, totalCount),
            positions,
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
    [queryClient]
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
      const { id, playerId, rows } = result;
      let position;

      if (isSearchActive) {
        const searchIndex = searchResult.rows.indexOf(recommendation);
        position =
          searchIndex === -1
            ? -1
            : (searchResult.positions[searchIndex] ?? searchIndex);
      } else {
        position = rows.indexOf(recommendation);
      }

      if (!id || position === -1) {
        return;
      }

      sendFeedback({
        event_type: eventType,
        recommendation_id: id,
        variant_id: recommendation.variant_id,
        position,
        for_player_id: playerId,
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
