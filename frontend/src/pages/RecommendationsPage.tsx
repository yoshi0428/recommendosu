import { type RefObject, useCallback, useEffect, useRef, useState } from "react";
import { Alert, Button, Container, Toast, ToastContainer } from "react-bootstrap";

import { AudioPreviewProvider } from "../components/recommendations/AudioPreview";
import FilterPresetBar from "../components/recommendations/FilterPresetBar";
import RecommendationBody from "../components/recommendations/RecommendationBody";
import RecommendationSearchBar from "../components/recommendations/RecommendationSearchBar";
import SiteHeader from "../components/SiteHeader";
import { useFilterPresets } from "../hooks/useFilterPresets";
import {
  type FeedbackToast,
  useRecommendationResults,
} from "../hooks/useRecommendationResults";
import type {
  FilterPreset,
  Recommendation,
  RecommendationFilters,
  RecommendationSettings,
  UpdateNestedSettingFn,
  UpdateSettingFn,
  User,
} from "../types/recommendation";
import {
  applyPresetFilters,
  createDefaultFilters,
  parseFiltersFromSearchParams,
  parseSeedFromSearchParams,
  serializeFiltersToSearchParams,
} from "../utils/filterPresets";
import { createDefaultSettings } from "../utils/recommendation";

import "./RecommendationsPage.css";

type ScoreBreakdownKey =
  | "final_score"
  | "content_similarity"
  | "difficulty_score"
  | "mod_preference"
  | "classifier_score";

interface SimilarSeed {
  beatmapId: string;
  label: string;
}

interface UrlSeed {
  beatmapId: string;
  mods: string;
}

// The scores of a variant that the breakdown shows when the user clicks a row.
const SCORE_BREAKDOWN: ReadonlyArray<readonly [string, ScoreBreakdownKey]> = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Preference", "mod_preference"],
  ["Classifier", "classifier_score"],
];

const SIMILAR_SCORE_BREAKDOWN: ReadonlyArray<readonly [string, ScoreBreakdownKey]> = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Match", "mod_preference"],
  ["Skill Match", "classifier_score"],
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

const withoutSeed = (settings: RecommendationSettings): RecommendationSettings => {
  const next = { ...settings };
  delete next.seed_beatmap_id;
  delete next.seed_mods;
  return next;
};

const formatModSuffix = (mods?: string | null): string =>
  mods && mods !== "NM" ? ` +${mods}` : "";

const readInitialUrlState = (): {
  filters: RecommendationFilters | null;
  seed: UrlSeed | null;
  hasSharedUrl: boolean;
} => {
  if (typeof window === "undefined") {
    return { filters: null, seed: null, hasSharedUrl: false };
  }
  const filters = parseFiltersFromSearchParams(window.location.search);
  const seed = parseSeedFromSearchParams(window.location.search);
  return {
    filters,
    seed,
    hasSharedUrl: Boolean(filters ?? seed),
  };
};

const buildInitialSettings = (
  filters: RecommendationFilters | null,
  seed: UrlSeed | null,
  playerId: number | null
): RecommendationSettings => {
  const base = filters
    ? applyPresetFilters(filters, playerId)
    : {
        ...createDefaultSettings(),
        player_id: playerId,
      };
  if (!seed) {
    return base;
  }
  return {
    ...base,
    seed_beatmap_id: seed.beatmapId,
    seed_mods: seed.mods,
  };
};

const buildInitialSimilarSeed = (seed: UrlSeed | null): SimilarSeed | null => {
  if (!seed) {
    return null;
  }
  return {
    beatmapId: seed.beatmapId,
    label: `Beatmap ${seed.beatmapId}${formatModSuffix(seed.mods)}`,
  };
};

const resolveSimilarSeedLabel = (
  similarSeed: SimilarSeed | null,
  firstRow?: Recommendation
): string | null => {
  if (
    !similarSeed ||
    firstRow?.matched_source !== "SEED_MAP" ||
    !firstRow.matched_beatmap_title ||
    !similarSeed.label.startsWith("Beatmap ")
  ) {
    return similarSeed?.label ?? null;
  }
  const mods = formatModSuffix(firstRow.matched_mods);
  const diff = firstRow.matched_difficulty_name
    ? ` [${firstRow.matched_difficulty_name}]`
    : "";
  const artist = firstRow.matched_beatmap_artist
    ? `${firstRow.matched_beatmap_artist} - `
    : "";
  return `${artist}${firstRow.matched_beatmap_title}${diff}${mods}`;
};

const buildSeedLabelFromRecommendation = (
  recommendation: Recommendation,
  beatmapId: string,
  seedMods: string
): string => {
  const modSuffix = formatModSuffix(seedMods);
  if (!recommendation.title) {
    return `Beatmap ${beatmapId}${modSuffix}`;
  }
  return `${recommendation.artist} - ${recommendation.title} [${recommendation.version}]${modSuffix}`;
};

