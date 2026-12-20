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
import { stubStorage } from "./setup";

const RECOMMENDATION: Recommendation = {
  beatmap_id: 1,
  beatmapset_id: 2,
  artist: "Artist",
  title: "Title",
  version: "Insane",
};

interface PreviewHarnessProps {
  showRow?: boolean;
  recommendation?: Recommendation;
  playlist?: Array<Recommendation | undefined>;
  onFeedback?: (eventType: FeedbackEventType, recommendation: Recommendation) => void;
}

function PreviewHarness({
  showRow = true,
  recommendation = RECOMMENDATION,
  playlist,
  onFeedback,
}: PreviewHarnessProps) {
  return (
    <AudioPreviewProvider playlist={playlist} onFeedback={onFeedback}>
      <table>
        <tbody>
          {showRow && (
            <RecommendationRow
              recommendation={recommendation}
              onFeedback={onFeedback}
              virtualRow={{ index: 0 }}
              rowVirtualizer={{ measureElement: () => {} }}
            />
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

beforeEach(() => {
  // jsdom has no media playback.
  vi.spyOn(HTMLMediaElement.prototype, "play").mockImplementation(function (
    this: HTMLMediaElement
  ) {
    this.dispatchEvent(new Event("play"));
    return Promise.resolve();
  });
  vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(function (
    this: HTMLMediaElement
  ) {
    this.dispatchEvent(new Event("pause"));
  });
});

// Make each later play() fail, as for a set that has no preview on osu!.
function failPlayback() {
  vi.mocked(HTMLMediaElement.prototype.play).mockImplementation(() =>
    Promise.reject(new Error("no preview"))
  );
  vi.spyOn(console, "error").mockImplementation(() => {});
}

// The bar is hidden and the audio element has no source.
async function expectPlayerClosed(container: HTMLElement) {
  await waitFor(() =>
    expect(
      screen.queryByRole("button", { name: "Close audio preview" })
    ).not.toBeInTheDocument()
  );
  expect(container.querySelector("audio")!.hasAttribute("src")).toBe(false);
}

describe("AudioPreviewProvider", () => {
  it("plays osu!'s preview for the row's beatmapset", async () => {
    const { user, container } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);

    expect(
      await screen.findByRole("button", { name: "Pause preview" })
    ).toBeInTheDocument();
    expect(container.querySelector("audio")!.getAttribute("src")).toBe(
      "https://b.ppy.sh/preview/2.mp3"
    );
  });

  it("doesn't open the player when the preview fails to load", async () => {
    failPlayback();
    const { user, container } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);

    await waitFor(() => expect(console.error).toHaveBeenCalled());
    await expectPlayerClosed(container);
  });

  it("keeps playing after the row that started it unmounts", async () => {
    const { user, container, rerender } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);

    expect(
      await screen.findByRole("button", { name: "Pause preview" })
    ).toBeInTheDocument();

    // Scroll the row out of view.
    rerender(<PreviewHarness showRow={false} />);

    expect(
      screen.getByRole("button", { name: "Pause preview" })
    ).toBeInTheDocument();
    expect(HTMLMediaElement.prototype.pause).not.toHaveBeenCalled();
  });

  it("closes the player and unloads the audio", async () => {
    const { user, container } = renderPreview();

    await user.click(container.querySelector(".recommendation-cover")!);
    await user.click(
      await screen.findByRole("button", { name: "Close audio preview" })
    );

    await expectPlayerClosed(container);
  });
});

describe("previous, next and repeat", () => {
  const FIRST: Recommendation = { ...RECOMMENDATION, variant_id: 10 };
  const PLAYLIST: Array<Recommendation | undefined> = [
    FIRST,
    { ...RECOMMENDATION, variant_id: 11 },
    { ...RECOMMENDATION, beatmap_id: 3, beatmapset_id: 3, variant_id: 12 },
    undefined,
    { ...RECOMMENDATION, beatmap_id: 4, beatmapset_id: 4, variant_id: 13 },
  ];
  const renderPlaylist = () =>
    renderPreview({ playlist: PLAYLIST, recommendation: FIRST });

  it("skips variants with the same preview and rows not fetched yet", async () => {
    const { user, container } = renderPlaylist();
    const src = () => container.querySelector("audio")!.getAttribute("src");

    await user.click(container.querySelector(".recommendation-cover")!);
    await screen.findByRole("button", { name: "Pause preview" });
    expect(
      screen.getByRole("button", { name: "Previous preview" })
    ).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Next preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/3.mp3"));

    await user.click(screen.getByRole("button", { name: "Next preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/4.mp3"));
    expect(screen.getByRole("button", { name: "Next preview" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Previous preview" }));
    await waitFor(() => expect(src()).toBe("https://b.ppy.sh/preview/3.mp3"));
  });

  it("closes the player when the next preview fails to load", async () => {
    const { user, container } = renderPlaylist();

    await user.click(container.querySelector(".recommendation-cover")!);
    await screen.findByRole("button", { name: "Pause preview" });

    failPlayback();
    await user.click(screen.getByRole("button", { name: "Next preview" }));

    await expectPlayerClosed(container);
  });

  it("repeat loops the preview", async () => {
    const { user, container } = renderPlaylist();

    await user.click(container.querySelector(".recommendation-cover")!);
    const repeat = await screen.findByRole("button", { name: "Repeat preview" });
    expect(container.querySelector("audio")!.loop).toBe(false);

    await user.click(repeat);
    expect(container.querySelector("audio")!.loop).toBe(true);
    expect(repeat).toHaveAttribute("aria-pressed", "true");
  });
});

describe("feedback", () => {
  it("reports a preview when it starts, not when it pauses or resumes", async () => {
    const onFeedback = vi.fn();
    const { user, container } = renderPreview({ onFeedback });
    const cover = container.querySelector(".recommendation-cover")!;

    await user.click(cover);
    await screen.findByRole("button", { name: "Pause preview" });
    await user.click(cover);
    await user.click(cover);

    expect(onFeedback.mock.calls).toEqual([["preview", RECOMMENDATION]]);
  });

  it("doesn't report a preview that fails to load", async () => {
    failPlayback();
    const onFeedback = vi.fn();
    const { user, container } = renderPreview({ onFeedback });

    await user.click(container.querySelector(".recommendation-cover")!);
    await waitFor(() => expect(console.error).toHaveBeenCalled());

    expect(onFeedback).not.toHaveBeenCalled();
  });

  it("reports link clicks, middle clicks and row clicks", () => {
    const onFeedback = vi.fn();
    const { container } = renderPreview({ onFeedback });
    const link = screen.getByRole("link", { name: "Artist - Title [Insane]" });

    fireEvent.click(link);
    fireEvent(link, new MouseEvent("auxclick", { bubbles: true, button: 1 }));
    fireEvent(link, new MouseEvent("auxclick", { bubbles: true, button: 2 }));
    fireEvent.click(container.querySelector("tr")!);

    expect(onFeedback.mock.calls.map(([type]) => type)).toEqual([
      "open",
      "open",
      "details",
    ]);
  });
});

describe("player controls, volume, seek, and edge cases", () => {
  it("supports play/pause button in bar, seek slider, metadata/timeupdate/ended, mute, and volume persistence", async () => {
    const store = stubStorage("localStorage");
    store.set("audioPreviewVolume", "0.05");

    const { user, container } = renderPreview();
    const audio = container.querySelector("audio")!;

    await user.click(container.querySelector(".recommendation-cover")!);
    const pauseBtn = await screen.findByRole("button", {
      name: "Pause preview",
    });

    // Loaded metadata, timeupdate, and seek slider.
    Object.defineProperty(audio, "duration", {
      configurable: true,
      value: 10,
    });
    fireEvent(audio, new Event("loadedmetadata"));

    Object.defineProperty(audio, "currentTime", {
      configurable: true,
      writable: true,
      value: 3.5,
    });
    fireEvent(audio, new Event("timeupdate"));
    expect(screen.getByText("0:03")).toBeInTheDocument();

    const seekSlider = screen.getByLabelText("Audio progress");
    fireEvent.change(seekSlider, { target: { value: "6" } });
    expect(audio.currentTime).toBe(6);
    expect(seekSlider).toHaveAttribute("aria-valuetext", "0:06 of 0:10");

    // Ended resets currentTime to 0.
    fireEvent(audio, new Event("ended"));
    expect(audio.currentTime).toBe(0);

    // Pause and resume via bar play/pause button.
    Object.defineProperty(audio, "paused", {
      configurable: true,
      writable: true,
      value: false,
    });
    await user.click(pauseBtn);
    expect(
      await screen.findByRole("button", { name: "Play preview" })
    ).toBeInTheDocument();

    Object.defineProperty(audio, "paused", {
      configurable: true,
      writable: true,
      value: true,
    });
    await user.click(screen.getByRole("button", { name: "Play preview" }));
    expect(
      await screen.findByRole("button", { name: "Pause preview" })
    ).toBeInTheDocument();

    // Mute button toggles muted state, and moving volume > 0 unmutes and saves volume.
    const muteBtn = screen.getByRole("button", { name: "Mute preview" });
    await user.click(muteBtn);
    expect(
      screen.getByRole("button", { name: "Unmute preview" })
    ).toHaveAttribute("aria-pressed", "true");

    const volumeSlider = screen.getByLabelText("Preview volume");
    fireEvent.change(volumeSlider, { target: { value: "0.08" } });
    expect(store.get("audioPreviewVolume")).toBe("0.08");
    expect(
      screen.getByRole("button", { name: "Mute preview" })
    ).toHaveAttribute("aria-pressed", "false");
  });

  it("ignores stale play resolutions and rejections when switching tracks mid-load", async () => {
    let resolveFirst: () => void = () => {};
    let rejectSecond: (err: Error) => void = () => {};
    let callCount = 0;

    vi.mocked(HTMLMediaElement.prototype.play).mockImplementation(function (
      this: HTMLMediaElement
    ) {
      callCount += 1;
      if (callCount === 1) {
        return new Promise<void>((resolve) => {
          resolveFirst = resolve;
        });
      }
      if (callCount === 2) {
        return new Promise<void>((_resolve, reject) => {
          rejectSecond = reject;
        });
      }
      this.dispatchEvent(new Event("play"));
      return Promise.resolve();
    });

    const row1: Recommendation = { ...RECOMMENDATION, variant_id: 1, beatmapset_id: 10 };
    const row2: Recommendation = { ...RECOMMENDATION, variant_id: 2, beatmapset_id: 20 };
    const row3: Recommendation = { ...RECOMMENDATION, variant_id: 3, beatmapset_id: 30 };

    function MultiRowHarness() {
      const { togglePreview } = useAudioPreview();
      return (
        <div>
          <button onClick={() => void togglePreview(row1)}>Play 1</button>
          <button onClick={() => void togglePreview(row2)}>Play 2</button>
          <button onClick={() => void togglePreview(row3)}>Play 3</button>
        </div>
      );
    }

    const user = userEvent.setup();
    render(
      <AudioPreviewProvider playlist={[row1, row2, row3]}>
        <MultiRowHarness />
      </AudioPreviewProvider>
    );

    // Start loading row1; clicking row1 again while loading is a no-op.
    await user.click(screen.getByText("Play 1"));
    await user.click(screen.getByText("Play 1"));
    expect(callCount).toBe(1);

    // Switch to row2 before row1 finishes; resolving row1 now is ignored.
    await user.click(screen.getByText("Play 2"));
    resolveFirst();

    // Switch to row3 before row2 rejects; rejecting row2 now is ignored and row3 opens.
    await user.click(screen.getByText("Play 3"));
    rejectSecond(new Error("stale failure"));

    expect(
      await screen.findByRole("button", { name: "Close audio preview" })
    ).toBeInTheDocument();
  });

  it("throws if useAudioPreview is called outside AudioPreviewProvider", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    function Orphan() {
      useAudioPreview();
      return null;
    }

    expect(() => render(<Orphan />)).toThrow(
      "useAudioPreview must be used within AudioPreviewProvider"
    );
  });
});
