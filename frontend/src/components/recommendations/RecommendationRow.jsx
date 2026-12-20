import "./RecommendationRow.css";

import { useEffect, useRef, useState } from "react";
import { Spinner } from "react-bootstrap";
import {
  Check2,
  Download,
  EyeSlash,
  PauseFill,
  PlayFill,
} from "react-bootstrap-icons";

import { previewKeyOf, useAudioPreview } from "./AudioPreview";

const DOWNLOAD_LINK_TOOLTIP = "Download beatmap (.osz) via mirror";
const DOWNLOAD_COOLDOWN_MS = 2000;

const formatDuration = (totalSeconds) => {
  if (totalSeconds == null || Number.isNaN(totalSeconds)) return "—";
  const seconds = Math.round(totalSeconds);
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  const remainingSeconds = seconds % 60;

  const pad = (num) => String(num).padStart(2, "0");

  if (hours > 0) {
    return `${hours}:${pad(minutes)}:${pad(remainingSeconds)}`;
  }
  return `${minutes}:${pad(remainingSeconds)}`;
};

const formatStat = (value, digits, suffix = "") =>
  value != null ? `${Number(value).toFixed(digits)}${suffix}` : "—";

const formatCombo = (combo) => (combo != null ? `${combo.toLocaleString()}x` : "—");

