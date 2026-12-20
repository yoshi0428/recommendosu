import "./RecommendationRow.css";

import {
  type KeyboardEvent,
  type MouseEvent,
  useEffect,
  useRef,
  useState,
} from "react";
import { Spinner } from "react-bootstrap";
import {
  Check2,
  Download,
  EyeSlash,
  PauseFill,
  PlayFill,
} from "react-bootstrap-icons";

import type {
  FeedbackEventType,
  Recommendation,
} from "../../types/recommendation";
import { previewKeyOf, useAudioPreview } from "./AudioPreview";

const DOWNLOAD_LINK_TOOLTIP = "Download beatmap (.osz) via mirror";
const DOWNLOAD_COOLDOWN_MS = 2000;

const formatDuration = (totalSeconds: number | null | undefined): string => {
  if (totalSeconds == null || Number.isNaN(totalSeconds)) return "—";
  const seconds = Math.round(totalSeconds);
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  const remainingSeconds = seconds % 60;

  const pad = (num: number) => String(num).padStart(2, "0");

  if (hours > 0) {
    return `${hours}:${pad(minutes)}:${pad(remainingSeconds)}`;
  }
  return `${minutes}:${pad(remainingSeconds)}`;
};

const formatStat = (
  value: number | null | undefined,
  digits: number,
  suffix = ""
): string => (value != null ? `${Number(value).toFixed(digits)}${suffix}` : "—");

const formatCombo = (combo: number | null | undefined): string =>
  combo != null ? `${combo.toLocaleString()}x` : "—";

function resolveMatchedPlayUrl(
  scoreId: string | number | null | undefined,
  beatmapId: number | null | undefined
): string | null {
  if (scoreId && beatmapId) {
    return `/api/v1/scores/${scoreId}/redirect?beatmap_id=${beatmapId}`;
  }
  if (scoreId) {
    return `https://osu.ppy.sh/scores/${scoreId}`;
  }
  if (beatmapId) {
    return `https://osu.ppy.sh/b/${beatmapId}`;
  }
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
    matched_beatmap_artist,
    matched_difficulty_name,
    matched_mods,
    similarity_score,
    matched_source,
  } = recommendation;

  const url = resolveMatchedPlayUrl(matched_score_id, matched_beatmap_id);
  if (!url || !matched_beatmap_title) {
    return null;
  }

  const rawSimilarity = similarity_score ?? content_similarity;
  const matchPercent =
    rawSimilarity != null && Number.isFinite(Number(rawSimilarity))
      ? Math.round(Number(rawSimilarity) * 100)
      : null;
  const modText =
    matched_mods && matched_mods !== "NM" ? `+${matched_mods}` : "NM";
  const sourceLabel =
    matched_source === "RECENT_PLAY" ? "Recent Play" : "Top Play";
  const matchPrefix = matchPercent != null ? `${matchPercent}% match - ` : "";
  const fullTitle = matched_beatmap_artist
    ? `${matched_beatmap_artist} - ${matched_beatmap_title}`
    : matched_beatmap_title;
  const diffSuffix = matched_difficulty_name
    ? ` [${matched_difficulty_name}]`
    : "";
  const percentSuffix = matchPercent != null ? `, ${matchPercent}% match` : "";

  return {
    url,
    subtitleText: `${matchPrefix}${matched_beatmap_title} ${modText}`,
    tooltipText: `${sourceLabel}: ${fullTitle}${diffSuffix} ${modText}`,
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
}: CoverPreviewButtonProps) {
  const overlayVisible = !coverUrl || isPlaying || isLoading;
  const PreviewIcon = isPlaying ? PauseFill : PlayFill;

  return (
    <button
      type="button"
      className="recommendation-cover border-0 p-0 rounded flex-shrink-0 shadow-sm position-relative overflow-hidden bg-secondary"
      style={{ cursor: "pointer" }}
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

function DownloadButton({ url, label, onDownload }: DownloadButtonProps) {
  const [coolingDown, setCoolingDown] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        clearTimeout(timerRef.current);
      }
    };
  }, []);

  if (!url) {
    return null;
  }

  const triggerDownload = (e: MouseEvent<HTMLAnchorElement>) => {
    e.stopPropagation();
    if (coolingDown) {
      e.preventDefault();
      return;
    }

    setCoolingDown(true);
    timerRef.current = setTimeout(() => {
      setCoolingDown(false);
      timerRef.current = null;
    }, DOWNLOAD_COOLDOWN_MS);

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
  onSelectRecommendation?: (recommendation: Recommendation) => void;
  onFeedback?: (
    eventType: FeedbackEventType,
    recommendation: Recommendation
  ) => void;
  onDirectOpen?: (recommendation: Recommendation) => void;
  onDismiss?: (recommendation: Recommendation) => void;
  isDismissing?: boolean;
  virtualRow: { index: number };
  rowVirtualizer: { measureElement: (node: HTMLElement | null) => void };
}

