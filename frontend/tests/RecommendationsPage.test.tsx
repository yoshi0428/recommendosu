// Tests for pages/RecommendationsPage.tsx: running and cancelling a request.

import { StrictMode } from "react";
import { QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  cancelRecommendation,
  getRecommendationPage,
  getRecommendations,
  sendFeedback,
  submitFeedback,
} from "@/api/client";
import type { RecommendationBodyProps } from "@/components/recommendations/RecommendationBody";
import RecommendationsPage from "@/pages/RecommendationsPage";
import { createQueryClient } from "@/queryClient";
import type { Recommendation } from "@/types/recommendation";
import { stubStorage } from "./setup";

vi.mock("@/api/client", () => ({
  getRecommendations: vi.fn(),
  getRecommendationPage: vi.fn(async () => ({
    recommendations: [],
    total_count: 0,
  })),
  cancelRecommendation: vi.fn(async () => ({})),
  sendFeedback: vi.fn(async () => {}),
  submitFeedback: vi.fn(async () => {}),
  getDismissedCount: vi.fn(async () => ({ count: 0 })),
  clearDismissedMaps: vi.fn(async () => {}),
  listRemotePresets: vi.fn(async () => []),
  saveRemotePreset: vi.fn(async () => ({})),
  deleteRemotePreset: vi.fn(async () => ({ deleted: true })),
}));

vi.mock("@/components/recommendations/RecommendationBody", () => ({
  default: ({
    recommendations,
    totalCount,
    onVisibleRangeChange,
    onSelectRecommendation,
    onFeedback,
    onDirectOpen,
    onDismiss,
    onFindSimilar,
    dismissingIds,
    emptyMessage,
  }: RecommendationBodyProps) => {
    const loaded = recommendations.filter(
      (rec): rec is Recommendation => rec !== undefined
    );
    return (
      <div>
        <button
          onClick={() => {
            const target = loaded[1] ?? loaded[0];
            if (target) onFeedback?.("open", target);
          }}
        >
          open item
        </button>
        <button
          onClick={() => {
            if (loaded[0]) onDirectOpen?.(loaded[0]);
          }}
        >
          direct open item
        </button>
        <button
          onClick={() => {
            if (loaded[0]) onSelectRecommendation?.(loaded[0]);
          }}
        >
          select item
        </button>
        <button
          onClick={() => {
            if (loaded[0]) onFindSimilar?.(loaded[0]);
          }}
        >
          find similar item
        </button>
        <button onClick={() => onVisibleRangeChange(250, 300)}>
          load page 2
        </button>
        {loaded.map((rec) => {
          const key = rec.variant_id ?? rec.beatmap_id ?? rec.title ?? "row";
          return (
            <div
              key={key}
              data-testid={`row-${key}`}
              data-dismissing={dismissingIds?.has(key) ? "true" : "false"}
            >
              <span>{rec.title}</span>
              <button onClick={() => onDismiss?.(rec)}>
                dismiss {rec.title}
              </button>
            </div>
          );
        })}
        {totalCount === 0 && emptyMessage ? <div>{emptyMessage}</div> : null}
        {totalCount} results{loaded[0] ? `: ${loaded[0].title}` : ""}
      </div>
    );
  },
}));

const getRecommendationsMock = vi.mocked(getRecommendations);
const getRecommendationPageMock = vi.mocked(getRecommendationPage);
const cancelRecommendationMock = vi.mocked(cancelRecommendation);
const sendFeedbackMock = vi.mocked(sendFeedback);
const submitFeedbackMock = vi.mocked(submitFeedback);

beforeEach(() => {
  stubStorage("localStorage");
});

function renderPage(logout: () => Promise<void> = async () => {}) {
  render(
    <QueryClientProvider client={createQueryClient()}>
      <MemoryRouter>
        <RecommendationsPage user={{ player_id: 42 }} logout={logout} />
      </MemoryRouter>
    </QueryClientProvider>
  );
  return userEvent.setup();
}

