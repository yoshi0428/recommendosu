import "./RecommendationRow.css";

import { Spinner } from "react-bootstrap";
import { PauseFill, PlayFill } from "react-bootstrap-icons";

import { previewKeyOf, useAudioPreview } from "./AudioPreview";

const formatDuration = (totalSeconds) => {
  if (totalSeconds == null || isNaN(totalSeconds)) return "—";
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
 * @param {{ index: number }} props.virtualRow - Virtualizer item metadata for row measurement.
 * @param {{ measureElement: (node: HTMLElement | null) => void }} props.rowVirtualizer - TanStack Virtual instance measuring dynamic row heights.
 * @returns {import("react").JSX.Element} Table row element.
 */
function RecommendationRow({
  recommendation,
  onSelectRecommendation,
  onFeedback,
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

  const coverUrl = beatmap_id
    ? `https://assets.ppy.sh/beatmaps/${beatmapset_id}/covers/list.jpg`
    : null;

  // Keep the play/pause overlay visible when there is no cover, or while loading/playing.
  const overlayVisible = !coverUrl || isPlaying || isLoading;
  const PreviewIcon = isPlaying ? PauseFill : PlayFill;

  return (
    <tr
      data-index={virtualRow.index}
      // A wrapper function, because the react-hooks/refs lint rule rejects
      // a direct ref={rowVirtualizer.measureElement} here.
      ref={(node) => {
        rowVirtualizer.measureElement(node);
      }}
      onClick={() => {
        onFeedback?.("details", recommendation);
        onSelectRecommendation?.(recommendation);
      }}
      style={{ cursor: "pointer" }}
      title="Click to view score breakdown"
    >
      <td className="text-start" style={{ width: "40%" }}>
        <div className="d-flex align-items-center gap-2 gap-md-3 text-start">
          <div
            className="recommendation-cover rounded flex-shrink-0 shadow-sm position-relative overflow-hidden bg-secondary"
            style={{ cursor: "pointer" }}
            onClick={(e) => {
              e.stopPropagation();
              togglePreview(recommendation);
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
          </div>

          <div className="text-break" style={{ minWidth: 0 }}>
            <a
              href={beatmapUrl}
              target="_blank"
              rel="noreferrer"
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
        </div>
      </td>

      {/* The stat columns. Phones hide them (see RecommendationRow.css). */}
      {[
        formatStat(pp, 0),
        mods || "NM",
        formatStat(star_rating, 2),
        formatStat(bpm, 0),
        formatStat(circle_size, 1),
        formatStat(ar, 1),
        formatStat(od, 1),
        formatDuration(length_seconds),
        formatCombo(max_combo),
      ].map((stat, index) => (
        <td key={index} className="text-center recommendation-stat">
          {stat}
        </td>
      ))}
    </tr>
  );
}

export default RecommendationRow;
