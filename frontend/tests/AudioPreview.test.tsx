// Component tests for the shared audio preview player.

import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  AudioPreviewProvider,
  useAudioPreview,
} from "@/components/recommendations/AudioPreview";
import RecommendationRow from "@/components/recommendations/RecommendationRow";
import type { FeedbackEventType, Recommendation } from "@/types/recommendation";
import { variantKeyOf } from "@/utils/recommendation";
import { makeRec, mockAudioPlayback, toRowMap } from "./helpers";
import { stubStorage } from "./setup";

const RECOMMENDATION = makeRec({
  beatmap_id: 1,
  beatmapset_id: 2,
  artist: "Artist",
  title: "Title",
  version: "Insane",
});

function ConnectedRow({
  recommendation,
  onFeedback,
}: Readonly<{
  recommendation: Recommendation;
  onFeedback?: (eventType: FeedbackEventType, recommendation: Recommendation) => void;
}>) {
  const { activeKey, loadingKey, isPlaying, togglePreview } = useAudioPreview();
  const key = variantKeyOf(recommendation);
  return (
    <RecommendationRow
      recommendation={recommendation}
      rowIndex={0}
      isPlaying={key !== undefined && activeKey === key && isPlaying}
      isLoading={key !== undefined && loadingKey === key}
      onTogglePreview={togglePreview}
      onFeedback={onFeedback}
    />
  );
}

interface PreviewHarnessProps {
  showRow?: boolean;
  recommendation?: Recommendation;
  playlist?: ReadonlyArray<Recommendation | undefined>;
  onFeedback?: (eventType: FeedbackEventType, recommendation: Recommendation) => void;
}

function PreviewHarness({
  showRow = true,
  recommendation = RECOMMENDATION,
  playlist,
  onFeedback,
}: Readonly<PreviewHarnessProps>) {
  return (
    <AudioPreviewProvider
      playlist={playlist ? toRowMap(playlist) : null}
      onFeedback={onFeedback}
    >
      <table>
        <tbody>
          {showRow && (
            <ConnectedRow recommendation={recommendation} onFeedback={onFeedback} />
          )}
        </tbody>
      </table>
    </AudioPreviewProvider>
  );
}

const renderPreview = (props: PreviewHarnessProps = {}) => ({
  user: userEvent.setup(),
  ...render(<PreviewHarness {...props} />),
});

beforeEach(mockAudioPlayback);

function failPlayback() {
  vi.mocked(HTMLMediaElement.prototype.play).mockImplementation(() =>
    Promise.reject(new Error("no preview"))
  );
  vi.spyOn(console, "error").mockImplementation(() => {});
}

async function expectPlayerClosed(container: HTMLElement) {
  await waitFor(() =>
    expect(
      screen.queryByRole("button", { name: "Close audio preview" })
    ).not.toBeInTheDocument()
  );
  expect(container.querySelector("audio")!.hasAttribute("src")).toBe(false);
}

describe("AudioPreviewProvider", () => {
  it("plays osu!'s preview, persists when row unmounts, and unloads on close", async () => {
    const { user, container, rerender } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);
    expect(await screen.findByRole("button", { name: "Pause preview" })).toBeInTheDocument();
    expect(container.querySelector("audio")!.getAttribute("src")).toBe(
      "https://b.ppy.sh/preview/2.mp3"
    );

    rerender(<PreviewHarness showRow={false} />);
    expect(screen.getByRole("button", { name: "Pause preview" })).toBeInTheDocument();
    expect(HTMLMediaElement.prototype.pause).not.toHaveBeenCalled();

    await user.click(screen.getByRole("button", { name: "Close audio preview" }));
    await expectPlayerClosed(container);
  });

  it("doesn't open the player when the preview fails to load", async () => {
    failPlayback();
    const { user, container } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);
    await waitFor(() => expect(console.error).toHaveBeenCalled());
    await expectPlayerClosed(container);
  });
});

