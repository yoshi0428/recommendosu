import {
  type RefObject,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { Alert, Container } from "react-bootstrap";

import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import FilterPresetBar from "../components/recommendations/FilterPresetBar";
import PlayerProfileModal from "../components/recommendations/PlayerProfilePanel";
import RecommendationBody from "../components/recommendations/RecommendationBody";
import {
  RecommendationToasts,
  ScoreBreakdownAlert,
} from "../components/recommendations/RecommendationOverlays";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import RecommendationSettingsModal from "../components/recommendations/RecommendationSettingsModal";
import SiteHeader from "../components/SiteHeader";
import { useFilterPresets } from "../hooks/useFilterPresets";
import { useRecommendationResults } from "../hooks/useRecommendationResults";
import { useTimeout } from "../hooks/useTimerMap";
import type {
  FilterPreset,
  Recommendation,
  RecommendationFilters,
  RecommendationSettings,
  UpdateSettingFn,
  User,
} from "../types/recommendation";
import {
  type SimilarSeed,
  applyPresetFilters,
  buildInitialSettings,
  buildInitialSimilarSeed,
  buildSeedLabelFromRecommendation,
  buildSimilarSettings,
  createDefaultFilters,
  readInitialUrlState,
  replaceUrlWithSettings,
  resolveSimilarSeedLabel,
  withoutSeed,
} from "../utils/filters";
import { getErrorMessage } from "../utils/recommendation";
import { readStorage, writeStorage } from "../utils/storage";

const DIRECT_HINT_DISMISSED_KEY = "recommendosu:directLinkHintDismissed";
const SCORE_BREAKDOWN_AUTO_HIDE_MS = 6000;

const copyToClipboard = (text: string): void => {
  if (navigator.clipboard?.writeText) {
    void navigator.clipboard.writeText(text).catch(() => {});
  }
};

const hasDirectLinkTarget = (recommendation: Recommendation): boolean =>
  Boolean(recommendation?.beatmapset_id || recommendation?.beatmap_id);

const isEditableEventTarget = (target: EventTarget | null): boolean => {
  const element = target as HTMLElement | null;
  const tag = element?.tagName;
  return (
    tag === "INPUT" ||
    tag === "TEXTAREA" ||
    tag === "SELECT" ||
    Boolean(element?.isContentEditable)
  );
};

function useSearchFocusShortcut(
  enabled: boolean,
  inputRef: RefObject<HTMLInputElement | null>
): void {
  useEffect(() => {
    if (!enabled) {
      return;
    }

    const handleGlobalKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "/" || e.ctrlKey || e.metaKey || e.altKey) {
        return;
      }
      if (isEditableEventTarget(e.target)) {
        return;
      }

      e.preventDefault();
      inputRef.current?.focus();
    };

    window.addEventListener("keydown", handleGlobalKeyDown);
    return () => window.removeEventListener("keydown", handleGlobalKeyDown);
  }, [enabled, inputRef]);
}

export interface RecommendationsPageProps {
  user: User;
  logout: () => Promise<void>;
}

/**
 * Authenticated main workspace displaying recommendation filters, searchable
 * virtualized results, audio previews, and click-to-inspect score breakdowns.
 */
