// Component tests for RecommendationRow links, download cooldown, dismiss, and matched-play attribution.

import { act, fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import RecommendationRow from "@/components/recommendations/RecommendationRow";
import type { FeedbackEventType, Recommendation } from "@/types/recommendation";
import { makeRec } from "./helpers";

const RECOMMENDATION = makeRec({
  variant_id: 10,
  beatmap_id: 123456,
  beatmapset_id: 7890,
  artist: "xi",
  title: "Freedom Dive",
  version: "FOUR DIMENSIONS",
  status: "ranked",
  star_rating: 7.29,
  bpm: 222.22,
  circle_size: 4,
  ar: 9,
  od: 8,
  length_seconds: 257,
  max_combo: 2385,
  pp: 600,
});

function renderRow({
  recommendation = RECOMMENDATION,
  onSelectRecommendation = vi.fn<(recommendation: Recommendation) => void>(),
  onFeedback = vi.fn<(eventType: FeedbackEventType, recommendation: Recommendation) => void>(),
  onDirectOpen = vi.fn<(recommendation: Recommendation) => void>(),
  onDismiss = vi.fn<(recommendation: Recommendation) => void>(),
  isDismissing = false,
} = {}) {
  const user = userEvent.setup();
  const result = render(
    <table>
      <tbody>
        <RecommendationRow
          recommendation={recommendation}
          rowIndex={0}
          isPlaying={false}
          isLoading={false}
          onTogglePreview={vi.fn(async () => {})}
          onSelectRecommendation={onSelectRecommendation}
          onFeedback={onFeedback}
          onDirectOpen={onDirectOpen}
          onDismiss={onDismiss}
          isDismissing={isDismissing}
        />
      </tbody>
    </table>
  );
  return { user, onSelectRecommendation, onFeedback, onDirectOpen, onDismiss, ...result };
}

describe("RecommendationRow", () => {
  it("renders the osu.ppy.sh web link, preview button, and .osz download button", () => {
    renderRow();

    const webLink = screen.getByRole("link", { name: "xi - Freedom Dive [FOUR DIMENSIONS]" });
    expect(webLink).toHaveAttribute("href", "https://osu.ppy.sh/b/123456");
    expect(webLink).toHaveAttribute("target", "_blank");
    expect(webLink).toHaveAttribute("title", "Open beatmap on osu.ppy.sh (Ranked)");

    expect(screen.getByRole("button", { name: "Play Freedom Dive preview" })).toHaveAttribute(
      "title",
      "Play Freedom Dive preview"
    );

    const downloadLink = screen.getByRole("link", { name: "Download Freedom Dive (.osz)" });
    expect(downloadLink).toHaveAttribute("href", "https://osu.direct/api/d/7890");
    expect(downloadLink).toHaveAttribute("title", "Download beatmap (.osz) via mirror");
  });

  it("invokes feedback and onDirectOpen without selecting the row, enforces download cooldown, and omits link when beatmapset_id is missing", async () => {
    const { user, onSelectRecommendation, onFeedback, onDirectOpen, unmount } = renderRow();
    const downloadLink = screen.getByRole("link", { name: "Download Freedom Dive (.osz)" });
    await user.hover(downloadLink);
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();

    await user.click(downloadLink);
    expect(onFeedback).toHaveBeenCalledWith("open", RECOMMENDATION);
    expect(onDirectOpen).toHaveBeenCalledWith(RECOMMENDATION);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
    unmount();

    vi.useFakeTimers();
    try {
      const second = renderRow();
      const dl = screen.getByRole("link", { name: "Download Freedom Dive (.osz)" });
      fireEvent.click(dl);
      fireEvent.click(dl);
      expect(second.onFeedback).toHaveBeenCalledTimes(1);
      expect(dl).toHaveAttribute("aria-disabled", "true");

      act(() => {
        vi.advanceTimersByTime(2000);
      });
      expect(dl).not.toHaveAttribute("aria-disabled");
      fireEvent.click(dl);
      expect(second.onFeedback).toHaveBeenCalledTimes(2);
      second.unmount();
    } finally {
      vi.useRealTimers();
    }

    renderRow({ recommendation: { ...RECOMMENDATION, beatmapset_id: null } });
    expect(screen.queryByRole("link", { name: /Download .* \(\.osz\)/i })).not.toBeInTheDocument();
  });

  it("handles dismiss callback and applies dismissing state", async () => {
    const { user, onSelectRecommendation, onDismiss, unmount } = renderRow();
    await user.click(screen.getByRole("button", { name: "Not interested in Freedom Dive" }));
    expect(onDismiss).toHaveBeenCalledWith(RECOMMENDATION);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
    unmount();

    const { container } = renderRow({ isDismissing: true });
    expect(container.querySelector("tr")).toHaveClass("is-dismissing");
    expect(screen.getByRole("button", { name: "Not interested in Freedom Dive" })).toBeDisabled();
  });

  it("renders matched-play attribution for score redirect, beatmap fallback, and omits when absent", async () => {
    const { unmount } = renderRow();
    expect(screen.queryByRole("link", { name: /Matched (Top|Recent) Play/i })).not.toBeInTheDocument();
    unmount();

    const { user, onSelectRecommendation, unmount: unmountMatched } = renderRow({
      recommendation: {
        ...RECOMMENDATION,
        content_similarity: 0.94,
        similarity_score: 0.94,
        matched_beatmap_id: 75,
        matched_score_id: "4667390940",
        matched_beatmap_title: "The Big Black",
        matched_beatmap_artist: "The Quick Brown Fox",
        matched_difficulty_name: "WHO'S AFRAID OF THE BIG BLACK",
        matched_mods: "DT",
        matched_source: "TOP_PLAY",
      },
    });
    const subtitle = screen.getByRole("link", { name: /Matched Top Play: The Big Black/i });
    expect(subtitle).toHaveAttribute("href", "/api/v1/scores/4667390940/redirect?beatmap_id=75");
    expect(subtitle).toHaveTextContent("94% match - The Big Black +DT");
    expect(subtitle).toHaveAttribute(
      "title",
      "Top Play: The Quick Brown Fox - The Big Black [WHO'S AFRAID OF THE BIG BLACK] +DT"
    );
    await user.click(subtitle);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
    unmountMatched();

    renderRow({
      recommendation: {
        ...RECOMMENDATION,
        matched_beatmap_id: 75,
        matched_beatmap_title: "The Big Black",
        matched_mods: "NM",
        matched_source: "RECENT_PLAY",
      },
    });
    expect(screen.getByRole("link", { name: /Matched Recent Play: The Big Black/i })).toHaveAttribute(
      "href",
      "https://osu.ppy.sh/b/75"
    );
  });

  it("supports keyboard row selection, hour-long durations, score-only URLs, cover error, and middle-click download", () => {
    const { onSelectRecommendation, onFeedback, onDirectOpen } = renderRow({
      recommendation: {
        ...RECOMMENDATION,
        title: undefined,
        length_seconds: 3665,
        max_combo: null,
        matched_score_id: "99999",
        matched_beatmap_id: null,
        matched_beatmap_title: "Score Only Map",
      },
    });

    expect(screen.getAllByText("1:01:05").length).toBeGreaterThan(0);
    expect(screen.getByText("Beatmap 123456")).toBeInTheDocument();

    const subtitle = screen.getByRole("link", { name: /Matched Top Play: Score Only Map/i });
    expect(subtitle).toHaveAttribute("href", "https://osu.ppy.sh/scores/99999");

    const row = subtitle.closest("tr")!;
    fireEvent.keyDown(row, { key: "Enter" });
    fireEvent.keyDown(row, { key: " " });
    fireEvent.keyDown(row, { key: "Escape" });
    fireEvent.keyDown(subtitle, { key: "Enter" });
    expect(onSelectRecommendation).toHaveBeenCalledTimes(2);

    const downloadLink = screen.getByRole("link", { name: "Download beatmap 123456 (.osz)" });
    fireEvent(downloadLink, new MouseEvent("auxclick", { bubbles: true, button: 1 }));
    expect(onDirectOpen).toHaveBeenCalledTimes(1);
    expect(onFeedback).toHaveBeenCalledWith("open", expect.objectContaining({ beatmap_id: 123456 }));

    const img = row.querySelector("img") as HTMLImageElement;
    fireEvent.error(img);
    expect(img.style.display).toBe("none");
  });
});