const buildSimilarSettings = (
  settings: RecommendationSettings,
  playerId: number | null,
  beatmapId: string,
  seedMods: string
): RecommendationSettings => ({
  ...createDefaultSettings(),
  player_id: settings.player_id ?? playerId,
  beatmap_status: settings.beatmap_status,
  exclude_already_played: settings.exclude_already_played ?? true,
  exclude_dismissed: settings.exclude_dismissed ?? true,
  seed_beatmap_id: beatmapId,
  seed_mods: seedMods,
});

const replaceUrlWithSettings = (next: RecommendationSettings): string => {
  const query = serializeFiltersToSearchParams(next);
  try {
    window.history.replaceState(null, "", `${window.location.pathname}${query}`);
  } catch {
    // Ignore history restrictions in sandboxed/test environments.
  }
  return query;
};

const copyToClipboard = (text: string): void => {
  if (navigator.clipboard?.writeText) {
    void navigator.clipboard.writeText(text).catch(() => {});
  }
};

const hasDirectLinkTarget = (recommendation: Recommendation): boolean =>
  Boolean(recommendation?.beatmapset_id || recommendation?.beatmap_id);

const getErrorMessage = (err: unknown, fallback: string): string =>
  err instanceof Error ? err.message : fallback;

const buildSimilarActiveMode = (
  label: string | null,
  onClear: () => void
) => {
  if (!label) {
    return null;
  }
  return {
    label: `Similar: ${label}`,
    title: `Showing maps similar to ${label}`,
    clearLabel: "Back to my profile",
    onClear,
  };
};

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

function useAutoClearSelection(
  selectedRecommendation: Recommendation | null,
  onClear: () => void
): void {
  useEffect(() => {
    if (!selectedRecommendation) {
      return;
    }

    const timer = setTimeout(onClear, 6000);
    return () => clearTimeout(timer);
  }, [selectedRecommendation, onClear]);
}

interface ScoreBreakdownAlertProps {
  recommendation: Recommendation;
  similarSeedLabel: string | null;
  onClose: () => void;
}

function ScoreBreakdownAlert({
  recommendation,
  similarSeedLabel,
  onClose,
}: Readonly<ScoreBreakdownAlertProps>) {
  const isSeedMatch = recommendation.matched_source === "SEED_MAP";
  const mapLabel = `${recommendation.artist} - ${recommendation.title} [${recommendation.version}]`;
  const heading =
    isSeedMatch && similarSeedLabel
      ? `Similarity of ${mapLabel} to ${similarSeedLabel}:`
      : `Breakdown for ${mapLabel}:`;
  const breakdownFields = isSeedMatch
    ? SIMILAR_SCORE_BREAKDOWN
    : SCORE_BREAKDOWN;

  return (
    <div className="score-breakdown shadow-lg">
      <Alert
        variant="info"
        dismissible
        onClose={onClose}
        className="mb-0 border shadow-sm text-center"
      >
        <div className="fw-bold mb-2">{heading}</div>

        <div className="d-flex flex-wrap justify-content-center gap-3 small">
          {breakdownFields.map(([label, key]) => (
            <div key={key}>
              <strong>{label}:</strong>{" "}
              {Number(recommendation[key]).toFixed(4)}
            </div>
          ))}
        </div>
      </Alert>
    </div>
  );
}

interface DirectDownloadHintToastProps {
  recommendation: Recommendation;
  onDismiss: () => void;
}

function DirectDownloadHintToast({
  recommendation,
  onDismiss,
}: Readonly<DirectDownloadHintToastProps>) {
  const hasSetId = Boolean(recommendation.beatmapset_id);
  const hasBeatmapId = Boolean(recommendation.beatmap_id);

  return (
    <Toast show onClose={onDismiss} bg="dark" className="border shadow">
      <Toast.Body className="d-flex align-items-start justify-content-between gap-2 text-white py-2 px-3 small">
        <span>
          Downloading <code>.osz</code> via osu.direct mirror. Didn&apos;t
          start?{" "}
          {hasSetId && (
            <>
              <a
                href={`https://beatconnect.io/b/${recommendation.beatmapset_id}`}
                target="_blank"
                rel="noreferrer"
                className="link-info"
              >
                Try Beatconnect
              </a>
              {hasBeatmapId ? " or " : "."}
            </>
          )}
          {hasBeatmapId && (
            <>
              <a
                href={`https://osu.ppy.sh/b/${recommendation.beatmap_id}`}
                target="_blank"
                rel="noreferrer"
                className="link-info"
              >
                open on osu.ppy.sh
              </a>
              .
            </>
          )}
        </span>
        <button
          type="button"
          className="btn-close btn-close-white btn-sm flex-shrink-0"
          aria-label="Close alert"
          onClick={onDismiss}
        />
      </Toast.Body>
    </Toast>
  );
}

interface RecommendationToastsProps {
  directHintRecommendation: Recommendation | null;
  onDismissDirectHint: () => void;
  toasts: FeedbackToast[];
  onDismissToast: (id: number) => void;
  onUndoDismiss: (toastItem: FeedbackToast) => void;
}

