import {
  type ButtonHTMLAttributes,
  type CSSProperties,
  createContext,
  type ReactNode,
  useCallback,
  useContext,
  useMemo,
  useRef,
  useState,
} from "react";

import {
  ArrowRepeat,
  PauseFill,
  PlayFill,
  SkipEndFill,
  SkipStartFill,
  VolumeMuteFill,
  VolumeUpFill,
  X,
} from "react-bootstrap-icons";

import type {
  FeedbackEventType,
  Recommendation,
  VariantKey,
} from "../../types/recommendation";
import "./AudioPreview.css";

export interface AudioPreviewContextValue {
  activeKey: VariantKey | null;
  loadingKey: VariantKey | null;
  isPlaying: boolean;
  playerOpen: boolean;
  togglePreview: (row: Recommendation) => Promise<void>;
}

const AudioPreviewContext = createContext<AudioPreviewContextValue | null>(null);

// The clips of about 10 seconds from osu!. They start at the preview point of the map.
const previewUrl = (beatmapsetId: number) =>
  `https://b.ppy.sh/preview/${beatmapsetId}.mp3`;

const VOLUME_STORAGE_KEY = "audioPreviewVolume";
const DEFAULT_VOLUME = 0.01;
// The maximum of the volume slider. The previews are loud.
const MAX_VOLUME = 0.1;

const formatAudioTime = (seconds: number): string => {
  if (!Number.isFinite(seconds) || seconds < 0) return "0:00";

  const totalSeconds = Math.floor(seconds);
  const minutes = Math.floor(totalSeconds / 60);
  const remainingSeconds = String(totalSeconds % 60).padStart(2, "0");

  return `${minutes}:${remainingSeconds}`;
};

const loadVolume = (): number => {
  try {
    const stored = Number(localStorage.getItem(VOLUME_STORAGE_KEY));
    if (stored > 0 && stored <= MAX_VOLUME) return stored;
  } catch {
    // Storage can be unavailable (private mode, or blocked site data).
  }
  return DEFAULT_VOLUME;
};

const saveVolume = (volume: number): void => {
  try {
    localStorage.setItem(VOLUME_STORAGE_KEY, String(volume));
  } catch {
    // Do not tell the user. The only effect is that the volume is not saved.
  }
};

/**
 * Returns the unique preview key for a recommendation row.
 * Uses `variant_id` before `beatmap_id` so only the clicked mod variant row displays as active.
 */
export const previewKeyOf = (
  recommendation: Pick<Recommendation, "variant_id" | "beatmap_id">
): VariantKey | undefined =>
  recommendation.variant_id ?? recommendation.beatmap_id;

const playOrPause = (audio: HTMLAudioElement): void => {
  if (audio.paused) {
    audio.play().catch(() => {});
  } else {
    audio.pause();
  }
};

// Calling load() after removing src forces the browser to abort any in-flight
// preview download and release the buffered media resource.
const unloadAudio = (audio: HTMLAudioElement): void => {
  audio.removeAttribute("src");
  audio.load();
};

// Find the nearest row before (step -1) or after (step 1) the playing row that
// has a different preview. Variants of one mapset share a preview, so skip them
// and any unloaded holes in the sparse playlist.
const neighbour = (
  playlist: Array<Recommendation | undefined> | null,
  activeKey: VariantKey | null,
  step: -1 | 1
): Recommendation | null => {
  if (!playlist || activeKey === null) return null;

  const index = playlist.findIndex(
    (row) => row !== undefined && previewKeyOf(row) === activeKey
  );
  if (index === -1) return null;

  const currentSet = playlist[index]?.beatmapset_id;
  for (let i = index + step; i >= 0 && i < playlist.length; i += step) {
    const row = playlist[i];
    if (row?.beatmapset_id && row.beatmapset_id !== currentSet) {
      return row;
    }
  }
  return null;
};

// The player is always in one of these phases:
//   closed:  no preview is loaded, and the bar is hidden.
//   loading: the audio element loads the preview of `key`. The bar stays
//            visible only if it was visible before (`barVisible`).
//   open:    the preview of `key` is loaded, and the bar is visible.
// Each loading object is new, so a slow load can compare its own object with
// the current phase to know if the user moved on.
type PreviewPhase =
  | { phase: "closed"; key: null; barVisible: false }
  | { phase: "loading"; key: VariantKey; barVisible: boolean }
  | { phase: "open"; key: VariantKey; barVisible: true };