describe("previous, next and repeat", () => {
  const FIRST: Recommendation = { ...RECOMMENDATION, variant_id: 10 };
  const PLAYLIST: ReadonlyArray<Recommendation | undefined> = [
    FIRST,
    { ...RECOMMENDATION, variant_id: 11 },
    { ...RECOMMENDATION, beatmap_id: 3, beatmapset_id: 3, variant_id: 12 },
    undefined,
    { ...RECOMMENDATION, beatmap_id: 4, beatmapset_id: 4, variant_id: 13 },
  ];
  const renderPlaylist = () =>
    renderPreview({ playlist: PLAYLIST, recommendation: FIRST });

  it("skips same-mapset variants and unloaded holes, supports repeat, and closes on next failure", async () => {
    const { user, container } = renderPlaylist();
    const src = () => container.querySelector("audio")!.getAttribute("src");

    await user.click(container.querySelector(".recommendation-cover")!);
    await screen.findByRole("button", { name: "Pause preview" });
    expect(screen.getByRole("button", { name: "Previous preview" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Next preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/3.mp3"));

    await user.click(screen.getByRole("button", { name: "Next preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/4.mp3"));
    expect(screen.getByRole("button", { name: "Next preview" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Previous preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/3.mp3"));

    const repeat = screen.getByRole("button", { name: "Repeat preview" });
    expect(container.querySelector("audio")!.loop).toBe(false);
    await user.click(repeat);
    expect(container.querySelector("audio")!.loop).toBe(true);
    expect(repeat).toHaveAttribute("aria-pressed", "true");

    failPlayback();
    await user.click(screen.getByRole("button", { name: "Next preview" }));
    await expectPlayerClosed(container);
  });
});

describe("feedback", () => {
  it("reports preview start once, ignores failures, and reports open/auxclick/details", async () => {
    const onFeedback = vi.fn();
    const { user, container, unmount } = renderPreview({ onFeedback });
    const cover = container.querySelector(".recommendation-cover")!;

    await user.click(cover);
    await screen.findByRole("button", { name: "Pause preview" });
    await user.click(cover);
    await user.click(cover);
    expect(onFeedback.mock.calls).toEqual([["preview", RECOMMENDATION]]);

    const link = screen.getByRole("link", { name: "Artist - Title [Insane]" });
    fireEvent.click(link);
    fireEvent(link, new MouseEvent("auxclick", { bubbles: true, button: 1 }));
    fireEvent(link, new MouseEvent("auxclick", { bubbles: true, button: 2 }));
    fireEvent.click(container.querySelector("tr")!);
    expect(onFeedback.mock.calls.map(([type]) => type)).toEqual([
      "preview",
      "open",
      "open",
      "details",
    ]);
    unmount();

    failPlayback();
    const failFeedback = vi.fn();
    const failed = renderPreview({ onFeedback: failFeedback });
    await failed.user.click(failed.container.querySelector(".recommendation-cover")!);
    await waitFor(() => expect(console.error).toHaveBeenCalled());
    expect(failFeedback).not.toHaveBeenCalled();
  });
});

describe("player controls, volume, seek, and edge cases", () => {
  it("supports play/pause bar button, seek slider, metadata/timeupdate/ended, mute, and volume persistence", async () => {
    const store = stubStorage("localStorage");
    store.set("audioPreviewVolume", "0.05");

    const { user, container } = renderPreview();
    const audio = container.querySelector("audio")!;

    await user.click(container.querySelector(".recommendation-cover")!);
    const pauseBtn = await screen.findByRole("button", { name: "Pause preview" });

    Object.defineProperty(audio, "duration", { configurable: true, value: 10 });
    fireEvent(audio, new Event("loadedmetadata"));

    Object.defineProperty(audio, "currentTime", { configurable: true, writable: true, value: 3.5 });
    fireEvent(audio, new Event("timeupdate"));
    expect(screen.getByText("0:03")).toBeInTheDocument();

    const seekSlider = screen.getByLabelText("Audio progress");
    fireEvent.change(seekSlider, { target: { value: "6" } });
    expect(audio.currentTime).toBe(6);
    expect(seekSlider).toHaveAttribute("aria-valuetext", "0:06 of 0:10");

    fireEvent(audio, new Event("ended"));
    expect(audio.currentTime).toBe(0);

    Object.defineProperty(audio, "paused", { configurable: true, writable: true, value: false });
    await user.click(pauseBtn);
    expect(await screen.findByRole("button", { name: "Play preview" })).toBeInTheDocument();

    Object.defineProperty(audio, "paused", { configurable: true, writable: true, value: true });
    await user.click(screen.getByRole("button", { name: "Play preview" }));
    expect(await screen.findByRole("button", { name: "Pause preview" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Mute preview" }));
    expect(screen.getByRole("button", { name: "Unmute preview" })).toHaveAttribute("aria-pressed", "true");

    fireEvent.change(screen.getByLabelText("Preview volume"), { target: { value: "0.08" } });
    expect(store.get("audioPreviewVolume")).toBe("0.08");
    expect(screen.getByRole("button", { name: "Mute preview" })).toHaveAttribute("aria-pressed", "false");
  });

  it("ignores stale play resolutions and rejections when switching tracks mid-load", async () => {
    let resolveFirst: () => void = () => {};
    let rejectSecond: (err: Error) => void = () => {};
    let callCount = 0;

    vi.mocked(HTMLMediaElement.prototype.play).mockImplementation(function (this: HTMLMediaElement) {
      callCount += 1;
      if (callCount === 1) return new Promise<void>((r) => { resolveFirst = r; });
      if (callCount === 2) return new Promise<void>((_r, rej) => { rejectSecond = rej; });
      this.dispatchEvent(new Event("play"));
      return Promise.resolve();
    });

    const rows = [1, 2, 3].map((n) => makeRec({ variant_id: n, beatmap_id: n, beatmapset_id: n * 10 }));

    function MultiRowHarness() {
      const { togglePreview } = useAudioPreview();
      return (
        <div>
          {rows.map((r, i) => (
            <button key={i} onClick={() => void togglePreview(r)}>Play {i + 1}</button>
          ))}
        </div>
      );
    }

    const user = userEvent.setup();
    render(
      <AudioPreviewProvider playlist={toRowMap(rows)}>
        <MultiRowHarness />
      </AudioPreviewProvider>
    );

    await user.click(screen.getByText("Play 1"));
    await user.click(screen.getByText("Play 1"));
    expect(callCount).toBe(1);

    await user.click(screen.getByText("Play 2"));
    resolveFirst();

    await user.click(screen.getByText("Play 3"));
    rejectSecond(new Error("stale failure"));

    expect(await screen.findByRole("button", { name: "Close audio preview" })).toBeInTheDocument();
  });

  it("throws if useAudioPreview is called outside AudioPreviewProvider", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    function Orphan() {
      useAudioPreview();
      return null;
    }
    expect(() => render(<Orphan />)).toThrow("useAudioPreview must be used within AudioPreviewProvider");
  });
});
