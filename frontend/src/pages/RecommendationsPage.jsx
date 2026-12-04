import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, Container } from "react-bootstrap";

import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import RecommendationBody from "../components/recommendations/RecommendationBody";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import RecommendationSettingsModal from "../components/recommendations/RecommendationSettingsModal.jsx";
import SiteHeader from "../components/SiteHeader.jsx";
import { useRecommendationResults } from "../hooks/useRecommendationResults";
import { createDefaultSettings } from "../utils/recommendation";

import "./RecommendationsPage.css";

// The scores of a variant that the breakdown shows when the user clicks a row.
const SCORE_BREAKDOWN = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Preference", "mod_preference"],
  ["Classifier", "classifier_score"],
];

function RecommendationsPage({ user, logout }) {
  const [settings, setSettings] = useState(() => ({
    ...createDefaultSettings(),
    player_id: user?.player_id ?? null,
  }));
  const [selectedRecommendation, setSelectedRecommendation] = useState(null);
  const [mobileSearchOpen, setMobileSearchOpen] = useState(false);
  const searchInputRef = useRef(null);

  const {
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
    runRecommendations,
    cancelRecommendations,
    loadRange,
    handleSearchChange,
    resetSearch,
    handleFeedback,
  } = useRecommendationResults();

  // Press "/" to focus the search bar when recommendations are visible.
  useEffect(() => {
    if (!hasResults) {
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
  }, [hasResults]);

  // Hide the score breakdown automatically after 2 seconds.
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
    setSettings((current) => ({ ...current, [key]: value }));
  };

  const updateNestedSetting = (key, name, value) => {
    setSettings((current) => ({
      ...current,
      [key]: { ...current[key], [name]: value },
    }));
  };

  const handleSubmit = () =>
    runRecommendations(settings, {
      onSuccess: () => setMobileSearchOpen(false),
    });

  const isMobileSearchShown = mobileSearchOpen || searchQuery.length > 0;

  const handleToggleMobileSearch = useCallback(() => {
    if (isMobileSearchShown) {
      resetSearch();
      setMobileSearchOpen(false);
    } else {
      setMobileSearchOpen(true);
      requestAnimationFrame(() => {
        searchInputRef.current?.focus();
      });
    }
  }, [isMobileSearchShown, resetSearch]);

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
          onCancelRecommendations={cancelRecommendations}
          loading={loading}
          advancedSettingsButton={
            <RecommendationSettingsModal
              settings={settings}
              updateSetting={updateSetting}
              updateNestedSetting={updateNestedSetting}
              onRunRecommendations={handleSubmit}
              onCancelRecommendations={cancelRecommendations}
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
                onClear={resetSearch}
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
