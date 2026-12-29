import "./RecommendationRow.css";

import {
  type KeyboardEvent,
  memo,
  type MouseEvent,
  useState,
} from "react";
import { Spinner } from "react-bootstrap";
import {
  Check2,
  Download,
  EyeSlash,
  PauseFill,
  PlayFill,
  Search,
} from "react-bootstrap-icons";

import { useTimeout } from "../../hooks/useTimerMap";
import type {
  FeedbackEventType,
  Recommendation,
} from "../../types/recommendation";
import {
  BEATMAP_STATUS_LABELS,
  formatBeatmapTitle,
  formatMatchedBeatmapTitle,
  formatModBadge,
} from "../../utils/recommendation";

const DOWNLOAD_LINK_TOOLTIP = "Download beatmap (.osz) via mirror";
const DOWNLOAD_COOLDOWN_MS = 2000;

const MOD_TEXT_CLASSES: ReadonlyArray<readonly [string, string]> = [
  ["DT", "fw-semibold text-info"],
  ["HR", "fw-semibold text-danger"],
  ["HD", "fw-semibold text-warning"],
  ["EZ", "fw-semibold text-success"],
];

const modTextClass = (modValue: string): string => {
  if (modValue === "NM") return "text-body-secondary";
  return (
    MOD_TEXT_CLASSES.find(([tag]) => modValue.includes(tag))?.[1] ??
    "fw-semibold text-body"
  );
};

const formatDuration = (totalSeconds: number | null | undefined): string => {
  if (totalSeconds == null || Number.isNaN(totalSeconds)) return "—";
  const seconds = Math.round(totalSeconds);
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  const pad = (n: number) => String(n).padStart(2, "0");
  return hours > 0
    ? `${hours}:${pad(minutes)}:${pad(seconds % 60)}`
    : `${minutes}:${pad(seconds % 60)}`;
};

const formatStat = (
  value: number | null | undefined,
  digits: number,
  suffix = ""
): string => (value != null ? `${Number(value).toFixed(digits)}${suffix}` : "—");

const formatCombo = (combo: number | null | undefined): string =>
  combo != null ? `${combo.toLocaleString()}x` : "—";

const MATCHED_SOURCE_LABELS: Record<string, string> = {
  SEED_MAP: "Seed Map",
  RECENT_PLAY: "Recent Play",
  TOP_PLAY: "Top Play",
};

function resolveMatchedPlayUrl(
  scoreId: string | number | null | undefined,
  beatmapId: string | number | null | undefined
): string | null {
  if (scoreId && beatmapId) return `/api/v1/scores/${scoreId}/redirect?beatmap_id=${beatmapId}`;
  if (scoreId) return `https://osu.ppy.sh/scores/${scoreId}`;
  if (beatmapId) return `https://osu.ppy.sh/b/${beatmapId}`;
  return null;
}

interface MatchedPlayInfo {
  url: string;
  subtitleText: string;
  tooltipText: string;
  ariaLabel: string;
}

function buildMatchedPlayInfo(
  recommendation: Recommendation
): MatchedPlayInfo | null {
  const {
    content_similarity,
    matched_beatmap_id,
    matched_score_id,
    matched_beatmap_title,
    matched_difficulty_name,
    matched_mods,
    similarity_score,
    matched_source,
  } = recommendation;

  const url = resolveMatchedPlayUrl(matched_score_id, matched_beatmap_id);
  if (!url || !matched_beatmap_title) return null;

  const rawSimilarity = similarity_score ?? content_similarity;
  const matchPercent =
    rawSimilarity != null && Number.isFinite(Number(rawSimilarity))
      ? Math.round(Number(rawSimilarity) * 100)
      : null;
  const modText = formatModBadge(matched_mods);
  const sourceLabel = MATCHED_SOURCE_LABELS[matched_source ?? ""] ?? "Top Play";
  const matchPrefix = matchPercent != null ? `${matchPercent}% match - ` : "";
  const diffSuffix = matched_difficulty_name ? ` [${matched_difficulty_name}]` : "";
  const percentSuffix = matchPercent != null ? `, ${matchPercent}% match` : "";

  return {
    url,
    subtitleText: `${matchPrefix}${matched_beatmap_title} ${modText}`,
    tooltipText: `${sourceLabel}: ${formatMatchedBeatmapTitle(recommendation)} ${modText}`,
    ariaLabel: `Matched ${sourceLabel}: ${matched_beatmap_title}${diffSuffix} (${modText}${percentSuffix})`,
  };
}

interface CoverPreviewButtonProps {
  coverUrl: string | null;
  isPlaying: boolean;
  isLoading: boolean;
  label: string;
  onToggle: (e: MouseEvent<HTMLButtonElement>) => void;
}