/**
 * Single virtualized table row displaying a beatmap cover with audio preview toggle,
 * link to osu!, and responsive beatmap statistics.
 *
 * @param {object} props
 * @param {object} props.recommendation - Beatmap variant recommendation data.
 * @param {(recommendation: object) => void} [props.onSelectRecommendation] - Called when the row is clicked to open the score breakdown.
 * @param {(eventType: string, recommendation: object) => void} [props.onFeedback] - Logs `"details"` or `"open"` interaction events.
 * @param {(recommendation: object) => void} [props.onDirectOpen] - Called when the user clicks the beatmap `.osz` download button.
 * @param {(recommendation: object) => void} [props.onDismiss] - Optimistically dismisses this variant from the visible list.
 * @param {boolean} [props.isDismissing=false] - Whether this row is playing its 180ms dismiss fade-out transition.
 * @param {{ index: number }} props.virtualRow - Virtualizer item metadata for row measurement.
 * @param {{ measureElement: (node: HTMLElement | null) => void }} props.rowVirtualizer - TanStack Virtual instance measuring dynamic row heights.
 * @returns {import("react").JSX.Element} Table row element.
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
}) {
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

  const {
    activeKey,
    loadingKey,
    isPlaying: previewPlaying,
    togglePreview,
  } = useAudioPreview();
  const previewKey = previewKeyOf(recommendation);
  const isPlaying = activeKey === previewKey && previewPlaying;
  const isLoading = loadingKey === previewKey;

  const beatmapUrl = beatmap_id ? `https://osu.ppy.sh/b/${beatmap_id}` : "#";
  const downloadUrl = beatmapset_id
    ? `https://osu.direct/api/d/${beatmapset_id}`
    : null;

  const coverUrl = beatmap_id
    ? `https://assets.ppy.sh/beatmaps/${beatmapset_id}/covers/list.jpg`
    : null;

  // Keep the play/pause overlay visible when there is no cover, or while loading/playing.
  const overlayVisible = !coverUrl || isPlaying || isLoading;
  const PreviewIcon = isPlaying ? PauseFill : PlayFill;
  const previewTargetLabel = title || `beatmap ${beatmap_id}`;
  const previewButtonLabel = isPlaying
    ? `Pause ${previewTargetLabel} preview`
    : `Play ${previewTargetLabel} preview`;
  const downloadButtonLabel = `Download ${previewTargetLabel} (.osz)`;
  const dismissButtonLabel = `Not interested in ${previewTargetLabel}`;

  const resolvedSimilarity = similarity_score ?? content_similarity;
  const matchPercent =
    resolvedSimilarity != null && Number.isFinite(Number(resolvedSimilarity))
      ? Math.round(Number(resolvedSimilarity) * 100)
      : null;
  const hasMatchedPlay = Boolean(
    (matched_score_id || matched_beatmap_id) && matched_beatmap_title
  );
  const matchedPlayUrl = matched_score_id
    ? `https://osu.ppy.sh/scores/${matched_score_id}`
    : matched_beatmap_id
      ? `https://osu.ppy.sh/b/${matched_beatmap_id}`
      : null;
  const matchedModText =
    matched_mods && matched_mods !== "NM" ? `+${matched_mods}` : "NM";
  const matchedSourceLabel =
    matched_source === "RECENT_PLAY" ? "Recent Play" : "Top Play";
  const matchedSubtitleText = `${
    matchPercent != null ? `${matchPercent}% match - ` : ""
  }${matched_beatmap_title} ${matchedModText}`;
  const matchedFullTitle = matched_beatmap_artist
    ? `${matched_beatmap_artist} - ${matched_beatmap_title}`
    : matched_beatmap_title;
  const matchedTooltipText = `${matchedSourceLabel}: ${matchedFullTitle}${
    matched_difficulty_name ? ` [${matched_difficulty_name}]` : ""
  } ${matchedModText}`;

  const [downloadCoolingDown, setDownloadCoolingDown] = useState(false);
  const cooldownTimerRef = useRef(null);

  useEffect(() => {
    return () => {
      clearTimeout(cooldownTimerRef.current);
    };
  }, []);

  const triggerDownload = (e) => {
    e.stopPropagation();
    if (downloadCoolingDown) {
      e.preventDefault();
      return;
    }

    setDownloadCoolingDown(true);
    cooldownTimerRef.current = setTimeout(() => {
      setDownloadCoolingDown(false);
      cooldownTimerRef.current = null;
    }, DOWNLOAD_COOLDOWN_MS);

    onFeedback?.("open", recommendation);
    onDirectOpen?.(recommendation);
  };

  const handleRowSelect = () => {
    onFeedback?.("details", recommendation);
    onSelectRecommendation?.(recommendation);
  };

  const handleRowKeyDown = (e) => {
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
      <td className="text-start" style={{ width: "40%" }}>
        <div className="d-flex align-items-center gap-2 gap-md-3 text-start">
          <div className="d-flex align-items-stretch gap-1 flex-shrink-0">
            <button
              type="button"
              className="recommendation-cover border-0 p-0 rounded flex-shrink-0 shadow-sm position-relative overflow-hidden bg-secondary"
              style={{ cursor: "pointer" }}
              aria-label={previewButtonLabel}
              title={previewButtonLabel}
              onClick={(e) => {
                e.stopPropagation();
                void togglePreview(recommendation);
              }}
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

            {downloadUrl && (
              <a
                href={downloadUrl}
                target="_blank"
                rel="noreferrer"
                className={`recommendation-direct-link btn btn-sm btn-outline-secondary d-inline-flex align-items-center justify-content-center flex-shrink-0${
                  downloadCoolingDown ? " is-cooling-down" : ""
                }`}
                aria-label={downloadButtonLabel}
                aria-disabled={downloadCoolingDown || undefined}
                title={
                  downloadCoolingDown
                    ? "Download started — please wait a moment"
                    : DOWNLOAD_LINK_TOOLTIP
                }
                onClick={triggerDownload}
                onAuxClick={(e) => {
                  if (e.button === 1) triggerDownload(e);
                }}
              >
                {downloadCoolingDown ? (
                  <Check2 size={14} aria-hidden="true" />
                ) : (
                  <Download size={13} aria-hidden="true" />
                )}
              </a>
            )}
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

            {hasMatchedPlay && (
              <div className="recommendation-attribution-wrap mt-1">
                <a
                  href={matchedPlayUrl}
                  target="_blank"
                  rel="noreferrer"
                  title={matchedTooltipText}
                  aria-label={`Matched ${matchedSourceLabel}: ${matched_beatmap_title}${
                    matched_difficulty_name
                      ? ` [${matched_difficulty_name}]`
                      : ""
                  } (${matchedModText}${
                    matchPercent != null ? `, ${matchPercent}% match` : ""
                  })`}
                  className="recommendation-attribution-subtitle small text-body-secondary link-underline link-underline-opacity-0 link-underline-opacity-100-hover d-inline-block text-truncate"
                  onClick={(e) => e.stopPropagation()}
                >
                  {matchedSubtitleText}
                </a>
              </div>
            )}

            {/* On phones, the stat columns are hidden, so the stats show under the title. */}
            <div className="recommendation-mobile-stats small text-body-secondary">
              <span className="fw-semibold text-body">{formatStat(pp, 0, "pp")}</span>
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
              aria-label={dismissButtonLabel}
              title="Not interested, hide from list"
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
