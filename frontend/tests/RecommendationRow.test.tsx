// Component tests for RecommendationRow links and direct .osz download button.

import { act, fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import { AudioPreviewProvider } from "@/components/recommendations/AudioPreview";
import RecommendationRow from "@/components/recommendations/RecommendationRow";
import type { FeedbackEventType, Recommendation } from "@/types/recommendation";

const RECOMMENDATION: Recommendation = {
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
};

function renderRow({
  recommendation = RECOMMENDATION,
  onSelectRecommendation = vi.fn<(recommendation: Recommendation) => void>(),
  onFeedback = vi.fn<
    (eventType: FeedbackEventType, recommendation: Recommendation) => void
  >(),
  onDirectOpen = vi.fn<(recommendation: Recommendation) => void>(),
  onDismiss = vi.fn<(recommendation: Recommendation) => void>(),
  isDismissing = false,
} = {}) {
  const user = userEvent.setup();
  render(
    <AudioPreviewProvider playlist={[recommendation]}>
      <table>
        <tbody>
          <RecommendationRow
            recommendation={recommendation}
            onSelectRecommendation={onSelectRecommendation}
            onFeedback={onFeedback}
            onDirectOpen={onDirectOpen}
            onDismiss={onDismiss}
            isDismissing={isDismissing}
            virtualRow={{ index: 0 }}
            rowVirtualizer={{ measureElement: () => {} }}
          />
        </tbody>
      </table>
    </AudioPreviewProvider>
  );
  return {
    user,
    onSelectRecommendation,
    onFeedback,
    onDirectOpen,
    onDismiss,
  };
}

describe("RecommendationRow", () => {
  it("renders both the osu.ppy.sh web link and the .osz download button", () => {
    renderRow();

    const webLink = screen.getByRole("link", {
      name: "xi - Freedom Dive [FOUR DIMENSIONS]",
    });
    expect(webLink).toHaveAttribute("href", "https://osu.ppy.sh/b/123456");
    expect(webLink).toHaveAttribute("target", "_blank");
    expect(webLink).toHaveAttribute("rel", "noreferrer");
    expect(webLink).toHaveAttribute("title", "Open beatmap on osu.ppy.sh");

    const previewButton = screen.getByRole("button", {
      name: "Play Freedom Dive preview",
    });
    expect(previewButton).toHaveAttribute("title", "Play Freedom Dive preview");

    const downloadLink = screen.getByRole("link", {
      name: "Download Freedom Dive (.osz)",
    });
    expect(downloadLink).toHaveAttribute(
      "href",
      "https://osu.direct/api/d/7890"
    );
    expect(downloadLink).toHaveAttribute("target", "_blank");
    expect(downloadLink).toHaveAttribute("rel", "noreferrer");
    expect(downloadLink).toHaveAttribute(
      "title",
      "Download beatmap (.osz) via mirror"
    );
  });

  it("invokes feedback and onDirectOpen without selecting the row when clicking the download button", async () => {
    const { user, onSelectRecommendation, onFeedback, onDirectOpen } =
      renderRow();

    const downloadLink = screen.getByRole("link", {
      name: "Download Freedom Dive (.osz)",
    });
    await user.click(downloadLink);

    expect(onFeedback).toHaveBeenCalledWith("open", RECOMMENDATION);
    expect(onDirectOpen).toHaveBeenCalledWith(RECOMMENDATION);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
  });

  it("prevents accidental double-clicks during the cooldown and re-enables afterward", () => {
    vi.useFakeTimers();
    try {
      const { onSelectRecommendation, onFeedback, onDirectOpen } = renderRow();

      const downloadLink = screen.getByRole("link", {
        name: "Download Freedom Dive (.osz)",
      });

      fireEvent.click(downloadLink);
      fireEvent.click(downloadLink);
      fireEvent.click(downloadLink);

      expect(onFeedback).toHaveBeenCalledTimes(1);
      expect(onDirectOpen).toHaveBeenCalledTimes(1);
      expect(onSelectRecommendation).not.toHaveBeenCalled();
      expect(downloadLink).toHaveAttribute("aria-disabled", "true");

      act(() => {
        vi.advanceTimersByTime(2000);
      });

      expect(downloadLink).not.toHaveAttribute("aria-disabled");

      fireEvent.click(downloadLink);
      expect(onFeedback).toHaveBeenCalledTimes(2);
      expect(onDirectOpen).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it("uses the native title tooltip without rendering a Bootstrap tooltip overlay", async () => {
    const { user } = renderRow();

    const downloadLink = screen.getByRole("link", {
      name: "Download Freedom Dive (.osz)",
    });
    await user.hover(downloadLink);

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("omits the download button when beatmapset_id is missing", () => {
    renderRow({
      recommendation: {
        ...RECOMMENDATION,
        beatmapset_id: null,
      },
    });

    expect(
      screen.queryByRole("link", { name: /Download .* \(\.osz\)/i })
    ).not.toBeInTheDocument();
  });

  it("invokes dismiss callback without selecting the row", async () => {
    const { user, onSelectRecommendation, onDismiss } = renderRow();

    const dismissBtn = screen.getByRole("button", {
      name: "Not interested in Freedom Dive",
    });
    await user.click(dismissBtn);
    expect(onDismiss).toHaveBeenCalledWith(RECOMMENDATION);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
  });

  it("applies the dismissing class and disables the dismiss button while dismissing", () => {
    const { container } = render(
      <AudioPreviewProvider playlist={[RECOMMENDATION]}>
        <table>
          <tbody>
            <RecommendationRow
              recommendation={RECOMMENDATION}
              onDismiss={vi.fn()}
              isDismissing
              virtualRow={{ index: 0 }}
              rowVirtualizer={{ measureElement: () => {} }}
            />
          </tbody>
        </table>
      </AudioPreviewProvider>
    );

    expect(container.querySelector("tr")).toHaveClass("is-dismissing");
    expect(
      screen.getByRole("button", { name: "Not interested in Freedom Dive" })
    ).toBeDisabled();
  });

  it("renders a matched-play attribution subtitle linking to the exact score with native tooltip", async () => {
    const matchedRecommendation: Recommendation = {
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
    };
    const { user, onSelectRecommendation } = renderRow({
      recommendation: matchedRecommendation,
    });

    const subtitle = screen.getByRole("link", {
      name: /Matched Top Play: The Big Black/i,
    });
    expect(subtitle).toHaveAttribute(
      "href",
      "/api/v1/scores/4667390940/redirect?beatmap_id=75"
    );
    expect(subtitle).toHaveAttribute("target", "_blank");
    expect(subtitle).toHaveAttribute("rel", "noreferrer");
    expect(subtitle).toHaveTextContent("94% match - The Big Black +DT");
    expect(subtitle).toHaveAttribute(
      "title",
      "Top Play: The Quick Brown Fox - The Big Black [WHO'S AFRAID OF THE BIG BLACK] +DT"
    );

    // Clicking the attribution subtitle does not select the row.
    await user.click(subtitle);
    expect(onSelectRecommendation).not.toHaveBeenCalled();
  });

  it("falls back to the beatmap page when matched_score_id is absent", () => {
    renderRow({
      recommendation: {
        ...RECOMMENDATION,
        matched_beatmap_id: 75,
        matched_beatmap_title: "The Big Black",
        matched_mods: "NM",
        matched_source: "RECENT_PLAY",
      },
    });

    const subtitle = screen.getByRole("link", {
      name: /Matched Recent Play: The Big Black/i,
    });
    expect(subtitle).toHaveAttribute("href", "https://osu.ppy.sh/b/75");
  });

  it("omits the matched-play attribution pill when metadata is absent", () => {
    renderRow();

    expect(
      screen.queryByRole("link", { name: /Matched (Top|Recent) Play/i })
    ).not.toBeInTheDocument();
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

    // Hour-long duration formatted as h:mm:ss and fallback title.
    expect(screen.getAllByText("1:01:05").length).toBeGreaterThan(0);
    expect(screen.getByText("Beatmap 123456")).toBeInTheDocument();

    // Score-only matched URL.
    const subtitle = screen.getByRole("link", {
      name: /Matched Top Play: Score Only Map/i,
    });
    expect(subtitle).toHaveAttribute("href", "https://osu.ppy.sh/scores/99999");

    // Keyboard Enter and Space on <tr> select the row; other keys or child targets do not.
    const row = subtitle.closest("tr")!;
    fireEvent.keyDown(row, { key: "Enter" });
    fireEvent.keyDown(row, { key: " " });
    fireEvent.keyDown(row, { key: "Escape" });
    fireEvent.keyDown(subtitle, { key: "Enter" });
    expect(onSelectRecommendation).toHaveBeenCalledTimes(2);

    // Middle-click on download button triggers download.
    const downloadLink = screen.getByRole("link", {
      name: "Download beatmap 123456 (.osz)",
    });
    fireEvent(downloadLink, new MouseEvent("auxclick", { bubbles: true, button: 1 }));
    expect(onDirectOpen).toHaveBeenCalledTimes(1);
    expect(onFeedback).toHaveBeenCalledWith(
      "open",
      expect.objectContaining({ beatmap_id: 123456 })
    );

    // Cover image error hides the broken image.
    const img = row.querySelector("img") as HTMLImageElement;
    fireEvent.error(img);
    expect(img.style.display).toBe("none");
  });
});