function CoverPreviewButton({
  coverUrl,
  isPlaying,
  isLoading,
  label,
  onToggle,
}: Readonly<CoverPreviewButtonProps>) {
  const overlayVisible = !coverUrl || isPlaying || isLoading;
  const PreviewIcon = isPlaying ? PauseFill : PlayFill;

  return (
    <button
      type="button"
      className="recommendation-cover border-0 p-0 rounded flex-shrink-0 shadow-sm position-relative overflow-hidden bg-secondary"
      aria-label={label}
      title={label}
      onClick={onToggle}
    >
      {coverUrl && (
        <img
          src={coverUrl}
          alt=""
          width="104"
          height="58"
          className="w-100 h-100 object-fit-cover"
          loading="lazy"
          decoding="async"
          onError={(e) => {
            e.currentTarget.style.display = "none";
          }}
        />
      )}

      <div
        className={`recommendation-cover-overlay position-absolute top-0 start-0 w-100 h-100 d-flex align-items-center justify-content-center${
          overlayVisible ? " is-visible" : ""
        }`}
      >
        {isLoading ? (
          <Spinner
            animation="border"
            size="sm"
            variant="light"
            role="status"
            aria-label="Loading preview"
          />
        ) : (
          <PreviewIcon
            size={24}
            className="text-white"
            style={{ filter: "drop-shadow(0 1px 2px rgba(0, 0, 0, 0.5))" }}
          />
        )}
      </div>
    </button>
  );
}

interface DownloadButtonProps {
  url: string | null;
  label: string;
  onDownload: () => void;
}

function DownloadButton({ url, label, onDownload }: Readonly<DownloadButtonProps>) {
  const [coolingDown, setCoolingDown] = useState(false);
  const { schedule: scheduleCooldownEnd } = useTimeout();

  if (!url) return null;

  const triggerDownload = (e: MouseEvent<HTMLAnchorElement>) => {
    e.stopPropagation();
    if (coolingDown) {
      e.preventDefault();
      return;
    }
    setCoolingDown(true);
    scheduleCooldownEnd(() => setCoolingDown(false), DOWNLOAD_COOLDOWN_MS);
    onDownload();
  };

  return (
    <a
      href={url}
      target="_blank"
      rel="noreferrer"
      className={`recommendation-direct-link btn btn-sm btn-outline-secondary align-items-center justify-content-center flex-shrink-0${
        coolingDown ? " is-cooling-down" : ""
      }`}
      aria-label={label}
      aria-disabled={coolingDown || undefined}
      title={
        coolingDown
          ? "Download started — please wait a moment"
          : DOWNLOAD_LINK_TOOLTIP
      }
      onClick={triggerDownload}
      onAuxClick={(e) => {
        if (e.button === 1) triggerDownload(e);
      }}
    >
      {coolingDown ? (
        <Check2 size={14} aria-hidden="true" />
      ) : (
        <Download size={13} aria-hidden="true" />
      )}
    </a>
  );
}

export interface RecommendationRowProps {
  recommendation: Recommendation;
  rowIndex: number;
  isPlaying: boolean;
  isLoading: boolean;
  onTogglePreview: (recommendation: Recommendation) => Promise<void>;
  onSelectRecommendation?: (recommendation: Recommendation) => void;
  onFeedback?: (
    eventType: FeedbackEventType,
    recommendation: Recommendation
  ) => void;
  onDirectOpen?: (recommendation: Recommendation) => void;
  onDismiss?: (recommendation: Recommendation) => void;
  onFindSimilar?: (recommendation: Recommendation) => void;
  isDismissing?: boolean;
}

/**
 * Memoized virtualized table row displaying a beatmap cover with audio preview toggle,
 * link to osu!, matched-play attribution, and responsive beatmap statistics.
 */