const CLOSED: PreviewPhase = { phase: "closed", key: null, barVisible: false };
const loadingPhase = (key: VariantKey, barVisible: boolean): PreviewPhase => ({
  phase: "loading",
  key,
  barVisible,
});
const openPhase = (key: VariantKey): PreviewPhase => ({
  phase: "open",
  key,
  barVisible: true,
});

interface IconButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  label: string;
  active?: boolean;
  children: ReactNode;
}

function IconButton({
  label,
  active = false,
  className = "",
  children,
  ...props
}: Readonly<IconButtonProps>) {
  const buttonClassName = [
    "audio-preview-icon-button btn",
    active && "active",
    className,
  ]
    .filter(Boolean)
    .join(" ");

  return (
    <button
      type="button"
      className={buttonClassName}
      aria-label={label}
      {...props}
    >
      {children}
    </button>
  );
}

export interface AudioPreviewProviderProps {
  children: ReactNode;
  playlist?: Array<Recommendation | undefined> | null;
  onFeedback?: (eventType: FeedbackEventType, recommendation: Recommendation) => void;
}

/**
 * Provides single-track audio preview playback and renders the floating player bar.
 * Mounted above the virtualized table so playback persists when the active row scrolls
 * out of view and unmounts.
 */
export function AudioPreviewProvider({
  children,
  playlist = null,
  onFeedback,
}: Readonly<AudioPreviewProviderProps>) {
  // Mirror phase state in a ref so async play() handlers can detect stale loads.
  const [preview, setPreview] = useState<PreviewPhase>(CLOSED);
  const previewRef = useRef<PreviewPhase>(CLOSED);
  const [isPlaying, setIsPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [volume, setVolume] = useState(loadVolume);
  const [muted, setMuted] = useState(false);
  const [repeat, setRepeat] = useState(false);

  const audioRef = useRef<HTMLAudioElement | null>(null);
  // Mirror volume in a ref so togglePreview reads the latest level without
  // depending on volume state (keeping the memoized context value stable while dragging the slider).
  const volumeRef = useRef(volume);

  const updatePreview = useCallback((next: PreviewPhase) => {
    previewRef.current = next;
    setPreview(next);
  }, []);

  const closePreview = useCallback(() => {
    const audio = audioRef.current;
    if (audio) {
      audio.pause();
      unloadAudio(audio);
    }

    updatePreview(CLOSED);
    setIsPlaying(false);
    setCurrentTime(0);
    setDuration(0);
  }, [updatePreview]);

  // Play or pause the preview of the given row. If another preview (or no
  // preview) is loaded, load this one first.
  const togglePreview = useCallback(
    async (row: Recommendation) => {
      const key = previewKeyOf(row);
      const beatmapsetId = row.beatmapset_id;
      const audio = audioRef.current;
      if (!audio || !beatmapsetId || key === undefined) return;

      const current = previewRef.current;
      if (current.key === key) {
        // While this preview loads, a second click does nothing.
        if (current.phase === "open") playOrPause(audio);
        return;
      }

      const loading = loadingPhase(key, current.barVisible);
      updatePreview(loading);

      setDuration(0);
      setCurrentTime(0);
      audio.src = previewUrl(beatmapsetId);
      audio.volume = volumeRef.current;

      try {
        // This resolves when the playback starts. It rejects if the preview
        // cannot load (for example, osu! has no preview for this set).
        await audio.play();

        if (previewRef.current !== loading) return;

        updatePreview(openPhase(key));
        onFeedback?.("preview", row);
      } catch (error) {
        // A newer preview or a close replaced this one, so there is nothing to report.
        if (previewRef.current !== loading) return;

        console.error("Failed to play audio preview:", error);
        // The earlier preview is not in the audio element anymore, so close
        // the bar. Do not show controls for an empty player.
        closePreview();
      }
    },
    [onFeedback, updatePreview, closePreview]
  );

  const togglePlayback = () => {
    if (audioRef.current && previewRef.current.phase === "open") {
      playOrPause(audioRef.current);
    }
  };

  const changeVolume = (newVolume: number) => {
    setVolume(newVolume);
    volumeRef.current = newVolume;
    saveVolume(newVolume);

    if (audioRef.current) {
      audioRef.current.volume = newVolume;
    }

    // As in most players, a move of the slider above 0 unmutes the audio.
    if (muted && newVolume > 0) {
      setMuted(false);
    }
  };

  const value = useMemo<AudioPreviewContextValue>(
    () => ({
      activeKey: preview.phase === "open" ? preview.key : null,
      loadingKey: preview.phase === "loading" ? preview.key : null,
      isPlaying,
      playerOpen: preview.barVisible,
      togglePreview,
    }),
    [preview, isPlaying, togglePreview]
  );

  // During a load, "Previous" and "Next" start from the row that loads. Thus
  // each quick click on "Next" moves one more row down the list.
  // Memoized so timeupdate ticks (~4x/sec) do not re-scan the full sparse playlist.
  const previous = useMemo(
    () => neighbour(playlist, preview.key, -1),
    [playlist, preview.key]
  );
  const next = useMemo(
    () => neighbour(playlist, preview.key, 1),
    [playlist, preview.key]
  );
  const playRow = (row: Recommendation | null) => {
    if (row) {
      void togglePreview(row);
    }
  };

  const progress = duration > 0 ? (currentTime / duration) * 100 : 0;
  const volumeFill = muted ? 0 : (volume / MAX_VOLUME) * 100;

  return (
    <AudioPreviewContext.Provider value={value}>
      {children}

      <audio
        ref={audioRef}
        muted={muted}
        loop={repeat}
        onPlay={() => setIsPlaying(true)}
        onPause={() => setIsPlaying(false)}
        onLoadedMetadata={(e) => setDuration(e.currentTarget.duration)}
        onTimeUpdate={(e) => setCurrentTime(e.currentTarget.currentTime)}
        onEnded={(e) => {
          e.currentTarget.currentTime = 0;
          setCurrentTime(0);
        }}
      >
        <track kind="captions" />
      </audio>

      {preview.barVisible && (
        <section
          className="audio-preview-bar position-fixed d-flex align-items-center shadow"
          aria-label="Audio preview"
        >
          <IconButton
            label="Previous preview"
            onClick={() => playRow(previous)}
            disabled={!previous}
          >
            <SkipStartFill size={16} />
          </IconButton>

          <IconButton
            label={isPlaying ? "Pause preview" : "Play preview"}
            className="audio-preview-play"
            onClick={togglePlayback}
          >
            {isPlaying ? <PauseFill size={22} /> : <PlayFill size={22} />}
          </IconButton>

          <IconButton
            label="Next preview"
            onClick={() => playRow(next)}
            disabled={!next}
          >
            <SkipEndFill size={16} />
          </IconButton>

          <label htmlFor="audio-preview-seek" className="visually-hidden">
            Audio progress
          </label>
          <input
            id="audio-preview-seek"
            type="range"
            className="audio-preview-range flex-grow-1"
            style={{ "--fill": `${progress}%` } as CSSProperties}
            min="0"
            max={duration || 0}
            step="0.01"
            value={currentTime}
            onChange={(e) => {
              const newTime = Number(e.target.value);
              setCurrentTime(newTime);
              if (audioRef.current) {
                audioRef.current.currentTime = newTime;
              }
            }}
            aria-valuetext={`${formatAudioTime(currentTime)} of ${formatAudioTime(duration)}`}
          />

          <span className="audio-preview-time flex-shrink-0">
            {formatAudioTime(currentTime)}
            <span className="audio-preview-duration">
              {" "}
              / {formatAudioTime(duration)}
            </span>
          </span>

          <IconButton
            label={muted ? "Unmute preview" : "Mute preview"}
            onClick={() => setMuted((current) => !current)}
            aria-pressed={muted}
          >
            {muted ? <VolumeMuteFill size={16} /> : <VolumeUpFill size={16} />}
          </IconButton>

          <label htmlFor="audio-preview-volume" className="visually-hidden">
            Preview volume
          </label>
          <input
            id="audio-preview-volume"
            type="range"
            className="audio-preview-range audio-preview-volume flex-shrink-0"
            style={{ "--fill": `${volumeFill}%` } as CSSProperties}
            min="0"
            max={MAX_VOLUME}
            step="0.001"
            value={muted ? 0 : volume}
            onChange={(e) => changeVolume(Number(e.target.value))}
          />

          <IconButton
            label="Repeat preview"
            active={repeat}
            onClick={() => setRepeat((current) => !current)}
            aria-pressed={repeat}
          >
            <ArrowRepeat size={16} />
          </IconButton>

          <IconButton label="Close audio preview" onClick={closePreview}>
            <X size={20} />
          </IconButton>
        </section>
      )}
    </AudioPreviewContext.Provider>
  );
}

/**
 * Reads the current audio preview playback state and toggle action from context.
 */
export function useAudioPreview(): AudioPreviewContextValue {
  const ctx = useContext(AudioPreviewContext);
  if (!ctx) {
    throw new Error("useAudioPreview must be used within AudioPreviewProvider");
  }
  return ctx;
}
