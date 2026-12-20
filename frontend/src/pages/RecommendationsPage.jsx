import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, Button, Container, Toast, ToastContainer } from "react-bootstrap";

import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import FilterPresetBar from "../components/recommendations/FilterPresetBar";
import RecommendationBody from "../components/recommendations/RecommendationBody";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import SiteHeader from "../components/SiteHeader.jsx";
import { useFilterPresets } from "../hooks/useFilterPresets";
import { useRecommendationResults } from "../hooks/useRecommendationResults";
import { applyPresetFilters, createDefaultFilters } from "../utils/filterPresets";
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

const DIRECT_HINT_DISMISSED_KEY = "recommendosu:directLinkHintDismissed";

const loadDirectHintDismissed = () => {
  try {
    return localStorage.getItem(DIRECT_HINT_DISMISSED_KEY) === "1";
  } catch {
    return false;
  }
};

const saveDirectHintDismissed = () => {
  try {
    localStorage.setItem(DIRECT_HINT_DISMISSED_KEY, "1");
  } catch {
    // Storage can be unavailable (private mode or blocked site data).
  }
};

/**
 * Authenticated main workspace displaying recommendation filters, searchable
 * virtualized results, audio previews, and click-to-inspect score breakdowns.
 *
 * @param {object} props
 * @param {{ player_id?: number }} props.user - Authenticated osu! user profile.
 * @param {() => Promise<void>} props.logout - Callback to sign out the current session.
 * @returns {import("react").JSX.Element} Recommendations workspace view.
 */