function RecommendationsPage({ user, logout }: Readonly<RecommendationsPageProps>) {
  const [initialUrl] = useState(readInitialUrlState);

  const [settings, setSettings] = useState<RecommendationSettings>(() =>
    buildInitialSettings(
      initialUrl.filters,
      initialUrl.seed,
      user?.player_id ?? null
    )
  );
  const [selectedRecommendation, setSelectedRecommendation] =
    useState<Recommendation | null>(null);
  const [directHintDismissed, setDirectHintDismissed] = useState(
    () => readStorage(DIRECT_HINT_DISMISSED_KEY) === "1"
  );
  const [directHintRecommendation, setDirectHintRecommendation] =
    useState<Recommendation | null>(null);
  const [similarSeed, setSimilarSeed] = useState<SimilarSeed | null>(() =>
    buildInitialSimilarSeed(initialUrl.seed)
  );
  const searchInputRef = useRef<HTMLInputElement | null>(null);
  // Mirror latest settings in a ref so row callbacks stay referentially stable
  // across filter edits, preserving React.memo on RecommendationBody and rows.
  const settingsRef = useRef(settings);
  useEffect(() => {
    settingsRef.current = settings;
  }, [settings]);
  const {
    schedule: scheduleSelectionClear,
    clear: cancelSelectionClear,
  } = useTimeout();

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
  useSearchFocusShortcut(hasResults, searchInputRef);

  // Auto-run when landing on any shared filter or single-map similarity URL.
  // Intentionally omits a one-shot ref guard so React StrictMode's remount
  // re-triggers the run after its simulated unmount aborts the first fetch.
  useEffect(() => {
    if (!initialUrl.hasSharedUrl) {
      return;
    }
    void runRecommendations(settings);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Derive upgraded seed label once matched seed metadata arrives from the first row.
  const similarSeedLabel = resolveSimilarSeedLabel(
    similarSeed,
    result.firstRow ?? result.rows.get(0)
  );

  const clearSelectedRecommendation = useCallback(() => {
    cancelSelectionClear();
    setSelectedRecommendation(null);
  }, [cancelSelectionClear]);

  const handleSelectRecommendation = useCallback(
    (recommendation: Recommendation) => {
      setSelectedRecommendation(recommendation);
      scheduleSelectionClear(
        () => setSelectedRecommendation(null),
        SCORE_BREAKDOWN_AUTO_HIDE_MS
      );
    },
    [scheduleSelectionClear]
  );

  const updateSetting: UpdateSettingFn = (key, value) => {
    setSettings((current) => ({ ...current, [key]: value }));
  };

  const commitAndRun = useCallback(
    (
      nextSettings: RecommendationSettings,
      nextSeed: SimilarSeed | null = null
    ) => {
      setSimilarSeed(nextSeed);
      setSettings(nextSettings);
      replaceUrlWithSettings(nextSettings);
      void runRecommendations(nextSettings);
    },
    [runRecommendations]
  );

  const runProfileRecommendations = useCallback(
    () => commitAndRun(withoutSeed(settingsRef.current)),
    [commitAndRun]
  );

  const applyAndRunFilters = (filters: RecommendationFilters) =>
    commitAndRun(
      applyPresetFilters(filters, settings.player_id ?? user?.player_id ?? null)
    );

  const handleFindSimilar = useCallback(
    (recommendation: Recommendation) => {
      const beatmapId = String(recommendation.beatmap_id);
      const seedMods = recommendation.mods ?? "NM";
      const label = buildSeedLabelFromRecommendation(
        recommendation,
        beatmapId,
        seedMods
      );
      clearSelectedRecommendation();
      commitAndRun(
        buildSimilarSettings(
          settingsRef.current,
          user?.player_id ?? null,
          beatmapId,
          seedMods
        ),
        { beatmapId, label }
      );
    },
    [clearSelectedRecommendation, commitAndRun, user?.player_id]
  );

  const handleClearSimilar = useCallback(() => {
    clearSelectedRecommendation();
    runProfileRecommendations();
  }, [clearSelectedRecommendation, runProfileRecommendations]);

  const similarActiveMode = useMemo(
    () =>
      similarSeedLabel
        ? {
            label: `Similar: ${similarSeedLabel}`,
            title: `Showing maps similar to ${similarSeedLabel}`,
            clearLabel: "Back to my profile",
            onClear: handleClearSimilar,
          }
        : null,
    [similarSeedLabel, handleClearSimilar]
  );

  const handleSelectDefault = () => applyAndRunFilters(createDefaultFilters());

  const handleSelectPreset = (preset: FilterPreset) =>
    applyAndRunFilters(preset.filters);

  const handleCopyFilterLink = useCallback(() => {
    const query = replaceUrlWithSettings(settingsRef.current);
    const url = `${window.location.origin}${window.location.pathname}${query}`;
    copyToClipboard(url);
  }, []);

  const handleLogout = async () => {
    try {
      await logout();
    } catch (err) {
      setError(getErrorMessage(err, "Failed to log out."));
    }
  };

  const handleDirectOpen = useCallback(
    (recommendation: Recommendation) => {
      if (!directHintDismissed && hasDirectLinkTarget(recommendation)) {
        setDirectHintRecommendation(recommendation);
      }
    },
    [directHintDismissed]
  );

  const dismissDirectHint = useCallback(() => {
    setDirectHintRecommendation(null);
    setDirectHintDismissed(true);
    writeStorage(DIRECT_HINT_DISMISSED_KEY, "1");
  }, []);

  const baseListKey = `${result.id ?? ""}:${similarSeed?.beatmapId ?? ""}`;
  const activeSearchQuery = isSearchActive ? searchResult.query : "";
  const canRunFromEmptyState = !isSearchActive && !result.id;

  return (
    <AudioPreviewProvider playlist={activeRows} onFeedback={handleFeedback}>
      <div
        className="d-flex flex-column position-relative"
        style={{ height: "100dvh", overflow: "hidden" }}
      >
        <SiteHeader
          settings={settings}
          updateSetting={updateSetting}
          onRunRecommendations={runProfileRecommendations}
          onCancelRecommendations={cancelRecommendations}
          actionModals={
            <>
              <RecommendationSettingsModal
                settings={settings}
                updateSetting={updateSetting}
                onRunRecommendations={runProfileRecommendations}
                onCancelRecommendations={cancelRecommendations}
                onSavePreset={savePreset}
                onCopyFilterLink={handleCopyFilterLink}
                catalogSyncedAt={user?.catalog_synced_at}
                loading={loading}
              />
              <PlayerProfileModal profile={result.playerProfile} />
            </>
          }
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
                activeMode={similarActiveMode}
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

          <RecommendationBody
            key={baseListKey}
            recommendations={activeRows}
            totalCount={activeTotalCount}
            onVisibleRangeChange={loadRange}
            loading={loading}
            onSelectRecommendation={handleSelectRecommendation}
            onFeedback={handleFeedback}
            onDirectOpen={handleDirectOpen}
            onDismiss={handleDismiss}
            onFindSimilar={handleFindSimilar}
            onRunRecommendations={
              canRunFromEmptyState ? runProfileRecommendations : undefined
            }
            dismissingIds={dismissingIds}
            emptyMessage={
              isSearchActive
                ? `No recommendations match "${searchResult.query}".`
                : undefined
            }
            listKey={`${baseListKey}:${activeSearchQuery}`}
          />
        </Container>

        {/* At the bottom right, next to the audio player. Small screens hide
            it (see RecommendationsPage.css). */}
        {selectedRecommendation && (
          <ScoreBreakdownAlert
            recommendation={selectedRecommendation}
            similarSeedLabel={similarSeedLabel}
            onClose={clearSelectedRecommendation}
          />
        )}

        {/* Non-intrusive Undo / hint / error toasts (0px table height cost). */}
        <RecommendationToasts
          directHintRecommendation={directHintRecommendation}
          onDismissDirectHint={dismissDirectHint}
          toasts={toasts}
          onDismissToast={dismissToast}
          onUndoDismiss={handleUndoDismiss}
        />
      </div>
    </AudioPreviewProvider>
  );
}

export default RecommendationsPage;
