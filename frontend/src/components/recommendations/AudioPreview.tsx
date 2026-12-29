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
  EntityId,
  FeedbackEventType,
  Recommendation,
  RecommendationRowList,
} from "../../types/recommendation";
import { variantKeyOf } from "../../utils/recommendation";
import { readStorage, writeStorage } from "../../utils/storage";
import "./AudioPreview.css";

export interface AudioPreviewContextValue {
  activeKey: EntityId | null;
  loadingKey: EntityId | null;
  isPlaying: boolean;
  playerOpen: boolean;
  togglePreview: (row: Recommendation) => Promise<void>;
}

const AudioPreviewContext = createContext<AudioPreviewContextValue | null>(null);

const previewUrl = (beatmapsetId: EntityId) =>
  `https://b.ppy.sh/preview/${beatmapsetId}.mp3`;

const VOLUME_STORAGE_KEY = "audioPreviewVolume";
const DEFAULT_VOLUME = 0.01;
const MAX_VOLUME = 0.1;

const formatAudioTime = (seconds: number): string => {
  if (!Number.isFinite(seconds) || seconds < 0) return "0:00";
  const totalSeconds = Math.floor(seconds);
  return `${Math.floor(totalSeconds / 60)}:${String(totalSeconds % 60).padStart(2, "0")}`;
};

const loadVolume = (): number => {
  const stored = Number(readStorage(VOLUME_STORAGE_KEY));
  return stored > 0 && stored <= MAX_VOLUME ? stored : DEFAULT_VOLUME;
};

const playOrPause = (audio: HTMLAudioElement): void => {
  if (audio.paused) audio.play().catch(() => {});
  else audio.pause();
};

// Finds the nearest loaded row before (step -1) or after (step 1) the active row
// belonging to a different beatmapset, in O(loadedRows) time.
function findNeighbour(
  playlist: RecommendationRowList | null,
  activeKey: EntityId | null,
  step: -1 | 1
): Recommendation | null {
  if (!playlist || activeKey === null) return null;

  let activeIdx = -1;
  let activeSet: EntityId | null | undefined;
  for (const [idx, row] of playlist) {
    if (variantKeyOf(row) === activeKey) {
      activeIdx = idx;
      activeSet = row.beatmapset_id;
      break;
    }
  }
  if (activeIdx === -1) return null;

  let bestIdx = step > 0 ? Infinity : -Infinity;
  let bestRow: Recommendation | null = null;
  for (const [idx, row] of playlist) {
    if (!row.beatmapset_id || row.beatmapset_id === activeSet) continue;
    const isBetter =
      step > 0 ? idx > activeIdx && idx < bestIdx : idx < activeIdx && idx > bestIdx;
    if (isBetter) {
      bestIdx = idx;
      bestRow = row;
    }
  }
  return bestRow;
}

type PreviewPhase =
  | { phase: "closed"; key: null; barVisible: false }
  | { phase: "loading"; key: EntityId; barVisible: boolean }
  | { phase: "open"; key: EntityId; barVisible: true };

const CLOSED: PreviewPhase = { phase: "closed", key: null, barVisible: false };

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
  return (
    <button
      type="button"
      className={["audio-preview-icon-button btn", active && "active", className]
        .filter(Boolean)
        .join(" ")}
      aria-label={label}
      {...props}
    >
      {children}
    </button>
  );
}

export interface AudioPreviewProviderProps {
  children: ReactNode;
  playlist?: RecommendationRowList | null;
  onFeedback?: (eventType: FeedbackEventType, recommendation: Recommendation) => void;
}

/**
 * Provides single-track audio preview playback and renders the floating player bar.
 * Mounted above the virtualized table so playback persists when the active row unmounts.
 */
export function AudioPreviewProvider({
  children,
  playlist = null,
  onFeedback,
}: Readonly<AudioPreviewProviderProps>) {
  const [preview, setPreview] = useState<PreviewPhase>(CLOSED);
  const previewRef = useRef<PreviewPhase>(CLOSED);
  const [isPlaying, setIsPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [volume, setVolume] = useState(loadVolume);
  const [muted, setMuted] = useState(false);
  const [repeat, setRepeat] = useState(false);

  const audioRef = useRef<HTMLAudioElement | null>(null);
  const volumeRef = useRef(volume);

  const updatePreview = useCallback((next: PreviewPhase) => {
    previewRef.current = next;
    setPreview(next);
  }, []);

  const closePreview = useCallback(() => {
    const audio = audioRef.current;
    if (audio) {
      audio.pause();
      audio.removeAttribute("src");
      audio.load();
    }
    updatePreview(CLOSED);
    setIsPlaying(false);
    setCurrentTime(0);
    setDuration(0);
  }, [updatePreview]);

  const togglePreview = useCallback(
    async (row: Recommendation) => {
      const key = variantKeyOf(row);
      const beatmapsetId = row.beatmapset_id;
      const audio = audioRef.current;
      if (!audio || !beatmapsetId || key === undefined) return;

      const current = previewRef.current;
      if (current.key === key) {
        if (current.phase === "open") playOrPause(audio);
        return;
      }

      const loading: PreviewPhase = {
        phase: "loading",
        key,
        barVisible: current.barVisible,
      };
      updatePreview(loading);
      setDuration(0);
      setCurrentTime(0);
      audio.src = previewUrl(beatmapsetId);
      audio.volume = volumeRef.current;

      try {
        await audio.play();
        if (previewRef.current !== loading) return;
        updatePreview({ phase: "open", key, barVisible: true });
        onFeedback?.("preview", row);
      } catch (error) {
        if (previewRef.current !== loading) return;
        console.error("Failed to play audio preview:", error);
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
    writeStorage(VOLUME_STORAGE_KEY, String(newVolume));
    if (audioRef.current) audioRef.current.volume = newVolume;
    if (muted && newVolume > 0) setMuted(false);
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

  const previous = useMemo(
    () => findNeighbour(playlist, preview.key, -1),
    [playlist, preview.key]
  );
  const next = useMemo(
    () => findNeighbour(playlist, preview.key, 1),
    [playlist, preview.key]
  );
  const playRow = (row: Recommendation | null) => {
    if (row) void togglePreview(row);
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
              if (audioRef.current) audioRef.current.currentTime = newTime;
            }}
            aria-valuetext={`${formatAudioTime(currentTime)} of ${formatAudioTime(duration)}`}
          />

          <span className="audio-preview-time tabular-nums flex-shrink-0">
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

/** Reads the current audio preview playback state and toggle action from context. */
export function useAudioPreview(): AudioPreviewContextValue {
  const ctx = useContext(AudioPreviewContext);
  if (!ctx) {
    throw new Error("useAudioPreview must be used within AudioPreviewProvider");
  }
  return ctx;
}
