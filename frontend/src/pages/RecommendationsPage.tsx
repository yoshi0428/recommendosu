import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, Button, Container, Toast, ToastContainer } from "react-bootstrap";

import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import FilterPresetBar from "../components/recommendations/FilterPresetBar";
import RecommendationBody from "../components/recommendations/RecommendationBody";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import SiteHeader from "../components/SiteHeader";
import { useFilterPresets } from "../hooks/useFilterPresets";
import { useRecommendationResults } from "../hooks/useRecommendationResults";
import type {
  FilterPreset,
  Recommendation,
  RecommendationFilters,
  RecommendationSettings,
  UpdateNestedSettingFn,
  UpdateSettingFn,
  User,
} from "../types/recommendation";
import { applyPresetFilters, createDefaultFilters } from "../utils/filterPresets";
import { createDefaultSettings } from "../utils/recommendation";

import "./RecommendationsPage.css";

type ScoreBreakdownKey =
  | "final_score"
  | "content_similarity"
  | "difficulty_score"
  | "mod_preference"
  | "classifier_score";

// The scores of a variant that the breakdown shows when the user clicks a row.
const SCORE_BREAKDOWN: ReadonlyArray<readonly [string, ScoreBreakdownKey]> = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Preference", "mod_preference"],
  ["Classifier", "classifier_score"],
];

const DIRECT_HINT_DISMISSED_KEY = "recommendosu:directLinkHintDismissed";

const loadDirectHintDismissed = (): boolean => {
  try {
    return localStorage.getItem(DIRECT_HINT_DISMISSED_KEY) === "1";
  } catch {
    return false;
  }
};

const saveDirectHintDismissed = (): void => {
  try {
    localStorage.setItem(DIRECT_HINT_DISMISSED_KEY, "1");
  } catch {
    // Storage can be unavailable (private mode or blocked site data).
  }
};

export interface RecommendationsPageProps {
  user: User;
  logout: () => Promise<void>;
}

/**
 * Authenticated main workspace displaying recommendation filters, searchable
 * virtualized results, audio previews, and click-to-inspect score breakdowns.
 */
function RecommendationsPage({ user, logout }: RecommendationsPageProps) {
  const [settings, setSettings] = useState<RecommendationSettings>(() => ({
    ...createDefaultSettings(),
    player_id: user?.player_id ?? null,
  }));
  const [selectedRecommendation, setSelectedRecommendation] =
    useState<Recommendation | null>(null);
  const [directHintDismissed, setDirectHintDismissed] = useState(
    loadDirectHintDismissed
  );
  const [directHintRecommendation, setDirectHintRecommendation] =
    useState<Recommendation | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);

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

  const { presets, activePresetId, savePreset, deletePreset } =
    useFilterPresets(settings);

  // Press "/" to focus the search bar when recommendations are visible.
  useEffect(() => {
    if (!hasResults) {
      return;
    }

    const handleGlobalKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "/" || e.ctrlKey || e.metaKey || e.altKey) {
        return;
      }

      const target = e.target as HTMLElement | null;
      const tag = target?.tagName;
      if (
        tag === "INPUT" ||
        tag === "TEXTAREA" ||
        tag === "SELECT" ||
        target?.isContentEditable
      ) {
        return;
      }

      e.preventDefault();
      searchInputRef.current?.focus();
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

  const updateSetting: UpdateSettingFn = (key, value) => {
    setSettings((current) => ({ ...current, [key]: value }));
  };

  const updateNestedSetting: UpdateNestedSettingFn = (key, name, value) => {
    setSettings((current) => ({
      ...current,
      [key]: { ...current[key], [name]: value },
    }));
  };

  const handleSubmit = () => {
    void runRecommendations(settings);
  };

  const applyAndRunFilters = (filters: RecommendationFilters) => {
    const nextSettings = applyPresetFilters(
      filters,
      settings.player_id ?? user?.player_id ?? null
    );
    setSettings(nextSettings);
    void runRecommendations(nextSettings);
  };

  const handleSelectDefault = () => applyAndRunFilters(createDefaultFilters());

  const handleSelectPreset = (preset: FilterPreset) =>
    applyAndRunFilters(preset.filters);

  const handleLogout = async () => {
    try {
      await logout();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Failed to log out.");
    }
  };

  const handleDirectOpen = useCallback(
    (recommendation: Recommendation) => {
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
          onCancelRecommendations={() => {
            void cancelRecommendations();
          }}
          onSavePreset={savePreset}
          loading={loading}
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