describe("RecommendationsPage", () => {
  it("sends the player's ID and shows the first page", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "abc",
      total_count: 1,
      recommendations: [{ beatmap_id: 1, title: "Song" }],
    });
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));

    expect(getRecommendationsMock.mock.calls[0][0]).toMatchObject({
      player_id: 42,
    });
    expect(await screen.findByText("1 results: Song")).toBeInTheDocument();
  });

  it("logs feedback with the position and the player of the result", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "abc",
      player_id: 77,
      total_count: 2,
      recommendations: [
        { beatmap_id: 1, title: "Song", variant_id: 5, final_score: 0.9 },
        { beatmap_id: 2, title: "Other", variant_id: 6, final_score: 0.8 },
      ],
    });
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("2 results: Song");
    await user.click(screen.getByText("open item"));

    expect(sendFeedbackMock.mock.calls).toEqual([
      [
        {
          event_type: "open",
          recommendation_id: "abc",
          variant_id: 6,
          position: 1,
          for_player_id: 77,
          final_score: 0.8,
        },
      ],
    ]);
  });

  it("doesn't show an error when the backend confirms a cancellation", async () => {
    getRecommendationsMock.mockResolvedValue(null);
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));
    await act(async () => {});

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getAllByText("0 results")).toHaveLength(2);
  });

  it("shows a logout failure", async () => {
    const user = renderPage(async () => {
      throw new Error("Failed to log out.");
    });

    await user.click(screen.getByText("Logout"));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Failed to log out."
    );
  });

  it("shows the search bar after results load, searches via API, preserves original feedback position, and clears back to full list", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-search",
      player_id: 42,
      total_count: 3,
      recommendations: [
        { beatmap_id: 1, title: "Alpha", variant_id: 1, final_score: 0.9 },
        { beatmap_id: 2, title: "Beta", variant_id: 2, final_score: 0.8 },
        {
          beatmap_id: 3,
          title: "Raise My Sword",
          variant_id: 3,
          final_score: 0.7,
        },
      ],
    });
    getRecommendationPageMock.mockResolvedValue({
      recommendation_id: "rec-search",
      total_count: 1,
      recommendations: [
        {
          beatmap_id: 3,
          title: "Raise My Sword",
          variant_id: 3,
          final_score: 0.7,
        },
      ],
      positions: [2],
    });

    const user = renderPage();

    expect(
      screen.getByRole("searchbox", { name: "Search recommendations" })
    ).toBeDisabled();

    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("3 results: Alpha");

    const searchInput = screen.getByRole("searchbox", {
      name: "Search recommendations",
    });
    expect(searchInput).toBeEnabled();
    await user.type(searchInput, "ralse swrd");

    expect(
      await screen.findByText("1 results: Raise My Sword")
    ).toBeInTheDocument();
    expect(screen.getByText("1 of 3")).toBeInTheDocument();
    expect(getRecommendationPageMock).toHaveBeenCalledWith(
      "rec-search",
      0,
      250,
      expect.objectContaining({ query: "ralse swrd" })
    );

    sendFeedbackMock.mockClear();
    await user.click(screen.getByText("open item"));
    expect(sendFeedbackMock).toHaveBeenCalledWith(
      expect.objectContaining({
        variant_id: 3,
        position: 2,
      })
    );

    await user.click(screen.getByRole("button", { name: "Clear search" }));
    expect(screen.getByText("3 results: Alpha")).toBeInTheDocument();
    expect(screen.getByText("3 results")).toBeInTheDocument();

    getRecommendationPageMock.mockClear();
    await user.type(searchInput, "ralse swrd");
    expect(
      await screen.findByText("1 results: Raise My Sword")
    ).toBeInTheDocument();
    expect(getRecommendationPageMock).not.toHaveBeenCalled();
  });

  it("shows a helpful empty message when no recommendations match the search", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-empty",
      player_id: 42,
      total_count: 1,
      recommendations: [
        { beatmap_id: 1, title: "Alpha", variant_id: 1, final_score: 0.9 },
      ],
    });
    getRecommendationPageMock.mockResolvedValue({
      recommendation_id: "rec-empty",
      total_count: 0,
      recommendations: [],
      positions: [],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Alpha");

    await user.type(
      screen.getByRole("searchbox", { name: "Search recommendations" }),
      "nomatch"
    );

    expect(
      await screen.findByText('No recommendations match "nomatch".')
    ).toBeInTheDocument();
    expect(screen.getByText("0 of 1")).toBeInTheDocument();
  });

  it("applies starter presets, highlights active chip, and resets via Default", async () => {
    getRecommendationsMock.mockClear();
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-preset",
      player_id: 42,
      total_count: 1,
      recommendations: [{ beatmap_id: 1, title: "Freedom Dive" }],
    });

    const user = renderPage();

    const defaultChip = screen.getByRole("button", { name: "Default" });
    const streamsChip = screen.getByRole("button", {
      name: "200+ BPM Streams",
    });

    expect(defaultChip).toHaveAttribute("aria-pressed", "true");
    expect(streamsChip).toHaveAttribute("aria-pressed", "false");

    await user.click(streamsChip);

    expect(getRecommendationsMock).toHaveBeenCalledTimes(1);
    expect(getRecommendationsMock.mock.calls[0][0]).toMatchObject({
      player_id: 42,
      min_bpm: 200,
    });
    expect(streamsChip).toHaveAttribute("aria-pressed", "true");
    expect(defaultChip).toHaveAttribute("aria-pressed", "false");

    await user.click(defaultChip);

    expect(getRecommendationsMock).toHaveBeenCalledTimes(2);
    expect(getRecommendationsMock.mock.calls[1][0]).toMatchObject({
      player_id: 42,
      min_bpm: null,
      mods: [],
    });
    expect(defaultChip).toHaveAttribute("aria-pressed", "true");
  });

  it("saves a custom preset from the bar and deletes presets persistently", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-custom",
      player_id: 42,
      total_count: 1,
      recommendations: [{ beatmap_id: 1, title: "Custom Map" }],
    });

    const user = renderPage();

    await user.type(screen.getByLabelText("Minimum BPM"), "215");
    await user.click(screen.getByRole("button", { name: /Save filters/i }));
    await user.type(screen.getByLabelText("Preset name"), "  Speed Maps  ");
    await user.click(screen.getByRole("button", { name: "Save" }));

    const savedChip = screen.getByRole("button", { name: "Speed Maps" });
    expect(savedChip).toHaveAttribute("aria-pressed", "true");

    await user.click(
      screen.getByRole("button", { name: "Delete preset DT Farm" })
    );
    const dialog = screen.getByRole("dialog");
    expect(within(dialog).getByText(/Are you sure\?/i)).toBeInTheDocument();
    expect(within(dialog).getByText("Ranked")).toBeInTheDocument();
    expect(within(dialog).getByText("DT")).toBeInTheDocument();

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.getByRole("button", { name: "DT Farm" })).toBeInTheDocument();

    await user.click(
      screen.getByRole("button", { name: "Delete preset DT Farm" })
    );
    await user.click(
      within(screen.getByRole("dialog")).getByRole("button", { name: "Delete" })
    );
    expect(
      screen.queryByRole("button", { name: "DT Farm" })
    ).not.toBeInTheDocument();
  });

  it("allows saving a preset from inside the Advanced Settings modal", async () => {
    const user = renderPage();

    await user.click(screen.getByRole("button", { name: "Advanced" }));
    await user.click(screen.getByRole("button", { name: /Save as Preset/i }));
    await user.type(screen.getByLabelText("Modal preset name"), "Modal Preset");
    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText('Saved "Modal Preset"')
    ).toBeInTheDocument();
    await user.click(screen.getByText("Close"));
    expect(
      screen.getByRole("button", { name: "Modal Preset" })
    ).toBeInTheDocument();
  });

  it("shows a one-time dismissible hint with mirror and web fallbacks on first .osz download click", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-direct",
      player_id: 42,
      total_count: 1,
      recommendations: [
        { title: "Freedom Dive", beatmap_id: 129891, beatmapset_id: 39804 },
      ],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Freedom Dive");

    await user.click(screen.getByText("direct open item"));

    const hintAlert = screen.getByRole("alert");
    expect(hintAlert).toHaveTextContent(/osu\.direct/i);
    const mirrorFallback = within(hintAlert).getByRole("link", {
      name: /Try Beatconnect/i,
    });
    expect(mirrorFallback).toHaveAttribute(
      "href",
      "https://beatconnect.io/b/39804"
    );
    const webFallback = within(hintAlert).getByRole("link", {
      name: /open on osu\.ppy\.sh/i,
    });
    expect(webFallback).toHaveAttribute("href", "https://osu.ppy.sh/b/129891");
    expect(webFallback).toHaveAttribute("target", "_blank");

    await user.click(
      within(hintAlert).getByRole("button", { name: "Close alert" })
    );
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    await user.click(screen.getByText("direct open item"));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("optimistically dismisses a card with an Undo toast that restores it", async () => {
    submitFeedbackMock.mockReset();
    submitFeedbackMock.mockResolvedValue();
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-dismiss",
      player_id: 42,
      total_count: 2,
      recommendations: [
        {
          title: "Alpha",
          artist: "A",
          variant_id: 101,
          beatmap_id: 1,
          final_score: 0.9,
        },
        {
          title: "Beta",
          artist: "B",
          variant_id: 102,
          beatmap_id: 2,
          final_score: 0.8,
        },
      ],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("2 results: Alpha");

    await user.click(screen.getByRole("button", { name: "dismiss Alpha" }));

    expect(screen.getByTestId("row-101")).toHaveAttribute(
      "data-dismissing",
      "true"
    );
    expect(screen.getByText(/Dismissed A - Alpha/i)).toBeInTheDocument();
    expect(submitFeedbackMock).toHaveBeenCalledWith(
      expect.objectContaining({
        event_type: "dismiss",
        variant_id: 101,
        position: 0,
      })
    );

    await act(async () => {
      await new Promise((r) => setTimeout(r, 210));
    });
    expect(screen.queryByTestId("row-101")).not.toBeInTheDocument();
    expect(screen.getByText("1 results: Beta")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Undo" }));
    expect(screen.getByTestId("row-101")).toBeInTheDocument();
    expect(submitFeedbackMock).toHaveBeenCalledWith(
      expect.objectContaining({
        event_type: "undo_dismiss",
        variant_id: 101,
        position: 0,
      })
    );
  });

  it("rolls back only the failed card when rapidly dismissing multiple cards", async () => {
    submitFeedbackMock.mockReset();
    submitFeedbackMock.mockImplementation(async (payload) => {
      if (payload.variant_id === 202) {
        throw new Error("Server error 500");
      }
    });

    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-rapid",
      player_id: 42,
      total_count: 3,
      recommendations: [
        {
          title: "One",
          artist: "A",
          variant_id: 201,
          beatmap_id: 11,
          final_score: 0.9,
        },
        {
          title: "Two",
          artist: "B",
          variant_id: 202,
          beatmap_id: 12,
          final_score: 0.8,
        },
        {
          title: "Three",
          artist: "C",
          variant_id: 203,
          beatmap_id: 13,
          final_score: 0.7,
        },
      ],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("3 results: One");

    await user.click(screen.getByRole("button", { name: "dismiss One" }));
    await user.click(screen.getByRole("button", { name: "dismiss Two" }));
    await user.click(screen.getByRole("button", { name: "dismiss Three" }));

    await act(async () => {
      await new Promise((r) => setTimeout(r, 220));
    });

    expect(screen.queryByTestId("row-201")).not.toBeInTheDocument();
    expect(screen.getByTestId("row-202")).toBeInTheDocument();
    expect(screen.queryByTestId("row-203")).not.toBeInTheDocument();
    expect(screen.queryByText(/Dismissed B - Two/i)).not.toBeInTheDocument();
    expect(
      screen.getByText(/Couldn't dismiss B - Two\. Restored to list\./i)
    ).toBeInTheDocument();
  });

  it("focuses the search bar on '/' shortcut and ignores it inside inputs or with modifier keys", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-shortcut",
      player_id: 42,
      total_count: 1,
      recommendations: [{ beatmap_id: 1, title: "Alpha" }],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Alpha");

    const searchInput = screen.getByRole("searchbox", {
      name: "Search recommendations",
    });

    // Ignored when Ctrl is held.
    fireEvent.keyDown(window, { key: "/", ctrlKey: true });
    expect(searchInput).not.toHaveFocus();

    // Ignored when event target is an input element.
    const bpmInput = screen.getByLabelText("Minimum BPM");
    bpmInput.focus();
    fireEvent.keyDown(bpmInput, { key: "/" });
    expect(searchInput).not.toHaveFocus();

    // Pressing "/" on document body focuses the search bar.
    bpmInput.blur();
    fireEvent.keyDown(document.body, { key: "/" });
    expect(searchInput).toHaveFocus();
  });

  it("shows and auto-hides the score breakdown when selecting a recommendation", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-score",
      player_id: 42,
      total_count: 1,
      recommendations: [
        {
          beatmap_id: 1,
          artist: "xi",
          title: "Freedom Dive",
          version: "Four Dimensions",
          final_score: 0.9123,
          content_similarity: 0.85,
          difficulty_score: 0.75,
          mod_preference: 0.65,
          classifier_score: 0.55,
        },
      ],
    });

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Freedom Dive");

    await user.click(screen.getByText("select item"));
    expect(
      screen.getByText(/Breakdown for xi - Freedom Dive \[Four Dimensions\]:/)
    ).toBeInTheDocument();
    expect(screen.getByText("0.9123")).toBeInTheDocument();

    // Closing the breakdown alert hides it.
    await user.click(
      within(screen.getByRole("alert")).getByRole("button", {
        name: "Close alert",
      })
    );
    expect(screen.queryByText(/Breakdown for/)).not.toBeInTheDocument();

    // Auto-hides after 6 seconds.
    vi.useFakeTimers();
    try {
      fireEvent.click(screen.getByText("select item"));
      expect(screen.getByText(/Breakdown for/)).toBeInTheDocument();
      act(() => {
        vi.advanceTimersByTime(6000);
      });
      expect(screen.queryByText(/Breakdown for/)).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it("cancels an in-flight recommendation run and handles generation/search/page/undo errors", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    cancelRecommendationMock.mockReset();
    cancelRecommendationMock.mockResolvedValue({});

    let rejectRun: (err: Error) => void = () => {};
    getRecommendationsMock.mockImplementationOnce(
      () =>
        new Promise((_resolve, reject) => {
          rejectRun = reject;
        })
    );

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));

    const cancelBtn = await screen.findByRole("button", { name: "Cancel" });
    await user.click(cancelBtn);
    expect(cancelRecommendationMock).toHaveBeenCalledTimes(1);
    rejectRun(new DOMException("aborted", "AbortError"));

    // Generation failure shows a dismissible error alert.
    getRecommendationsMock.mockRejectedValueOnce(new Error("Backend down"));
    await user.click(screen.getByText("Apply & Run"));
    expect(await screen.findByRole("alert")).toHaveTextContent("Backend down");
    await user.click(
      within(screen.getByRole("alert")).getByRole("button", {
        name: "Close alert",
      })
    );
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    // Load a multi-page result, trigger page 2 fetch, and handle page 2 failure + search failure.
    getRecommendationsMock.mockResolvedValueOnce({
      recommendation_id: "rec-pages",
      player_id: 42,
      total_count: 1005,
      recommendations: [
        {
          beatmap_id: 1,
          variant_id: 1,
          artist: "A",
          title: "Page 1 Song",
          final_score: 0.9,
        },
      ],
    });
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1005 results: Page 1 Song");

    getRecommendationPageMock.mockResolvedValueOnce({
      recommendation_id: "rec-pages",
      total_count: 1005,
      recommendations: [
        {
          beatmap_id: 1001,
          variant_id: 1001,
          artist: "B",
          title: "Page 2 Song",
          final_score: 0.5,
        },
      ],
    });
    await user.click(screen.getByText("load page 2"));
    expect(await screen.findByText("Page 2 Song")).toBeInTheDocument();

    // Paginating an active search loads page 2 of search results, and handles page load errors.
    getRecommendationPageMock.mockResolvedValueOnce({
      recommendation_id: "rec-pages",
      total_count: 1005,
      recommendations: [
        {
          beatmap_id: 1,
          variant_id: 1,
          artist: "A",
          title: "Search Hit 1",
          final_score: 0.9,
        },
      ],
      positions: [0],
    });
    const searchInput = screen.getByRole("searchbox", {
      name: "Search recommendations",
    });
    await user.type(searchInput, "hit");
    expect(
      await screen.findByText("1005 results: Search Hit 1")
    ).toBeInTheDocument();

    getRecommendationPageMock.mockResolvedValueOnce({
      recommendation_id: "rec-pages",
      total_count: 1005,
      recommendations: [
        {
          beatmap_id: 1002,
          variant_id: 1002,
          artist: "C",
          title: "Search Hit Page 2",
          final_score: 0.4,
        },
      ],
      positions: [1000],
    });
    await user.click(screen.getByText("load page 2"));
    expect(await screen.findByText("Search Hit Page 2")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Clear search" }));

    // Search failure surfaces an error alert.
    getRecommendationPageMock.mockRejectedValueOnce(new Error("Search timeout"));
    await user.type(searchInput, "failquery");
    expect(await screen.findByRole("alert")).toHaveTextContent("Search timeout");

    // Undo dismiss failure re-dismisses the card and shows an error toast.
    submitFeedbackMock.mockReset();
    submitFeedbackMock
      .mockResolvedValueOnce(undefined) // dismiss succeeds
      .mockRejectedValueOnce(new Error("Undo failed")); // undo_dismiss fails

    await user.click(
      screen.getByRole("button", { name: "dismiss Page 1 Song" })
    );
    await user.click(await screen.findByRole("button", { name: "Undo" }));

    expect(
      await screen.findByText(/Couldn't undo dismiss for A - Page 1 Song\./i)
    ).toBeInTheDocument();

    // Close notification button dismisses the toast.
    await user.click(
      screen.getByRole("button", { name: "Close notification" })
    );
    await waitFor(() =>
      expect(
        screen.queryByText(/Couldn't undo dismiss for A - Page 1 Song\./i)
      ).not.toBeInTheDocument()
    );
  });

  it("updates nested difficulty settings via the Advanced modal", async () => {
    getRecommendationsMock.mockResolvedValue({
      recommendation_id: "rec-nested",
      player_id: 42,
      total_count: 0,
      recommendations: [],
    });

    const user = renderPage();
    await user.click(screen.getByRole("button", { name: "Advanced" }));

    const starInputs = screen.getAllByLabelText("Star Rating");
    fireEvent.change(starInputs[0], { target: { value: "0.75" } });

    await user.click(
      within(screen.getByRole("dialog")).getByRole("button", {
        name: "Run Recommender",
      })
    );

    expect(getRecommendationsMock).toHaveBeenCalledWith(
      expect.objectContaining({
        difficulty_std_floors: expect.objectContaining({ star_rating: 0.75 }),
      }),
      expect.any(Object)
    );
  });

  it("supports single-map similarity mode, clears back to profile, and copies shareable filter links", async () => {
    getRecommendationsMock
      .mockResolvedValueOnce({
        recommendation_id: "rec-init",
        player_id: 42,
        total_count: 1,
        recommendations: [
          {
            beatmap_id: 777,
            variant_id: 7770,
            artist: "xi",
            title: "Freedom Dive",
            version: "Four Dimensions",
            mods: "HR",
            final_score: 0.9,
          },
        ],
      })
      .mockResolvedValueOnce({
        recommendation_id: "rec-sim",
        player_id: 42,
        total_count: 1,
        recommendations: [
          {
            beatmap_id: 888,
            variant_id: 8880,
            artist: "Camellia",
            title: "Exit This Earth's Atomosphere",
            version: "Expert",
            mods: "HR",
            matched_source: "SEED_MAP",
            matched_beatmap_title: "Freedom Dive",
            final_score: 0.88,
          },
        ],
      })
      .mockResolvedValueOnce({
        recommendation_id: "rec-back",
        player_id: 42,
        total_count: 1,
        recommendations: [
          {
            beatmap_id: 777,
            variant_id: 7770,
            artist: "xi",
            title: "Freedom Dive",
            version: "Four Dimensions",
            mods: "HR",
            final_score: 0.9,
          },
        ],
      });

    const user = renderPage();
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Freedom Dive");

    // Trigger Find Similar on the first row
    await user.click(screen.getByText("find similar item"));
    await screen.findByText("1 results: Exit This Earth's Atomosphere");
    expect(getRecommendationsMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ seed_beatmap_id: "777", seed_mods: "HR" }),
      expect.any(Object)
    );

    // Copy shareable filter link from Advanced modal
    await user.click(screen.getByRole("button", { name: "Advanced" }));
    await user.click(
      within(screen.getByRole("dialog")).getByRole("button", {
        name: /Share Filters/i,
      })
    );
    expect(writeText).toHaveBeenCalledWith(
      expect.stringContaining("seed_beatmap_id=777")
    );
    await user.click(
      within(screen.getByRole("dialog")).getAllByRole("button", {
        name: "Close",
      })[0]
    );

    // Clear back to player profile
    await user.click(
      screen.getByRole("button", { name: "Back to my profile" })
    );
    await screen.findByText("1 results: Freedom Dive");
  });

  it("auto-runs recommendations when loading a URL with filter params even under React StrictMode", async () => {
    window.history.replaceState(null, "", "/?status=ranked&mods=DT");
    getRecommendationsMock.mockImplementation(async (_settings, options) => {
      await Promise.resolve();
      if (options?.signal?.aborted) {
        const abortErr = new Error("Aborted");
        abortErr.name = "AbortError";
        throw abortErr;
      }
      return {
        recommendation_id: "rec-url",
        player_id: 42,
        total_count: 1,
        recommendations: [
          {
            beatmap_id: 501,
            variant_id: 5010,
            artist: "xi",
            title: "Shared URL Map",
            version: "Insane",
            mods: "DT",
            final_score: 0.91,
          },
        ],
      };
    });

    try {
      const queryClient = createQueryClient();
      render(
        <StrictMode>
          <QueryClientProvider client={queryClient}>
            <MemoryRouter>
              <RecommendationsPage
                user={{ player_id: 42, username: "testplayer" }}
                logout={vi.fn().mockResolvedValue(undefined)}
              />
            </MemoryRouter>
          </QueryClientProvider>
        </StrictMode>
      );

      expect(
        await screen.findByText("1 results: Shared URL Map")
      ).toBeInTheDocument();
      expect(getRecommendationsMock).toHaveBeenLastCalledWith(
        expect.objectContaining({
          beatmap_status: "ranked",
          mods: ["DT"],
        }),
        expect.any(Object)
      );
    } finally {
      window.history.replaceState(null, "", "/");
    }
  });
});