/**
 * Single virtualized table row displaying a beatmap cover with audio preview toggle,
 * link to osu!, matched-play attribution, and responsive beatmap statistics.
 */
function RecommendationRow({
  recommendation,
  onSelectRecommendation,
  onFeedback,
  onDirectOpen,
  onDismiss,
  isDismissing = false,
  virtualRow,
  rowVirtualizer,
}: RecommendationRowProps) {
  const {
    beatmap_id,
    beatmapset_id,
    artist,
    title,
    version,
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

  const {
    activeKey,
    loadingKey,
    isPlaying: previewPlaying,
    togglePreview,
  } = useAudioPreview();
  const previewKey = previewKeyOf(recommendation);
  const isPlaying =
    previewKey !== undefined && activeKey === previewKey && previewPlaying;
  const isLoading = previewKey !== undefined && loadingKey === previewKey;

  const beatmapUrl = beatmap_id ? `https://osu.ppy.sh/b/${beatmap_id}` : "#";
  const downloadUrl = beatmapset_id
    ? `https://osu.direct/api/d/${beatmapset_id}`
    : null;
  const coverUrl = beatmap_id
    ? `https://assets.ppy.sh/beatmaps/${beatmapset_id}/covers/list.jpg`
    : null;

  const targetLabel = title || `beatmap ${beatmap_id}`;
  const previewButtonLabel = isPlaying
    ? `Pause ${targetLabel} preview`
    : `Play ${targetLabel} preview`;
  const matchedPlay = buildMatchedPlayInfo(recommendation);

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

  return (
    <tr
      data-index={virtualRow.index}
      className={`recommendation-row${isDismissing ? " is-dismissing" : ""}`}
      // A wrapper function, because the react-hooks/refs lint rule rejects
      // a direct ref={rowVirtualizer.measureElement} here.
      ref={(node) => {
        rowVirtualizer.measureElement(node);
      }}
      tabIndex={0}
      onClick={handleRowSelect}
      onKeyDown={handleRowKeyDown}
      style={{ cursor: "pointer" }}
      title="Click to view score breakdown"
    >
      <td className="recommendation-main-cell text-start">
        <div className="recommendation-row-content d-flex align-items-center gap-2 gap-md-3 text-start">
          <div className="d-flex align-items-stretch gap-1 flex-shrink-0">
            <CoverPreviewButton
              coverUrl={coverUrl}
              isPlaying={isPlaying}
              isLoading={isLoading}
              label={previewButtonLabel}
              onToggle={(e) => {
                e.stopPropagation();
                void togglePreview(recommendation);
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
              title="Open beatmap on osu.ppy.sh"
              className="text-body d-block link-underline link-underline-opacity-0 link-underline-opacity-100-hover"
              onClick={(e) => {
                e.stopPropagation();
                onFeedback?.("open", recommendation);
              }}
              // A middle click opens the link, but it does not cause a click event.
              onAuxClick={(e) => {
                if (e.button === 1) onFeedback?.("open", recommendation);
              }}
            >
              <strong
                className={`text-break d-block${
                  status ? ` beatmap-status-${status}` : ""
                }`}
              >
                {title
                  ? `${artist} - ${title} [${version}]`
                  : `Beatmap ${beatmap_id}`}
              </strong>
            </a>

            {matchedPlay && (
              <div className="recommendation-attribution-wrap mt-1">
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

            {/* On phones, the stat columns are hidden, so the stats show under the title. */}
            <div className="recommendation-mobile-stats small text-body-secondary">
              <span className="fw-semibold text-body">
                {formatStat(pp, 0, "pp")}
              </span>
              <span>{mods || "NM"}</span>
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

          {onDismiss && (
            <button
              type="button"
              className="recommendation-action-btn btn btn-sm btn-outline-secondary d-inline-flex align-items-center justify-content-center flex-shrink-0 ms-auto"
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
      </td>

      {/* The stat columns. Phones hide them (see RecommendationRow.css). */}
      {[
        { key: "pp", value: formatStat(pp, 0) },
        { key: "mods", value: mods || "NM" },
        { key: "star_rating", value: formatStat(star_rating, 2) },
        { key: "bpm", value: formatStat(bpm, 0) },
        { key: "cs", value: formatStat(circle_size, 1) },
        { key: "ar", value: formatStat(ar, 1) },
        { key: "od", value: formatStat(od, 1) },
        { key: "length", value: formatDuration(length_seconds) },
        { key: "combo", value: formatCombo(max_combo) },
      ].map(({ key, value }) => (
        <td key={key} className="text-center recommendation-stat">
          {value}
        </td>
      ))}
    </tr>
  );
}

export default RecommendationRow;
