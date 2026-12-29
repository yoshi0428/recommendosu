import { Alert, Button, Toast, ToastContainer } from "react-bootstrap";

import type { FeedbackToast } from "../../hooks/useRecommendationResults";
import type { Recommendation } from "../../types/recommendation";
import { formatBeatmapTitle } from "../../utils/recommendation";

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

const SIMILAR_SCORE_BREAKDOWN: ReadonlyArray<readonly [string, ScoreBreakdownKey]> = [
  ["Final", "final_score"],
  ["Content", "content_similarity"],
  ["Difficulty", "difficulty_score"],
  ["Mod Match", "mod_preference"],
  ["Skill Match", "classifier_score"],
];

export interface ScoreBreakdownAlertProps {
  recommendation: Recommendation;
  similarSeedLabel: string | null;
  onClose: () => void;
}

/**
 * Floating score breakdown alert shown when clicking a recommendation row.
 */
export function ScoreBreakdownAlert({
  recommendation,
  similarSeedLabel,
  onClose,
}: Readonly<ScoreBreakdownAlertProps>) {
  const isSeedMatch = recommendation.matched_source === "SEED_MAP";
  const mapLabel = formatBeatmapTitle(recommendation, true);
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

export interface RecommendationToastsProps {
  directHintRecommendation: Recommendation | null;
  onDismissDirectHint: () => void;
  toasts: FeedbackToast[];
  onDismissToast: (id: number) => void;
  onUndoDismiss: (toastItem: FeedbackToast) => void;
}

/**
 * Floating bottom-end toast container for download mirror hints, undo prompts, and error notices.
 */
export function RecommendationToasts({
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