function RecommendationsPage({ user, logout }) {
  const [settings, setSettings] = useState(() => ({
    ...createDefaultSettings(),
    player_id: user?.player_id ?? null,
  }));
  const [selectedRecommendation, setSelectedRecommendation] = useState(null);
  const [directHintDismissed, setDirectHintDismissed] = useState(
    loadDirectHintDismissed
  );
  const [directHintRecommendation, setDirectHintRecommendation] = useState(null);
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
  } = useRecommendationResults();

  const {
    presets,
    activePresetId,
    savePreset,
    deletePreset,
  } = useFilterPresets(settings);

  const openMobileSearch = useCallback(() => {
    setMobileSearchOpen(true);
    // Defer focus by one frame so the search bar is no longer display: none on mobile when focused.
    requestAnimationFrame(() => searchInputRef.current?.focus());
  }, []);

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
      openMobileSearch();
    };

    window.addEventListener("keydown", handleGlobalKeyDown);
    return () => window.removeEventListener("keydown", handleGlobalKeyDown);
  }, [hasResults, openMobileSearch]);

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

  const applyAndRunFilters = (filters) => {
    const nextSettings = applyPresetFilters(
      filters,
      settings.player_id ?? user?.player_id ?? null
    );
    setSettings(nextSettings);
    void runRecommendations(nextSettings, {
      onSuccess: () => setMobileSearchOpen(false),
    });
  };

  const handleSelectDefault = () => applyAndRunFilters(createDefaultFilters());

  const handleSelectPreset = (preset) => applyAndRunFilters(preset.filters);

  const isMobileSearchShown = mobileSearchOpen || searchQuery.length > 0;

  const handleToggleMobileSearch = useCallback(() => {
    if (isMobileSearchShown) {
      resetSearch();
      setMobileSearchOpen(false);
    } else {
      openMobileSearch();
    }
  }, [isMobileSearchShown, resetSearch, openMobileSearch]);

  const handleLogout = async () => {
    try {
      await logout();
    } catch (err) {
      setError(err.message || "Failed to log out.");
    }
  };

  const handleDirectOpen = useCallback(
    (recommendation) => {
      if (
        !directHintDismissed &&
        (recommendation?.beatmapset_id || recommendation?.beatmap_id)
      ) {
        setDirectHintRecommendation(recommendation);
      }
    },
    [directHintDismissed]
  );

  const dismissDirectHint = useCallback(() => {
    setDirectHintRecommendation(null);
    setDirectHintDismissed(true);
    saveDirectHintDismissed();
  }, []);

  return (
    <AudioPreviewProvider playlist={activeRows} onFeedback={handleFeedback}>
      <div
        className="d-flex flex-column position-relative"
        style={{ height: "100dvh", overflow: "hidden" }}
      >
        <SiteHeader
          settings={settings}
          updateSetting={updateSetting}
          updateNestedSetting={updateNestedSetting}
          onRunRecommendations={handleSubmit}
          onCancelRecommendations={cancelRecommendations}
          onSavePreset={savePreset}
          loading={loading}
          showSearchToggle={hasResults && !loading}
          searchOpen={isMobileSearchShown}
          onToggleSearch={handleToggleMobileSearch}
          logout={handleLogout}
        />

        <Container
          as="main"
          fluid
          className="px-2 px-md-4 py-2 flex-grow-1 d-flex flex-column overflow-hidden"
          // Override flex items' default min-height: auto so the virtualized list shrinks and scrolls within 100dvh.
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

          <RecommendationSearchBar
            disabled={!hasResults || loading}
            presetsBar={
              <FilterPresetBar
                presets={presets}
                activePresetId={activePresetId}
                onSelectDefault={handleSelectDefault}
                onSelectPreset={handleSelectPreset}
                onSavePreset={savePreset}
                onDeletePreset={deletePreset}
              />
            }
            query={searchQuery}
            onChange={handleSearchChange}
            onClear={resetSearch}
            onCloseMobile={() => setMobileSearchOpen(false)}
            mobileOpen={mobileSearchOpen}
            inputRef={searchInputRef}
            totalCount={isSearchActive ? result.totalCount : activeTotalCount}
            filteredCount={activeTotalCount}
            isFiltered={isSearchActive}
            searching={searchResult.loading}
          />

          {directHintRecommendation && (
            <Alert
              variant="secondary"
              dismissible
              onClose={dismissDirectHint}
              className="direct-hint-alert flex-shrink-0 mb-2 py-2 small"
            >
              Downloading <code>.osz</code> via osu.direct mirror. Didn&apos;t
              start?{" "}
              {directHintRecommendation.beatmapset_id && (
                <>
                  <a
                    href={`https://beatconnect.io/b/${directHintRecommendation.beatmapset_id}`}
                    target="_blank"
                    rel="noreferrer"
                    className="alert-link"
                  >
                    Try Beatconnect
                  </a>
                  {directHintRecommendation.beatmap_id ? " or " : "."}
                </>
              )}
              {directHintRecommendation.beatmap_id && (
                <>
                  <a
                    href={`https://osu.ppy.sh/b/${directHintRecommendation.beatmap_id}`}
                    target="_blank"
                    rel="noreferrer"
                    className="alert-link"
                  >
                    open on osu.ppy.sh
                  </a>
                  .
                </>
              )}
            </Alert>
          )}

          <RecommendationBody
            recommendations={activeRows}
            totalCount={activeTotalCount}
            onVisibleRangeChange={loadRange}
            loading={loading}
            onSelectRecommendation={setSelectedRecommendation}
            onFeedback={handleFeedback}
            onDirectOpen={handleDirectOpen}
            onDismiss={handleDismiss}
            dismissingIds={dismissingIds}
            emptyMessage={
              isSearchActive
                ? `No recommendations match "${searchResult.query}".`
                : undefined
            }
            listKey={`${result.id ?? ""}:${isSearchActive ? searchResult.query : ""}`}
          />
        </Container>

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
        {/* Non-intrusive Undo / error toasts for optimistic feedback mutations. */}
        <ToastContainer
          position="bottom-end"
          className="p-3 feedback-toast-container"
        >
          {toasts.map((toastItem) => (
            <Toast
              key={toastItem.id}
              show
              onClose={() => dismissToast(toastItem.id)}
              bg={toastItem.variant === "danger" ? "danger" : "dark"}
              className="border shadow"
            >
              <Toast.Body className="d-flex align-items-center justify-content-between gap-3 text-white py-2 px-3">
                <span className="small">{toastItem.message}</span>
                <div className="d-inline-flex align-items-center gap-2 flex-shrink-0">
                  {toastItem.undoItem && (
                    <Button
                      variant="link"
                      size="sm"
                      className="p-0 fw-semibold text-decoration-none link-info"
                      onClick={() => handleUndoDismiss(toastItem)}
                    >
                      Undo
                    </Button>
                  )}
                  <button
                    type="button"
                    className="btn-close btn-close-white btn-sm"
                    aria-label="Close notification"
                    onClick={() => dismissToast(toastItem.id)}
                  />
                </div>
              </Toast.Body>
            </Toast>
          ))}
        </ToastContainer>
      </div>
    </AudioPreviewProvider>
  );
}

export default RecommendationsPage;