function RecommendationToasts({
  directHintRecommendation,
  onDismissDirectHint,
  toasts,
  onDismissToast,
  onUndoDismiss,
}: Readonly<RecommendationToastsProps>) {
  return (
    <ToastContainer
      position="bottom-end"
      className="p-3 feedback-toast-container"
    >
      {directHintRecommendation && (
        <DirectDownloadHintToast
          recommendation={directHintRecommendation}
          onDismiss={onDismissDirectHint}
        />
      )}
      {toasts.map((toastItem) => (
        <Toast
          key={toastItem.id}
          show
          onClose={() => onDismissToast(toastItem.id)}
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
                  onClick={() => onUndoDismiss(toastItem)}
                >
                  Undo
                </Button>
              )}
              <button
                type="button"
                className="btn-close btn-close-white btn-sm"
                aria-label="Close notification"
                onClick={() => onDismissToast(toastItem.id)}
              />
            </div>
          </Toast.Body>
        </Toast>
      ))}
    </ToastContainer>
  );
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
  const initialUrl = readInitialUrlState();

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
    loadDirectHintDismissed
  );
  const [directHintRecommendation, setDirectHintRecommendation] =
    useState<Recommendation | null>(null);
  const [similarSeed, setSimilarSeed] = useState<SimilarSeed | null>(() =>
    buildInitialSimilarSeed(initialUrl.seed)
  );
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
  const similarSeedLabel = resolveSimilarSeedLabel(similarSeed, result.rows[0]);

  const clearSelectedRecommendation = useCallback(() => {
    setSelectedRecommendation(null);
  }, []);

  // Hide the score breakdown automatically after 6 seconds.
  useAutoClearSelection(selectedRecommendation, clearSelectedRecommendation);

  const updateSetting: UpdateSettingFn = (key, value) => {
    setSettings((current) => ({ ...current, [key]: value }));
  };

  const updateNestedSetting: UpdateNestedSettingFn = (key, name, value) => {
    setSettings((current) => ({
      ...current,
      [key]: { ...current[key], [name]: value },
    }));
  };

  const syncUrlToSettings = useCallback((next: RecommendationSettings) => {
    replaceUrlWithSettings(next);
  }, []);

  const runProfileRecommendations = useCallback(() => {
    setSimilarSeed(null);
    const profileSettings = withoutSeed(settings);
    setSettings(profileSettings);
    syncUrlToSettings(profileSettings);
    void runRecommendations(profileSettings);
  }, [settings, syncUrlToSettings, runRecommendations]);

  const handleSubmit = runProfileRecommendations;

  const applyAndRunFilters = (filters: RecommendationFilters) => {
    setSimilarSeed(null);
    const nextSettings = applyPresetFilters(
      filters,
      settings.player_id ?? user?.player_id ?? null
    );
    setSettings(nextSettings);
    syncUrlToSettings(nextSettings);
    void runRecommendations(nextSettings);
  };

  const handleFindSimilar = useCallback(
    (recommendation: Recommendation) => {
      const beatmapId = String(recommendation.beatmap_id);
      const seedMods = recommendation.mods ?? "NM";
      const label = buildSeedLabelFromRecommendation(
        recommendation,
        beatmapId,
        seedMods
      );
      setSelectedRecommendation(null);
      setSimilarSeed({ beatmapId, label });
      const cleanBase = buildSimilarSettings(
        settings,
        user?.player_id ?? null,
        beatmapId,
        seedMods
      );
      setSettings(cleanBase);
      syncUrlToSettings(cleanBase);
      void runRecommendations(cleanBase);
    },
    [settings, user?.player_id, syncUrlToSettings, runRecommendations]
  );

  const handleClearSimilar = useCallback(() => {
    setSelectedRecommendation(null);
    runProfileRecommendations();
  }, [runProfileRecommendations]);

  const handleSelectDefault = () => applyAndRunFilters(createDefaultFilters());

  const handleSelectPreset = (preset: FilterPreset) =>
    applyAndRunFilters(preset.filters);

  const handleCopyFilterLink = useCallback(() => {
    const query = replaceUrlWithSettings(settings);
    const url = `${window.location.origin}${window.location.pathname}${query}`;
    copyToClipboard(url);
  }, [settings]);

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
    saveDirectHintDismissed();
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
          updateNestedSetting={updateNestedSetting}
          onRunRecommendations={handleSubmit}
          onCancelRecommendations={cancelRecommendations}
          onSavePreset={savePreset}
          onCopyFilterLink={handleCopyFilterLink}
          playerProfile={result.playerProfile}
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
                activeMode={buildSimilarActiveMode(
                  similarSeedLabel,
                  handleClearSimilar
                )}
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
            onSelectRecommendation={setSelectedRecommendation}
            onFeedback={handleFeedback}
            onDirectOpen={handleDirectOpen}
            onDismiss={handleDismiss}
            onFindSimilar={handleFindSimilar}
            onRunRecommendations={
              canRunFromEmptyState ? handleSubmit : undefined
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