const RecommendationRow = memo(function RecommendationRow({
  recommendation,
  rowIndex,
  isPlaying,
  isLoading,
  onTogglePreview,
  onSelectRecommendation,
  onFeedback,
  onDirectOpen,
  onDismiss,
  onFindSimilar,
  isDismissing = false,
}: Readonly<RecommendationRowProps>) {
  const {
    beatmap_id,
    beatmapset_id,
    title,
    mods,
    status,
    star_rating,
    bpm,
    circle_size,
    ar,
    od,
    length_seconds,
    max_combo,
    pp,
  } = recommendation;

  const beatmapUrl = beatmap_id ? `https://osu.ppy.sh/b/${beatmap_id}` : "#";
  const downloadUrl = beatmapset_id
    ? `https://osu.direct/api/d/${beatmapset_id}`
    : null;
  const coverUrl = beatmap_id
    ? `https://assets.ppy.sh/beatmaps/${beatmapset_id}/covers/list.jpg`
    : null;

  const targetLabel = title || `beatmap ${beatmap_id}`;
  const previewButtonLabel = `${isPlaying ? "Pause" : "Play"} ${targetLabel} preview`;
  const matchedPlay = buildMatchedPlayInfo(recommendation);
  const modLabel = mods || "NM";

  const handleRowSelect = () => {
    onFeedback?.("details", recommendation);
    onSelectRecommendation?.(recommendation);
  };

  const handleRowKeyDown = (e: KeyboardEvent<HTMLTableRowElement>) => {
    if (e.target !== e.currentTarget) return;
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      handleRowSelect();
    }
  };

  const statusLabel = status
    ? BEATMAP_STATUS_LABELS[status as keyof typeof BEATMAP_STATUS_LABELS] ?? status
    : null;

  return (
    <tr
      data-index={rowIndex}
      className={`recommendation-row${isDismissing ? " is-dismissing" : ""}${
        isPlaying ? " table-active is-playing" : ""
      }`}
      tabIndex={0}
      onClick={handleRowSelect}
      onKeyDown={handleRowKeyDown}
      title="Click to view score breakdown"
    >
      <td className="recommendation-main-cell text-start">
        <div className="recommendation-row-content d-flex align-items-center gap-2 gap-md-3 text-start">
          <div className="recommendation-media d-flex align-items-stretch gap-1 flex-shrink-0">
            <CoverPreviewButton
              coverUrl={coverUrl}
              isPlaying={isPlaying}
              isLoading={isLoading}
              label={previewButtonLabel}
              onToggle={(e) => {
                e.stopPropagation();
                void onTogglePreview(recommendation);
              }}
            />

            <DownloadButton
              url={downloadUrl}
              label={`Download ${targetLabel} (.osz)`}
              onDownload={() => {
                onFeedback?.("open", recommendation);
                onDirectOpen?.(recommendation);
              }}
            />
          </div>

          <div className="text-break flex-grow-1" style={{ minWidth: 0 }}>
            <a
              href={beatmapUrl}
              target="_blank"
              rel="noreferrer"
              title={
                statusLabel
                  ? `Open beatmap on osu.ppy.sh (${statusLabel})`
                  : "Open beatmap on osu.ppy.sh"
              }
              className="text-body d-block link-underline link-underline-opacity-0 link-underline-opacity-100-hover"
              onClick={(e) => {
                e.stopPropagation();
                onFeedback?.("open", recommendation);
              }}
              onAuxClick={(e) => {
                if (e.button === 1) onFeedback?.("open", recommendation);
              }}
            >
              <strong
                className={`recommendation-title text-break${
                  status ? ` beatmap-status-${status}` : ""
                }`}
              >
                {formatBeatmapTitle(recommendation, true)}
              </strong>
            </a>

            {matchedPlay && (
              <div className="recommendation-attribution-wrap">
                <a
                  href={matchedPlay.url}
                  target="_blank"
                  rel="noreferrer"
                  title={matchedPlay.tooltipText}
                  aria-label={matchedPlay.ariaLabel}
                  className="recommendation-attribution-subtitle small text-body-secondary link-underline link-underline-opacity-0 link-underline-opacity-100-hover d-inline-block text-truncate"
                  onClick={(e) => e.stopPropagation()}
                >
                  {matchedPlay.subtitleText}
                </a>
              </div>
            )}

            <div className="recommendation-mobile-stats tabular-nums small text-body-secondary">
              <span className="fw-semibold text-body">
                {formatStat(pp, 0, "pp")}
              </span>
              <span>{modLabel}</span>
              <span>{formatStat(star_rating, 2, "★")}</span>
              <span>{formatStat(bpm, 0, " BPM")}</span>
              <span>
                CS {formatStat(circle_size, 1)}
                {" · "}AR {formatStat(ar, 1)}
                {" · "}OD {formatStat(od, 1)}
              </span>
              <span>{formatDuration(length_seconds)}</span>
              <span>{formatCombo(max_combo)}</span>
            </div>
          </div>

          {(onFindSimilar || onDismiss) && (
            <div className="recommendation-actions d-inline-flex align-items-center gap-1 flex-shrink-0 ms-auto">
              {onFindSimilar && (
                <button
                  type="button"
                  className="recommendation-action-btn btn btn-sm btn-outline-secondary d-inline-flex align-items-center justify-content-center"
                  aria-label={`Find maps similar to ${targetLabel}`}
                  title="Find similar maps"
                  onClick={(e) => {
                    e.stopPropagation();
                    onFindSimilar(recommendation);
                  }}
                >
                  <Search size={13} aria-hidden="true" />
                </button>
              )}
              {onDismiss && (
                <button
                  type="button"
                  className="recommendation-action-btn btn btn-sm btn-outline-secondary d-inline-flex align-items-center justify-content-center"
                  aria-label={`Not interested in ${targetLabel}`}
                  title="Not interested — hide from list"
                  disabled={isDismissing}
                  onClick={(e) => {
                    e.stopPropagation();
                    onDismiss(recommendation);
                  }}
                >
                  <EyeSlash size={14} aria-hidden="true" />
                </button>
              )}
            </div>
          )}
        </div>
      </td>

      <td className="text-center recommendation-stat tabular-nums">{formatStat(pp, 0)}</td>
      <td className="text-center recommendation-stat tabular-nums">
        <span className={modTextClass(modLabel)}>{modLabel}</span>
      </td>
      <td className="text-center recommendation-stat tabular-nums">{formatStat(star_rating, 2)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatStat(bpm, 0)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatStat(circle_size, 1)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatStat(ar, 1)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatStat(od, 1)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatDuration(length_seconds)}</td>
      <td className="text-center recommendation-stat tabular-nums">{formatCombo(max_combo)}</td>
    </tr>
  );
});

export default RecommendationRow;
