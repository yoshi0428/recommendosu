// Tests for pages/RecommendationsPage.tsx: running and cancelling a request.

import { QueryClientProvider } from "@tanstack/react-query";
import { act, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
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
}));

vi.mock("@/components/recommendations/RecommendationBody", () => ({
  default: ({
    recommendations,
    totalCount,
    onFeedback,
    onDirectOpen,
    onDismiss,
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
      1000,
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
});
