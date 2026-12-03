import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, Container } from "react-bootstrap";

import RecommendationBody from "../components/recommendations/RecommendationBody";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
} from "../api/client";

import { createDefaultSettings } from "../utils/recommendation";

import SiteHeader from "../components/SiteHeader.jsx";
import RecommendationSettingsModal from "../components/recommendations/RecommendationSettingsModal.jsx";

import "./RecommendationsPage.css";

// This must be the same as RECOMMENDATION_PAGE_SIZE in main.py, which also
// sets the size of the first page that POST /recommend returns.
const RECOMMENDATION_PAGE_SIZE = 1000;

// Delay before sending a search request after the user stops typing.
const SEARCH_DEBOUNCE_MS = 200;

// The scores of a variant that the breakdown shows when the user clicks a row.
const SCORE_BREAKDOWN = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Preference", "mod_preference"],
  ["Classifier", "classifier_score"],
];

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

function RecommendationsPage({ user, logout }) {
  // App renders this page only after the user loaded, so the initial settings
  // can use the ID of the user directly.
  const [settings, setSettings] = useState(() => ({
    ...createDefaultSettings(),
    player_id: user?.player_id ?? null,
  }));

  // A full result can have millions of rows, so it stays on the server. `rows`
  // is a sparse array of length totalCount. Each page goes into it when the
  // page loads. `version` goes up after each write, so that the table renders
  // again.
  const [result, setResult] = useState(EMPTY_RESULT);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);
  const [selectedRecommendation, setSelectedRecommendation] = useState(null);

  // Search-within-results state. `result` stays intact while searching so
  // clearing the search input restores the full list without a network request.
  const [searchQuery, setSearchQuery] = useState("");
  const [mobileSearchOpen, setMobileSearchOpen] = useState(false);
  const [searchResult, setSearchResult] = useState(EMPTY_SEARCH);

  // The running recommendation request as { controller, id }, or null if no
  // request runs. `loading` is true exactly when this is not null.
  const runRef = useRef(null);

  // The page requests that run for the current result, and their AbortController.
  const loadingPagesRef = useRef(new Set());
  const pageAbortControllerRef = useRef(null);

  // Search debounce timer, in-flight request controller, loaded pages, and input ref.
  const searchTimerRef = useRef(null);
  const searchAbortControllerRef = useRef(null);
  const loadingSearchPagesRef = useRef(new Set());
  const searchInputRef = useRef(null);

  // Clean up any pending search timer / requests on unmount.
  useEffect(() => {
    return () => {
      clearTimeout(searchTimerRef.current);
      searchAbortControllerRef.current?.abort();
    };
  }, []);

  // Press "/" to focus the search bar when recommendations are visible.
  useEffect(() => {
    if (result.totalCount === 0) {
      return;
    }

    const handleGlobalKeyDown = (e) => {
      if (e.key !== "/" || e.ctrlKey || e.metaKey || e.altKey) {
        return;
      }

      const tag = e.target?.tagName;
      if (
        tag === "INPUT" ||
        tag === "TEXTAREA" ||
        tag === "SELECT" ||
        e.target?.isContentEditable
      ) {
        return;
      }

      e.preventDefault();
      setMobileSearchOpen(true);
      requestAnimationFrame(() => {
        searchInputRef.current?.focus();
      });
    };

    window.addEventListener("keydown", handleGlobalKeyDown);
    return () => window.removeEventListener("keydown", handleGlobalKeyDown);
  }, [result.totalCount]);

  const clearSearchResults = useCallback(() => {
    clearTimeout(searchTimerRef.current);
    searchTimerRef.current = null;
    searchAbortControllerRef.current?.abort();
    searchAbortControllerRef.current = null;
    loadingSearchPagesRef.current = new Set();
    setSearchResult(EMPTY_SEARCH);
  }, []);

  const resetSearch = useCallback(
    (closeMobile = false) => {
      clearSearchResults();
      setSearchQuery("");
      if (closeMobile) {
        setMobileSearchOpen(false);
      }
    },
    [clearSearchResults]
  );

  // Hide the breakdown automatically after 2 seconds.
  useEffect(() => {
    if (!selectedRecommendation) {
      return;
    }

    const timer = setTimeout(() => {
      setSelectedRecommendation(null);
    }, 2000);

    return () => clearTimeout(timer);
  }, [selectedRecommendation]);

  const updateSetting = (key, value) => {
    setSettings((current) => ({
      ...current,
      [key]: value,
    }));
  };

  const updateNestedSetting = (key, name, value) => {
    setSettings((current) => ({
      ...current,
      [key]: {
        ...current[key],
        [name]: value,
      },
    }));
  };

  // Move to "no request runs", but only if `run` is still the current run.
  // An older run must not stop the spinner of a newer run.
  const finishRun = (run) => {
    if (runRef.current === run) {
      runRef.current = null;
      setLoading(false);
    }
  };

  const handleSubmit = async () => {
    // Cancel the request that runs now, if there is one.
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

      // null means that the backend confirmed the cancellation before the
      // browser aborted the request. In both cases, keep the previous results.
      if (data === null || controller.signal.aborted) {
        return;
      }

      const firstPage = Array.isArray(data?.recommendations)
        ? data.recommendations
        : [];
      const totalCount = data?.total_count ?? firstPage.length;

      pageAbortControllerRef.current?.abort();
      pageAbortControllerRef.current = new AbortController();
      loadingPagesRef.current = new Set();
      resetSearch(true);

      const rows = new Array(totalCount);
      firstPage.forEach((recommendation, index) => {
        rows[index] = recommendation;
      });

      setResult({
        id: data?.recommendation_id ?? recommendationId,
        // The user can change the settings after the run, so keep the player here.
        playerId: data?.player_id ?? settings.player_id,
        totalCount,
        rows,
        version: 0,
      });
    } catch (err) {
      if (err.name === "AbortError") {
        return;
      }

      console.error("Recommendation request failed:", err);
      setError(err.message || "Failed to generate recommendations.");
      pageAbortControllerRef.current?.abort();
      resetSearch(true);
      setResult(EMPTY_RESULT);
    } finally {
      finishRun(run);
    }
  };

  const hasResults = result.totalCount > 0;
  const isSearchActive =
    hasResults && searchQuery.trim() !== "" && searchResult.query !== "";
  const isMobileSearchShown = mobileSearchOpen || searchQuery.length > 0;

  // Fetch any pages in [startIndex, endIndex] that have not loaded yet for the
  // active list (either the unfiltered result or the current search result).
  const loadRange = useCallback(
    (startIndex, endIndex) => {
      const { id } = result;
      const target = isSearchActive ? searchResult : result;
      const { totalCount, rows } = target;
      const query = isSearchActive ? searchResult.query : "";

      if (!id || totalCount === 0) {
        return;
      }

      const loadingPages = isSearchActive
        ? loadingSearchPagesRef.current
        : loadingPagesRef.current;
      const signal = isSearchActive
        ? searchAbortControllerRef.current?.signal
        : pageAbortControllerRef.current?.signal;
      const firstPage = Math.floor(startIndex / RECOMMENDATION_PAGE_SIZE);
      const lastPage = Math.floor(
        Math.min(endIndex, totalCount - 1) / RECOMMENDATION_PAGE_SIZE
      );

      for (let page = firstPage; page <= lastPage; page++) {
        const offset = page * RECOMMENDATION_PAGE_SIZE;

        if (rows[offset] !== undefined || loadingPages.has(page)) {
          continue;
        }

        loadingPages.add(page);

        getRecommendationPage(id, offset, RECOMMENDATION_PAGE_SIZE, {
          signal,
          ...(query ? { query } : {}),
        })
          .then((data) => {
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
            if (err.name !== "AbortError") {
              console.error("Recommendation page request failed:", err);
              setError(
                err.message ||
                  (isSearchActive
                    ? "Failed to load search results."
                    : "Failed to load recommendations.")
              );
            }
          })
          .finally(() => {
            loadingPages.delete(page);
          });
      }
    },
    [result, searchResult, isSearchActive]
  );

  const runSearch = useCallback((recommendationId, query) => {
    searchAbortControllerRef.current?.abort();
    const controller = new AbortController();
    searchAbortControllerRef.current = controller;
    loadingSearchPagesRef.current = new Set([0]);

    getRecommendationPage(recommendationId, 0, RECOMMENDATION_PAGE_SIZE, {
      signal: controller.signal,
      query,
    })
      .then((data) => {
        if (controller.signal.aborted) {
          return;
        }

        const firstPage = Array.isArray(data?.recommendations)
          ? data.recommendations
          : [];
        const totalCount = data?.total_count ?? firstPage.length;
        const rows = new Array(totalCount);
        const positions = new Array(totalCount);

        firstPage.forEach((recommendation, index) => {
          rows[index] = recommendation;
          positions[index] = data?.positions?.[index] ?? index;
        });

        setSearchResult({
          query,
          totalCount,
          rows,
          positions,
          version: 0,
          loading: false,
        });
      })
      .catch((err) => {
        if (err.name === "AbortError") {
          return;
        }

        console.error("Recommendation search failed:", err);
        setError(err.message || "Failed to search recommendations.");
        setSearchResult((current) => ({ ...current, loading: false }));
      })
      .finally(() => {
        loadingSearchPagesRef.current.delete(0);
      });
  }, []);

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

  const handleToggleMobileSearch = useCallback(() => {
    if (isMobileSearchShown) {
      resetSearch(true);
    } else {
      setMobileSearchOpen(true);
      requestAnimationFrame(() => {
        searchInputRef.current?.focus();
      });
    }
  }, [isMobileSearchShown, resetSearch]);

  const activeRows = isSearchActive ? searchResult.rows : result.rows;
  const activeTotalCount = isSearchActive
    ? searchResult.totalCount
    : result.totalCount;

  // Log a click or a preview of a row.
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

      // The row is from an earlier result, so its position is not known.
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

  const handleCancel = async () => {
    const run = runRef.current;
    if (!run) {
      return;
    }

    // Tell the backend to stop the running recommendation.
    try {
      await cancelRecommendation(run.id);
    } catch (err) {
      console.error("Failed to send recommendation cancellation:", err);
    }

    // Also abort the request of the browser.
    run.controller.abort();
    finishRun(run);
  };

  const handleLogout = async () => {
    try {
      await logout();
    } catch (err) {
      setError(err.message || "Failed to log out.");
    }
  };

  return (
    <AudioPreviewProvider playlist={activeRows} onFeedback={handleFeedback}>
      <div
        className="recommendations-page d-flex flex-column position-relative"
        style={{
          height: "100dvh",
          overflow: "hidden",
        }}
      >
        <SiteHeader
          settings={settings}
          updateSetting={updateSetting}
          onRunRecommendations={handleSubmit}
          onCancelRecommendations={handleCancel}
          loading={loading}
          advancedSettingsButton={
            <RecommendationSettingsModal
              settings={settings}
              updateSetting={updateSetting}
              updateNestedSetting={updateNestedSetting}
              onRunRecommendations={handleSubmit}
              onCancelRecommendations={handleCancel}
              loading={loading}
            />
          }
          showSearchToggle={hasResults && !loading}
          searchOpen={isMobileSearchShown}
          onToggleSearch={handleToggleMobileSearch}
          logout={handleLogout}
        />

        <main
          className="recommendations-main flex-grow-1 d-flex flex-column overflow-hidden"
          style={{ minHeight: 0 }}
        >
          <Container
            fluid
            className="recommendations-container px-2 px-md-4 py-2 flex-grow-1 d-flex flex-column overflow-hidden"
            style={{ minHeight: 0 }}
          >
            {error && (
              <Alert
                variant="danger"
                dismissible
                onClose={() => setError(null)}
                className="flex-shrink-0 mb-2"
              >
                {error}
              </Alert>
            )}

            {hasResults && !loading && (
              <RecommendationSearchBar
                query={searchQuery}
                onChange={handleSearchChange}
                onClear={() => resetSearch(false)}
                onCloseMobile={() => setMobileSearchOpen(false)}
                mobileOpen={mobileSearchOpen}
                inputRef={searchInputRef}
                totalCount={result.totalCount}
                filteredCount={searchResult.totalCount}
                isFiltered={isSearchActive}
                searching={searchResult.loading}
              />
            )}

            <div
              className="flex-grow-1 d-flex flex-column overflow-hidden"
              style={{ minHeight: 0 }}
            >
              <RecommendationBody
                recommendations={activeRows}
                totalCount={activeTotalCount}
                onVisibleRangeChange={loadRange}
                loading={loading}
                onSelectRecommendation={setSelectedRecommendation}
                onFeedback={handleFeedback}
                emptyMessage={
                  isSearchActive
                    ? `No recommendations match "${searchResult.query}".`
                    : undefined
                }
                listKey={`${result.id ?? ""}:${isSearchActive ? searchResult.query : ""}`}
              />
            </div>
          </Container>
        </main>

        {/* At the bottom right, next to the audio player. Small screens hide
            it (see RecommendationsPage.css). */}
        {selectedRecommendation && (
          <div className="score-breakdown shadow-lg">
            <Alert
              variant="info"
              dismissible
              onClose={() => setSelectedRecommendation(null)}
              className="mb-0 border shadow-sm text-center"
            >
              <div className="fw-bold mb-2">
                {`Breakdown for ${selectedRecommendation.artist} - ${selectedRecommendation.title} [${selectedRecommendation.version}]:`}
              </div>

              <div className="d-flex flex-wrap justify-content-center gap-3 small">
                {SCORE_BREAKDOWN.map(([label, key]) => (
                  <div key={key}>
                    <strong>{label}:</strong>{" "}
                    {Number(selectedRecommendation[key]).toFixed(4)}
                  </div>
                ))}
              </div>
            </Alert>
          </div>
        )}
      </div>
    </AudioPreviewProvider>
  );
}

export default RecommendationsPage;
