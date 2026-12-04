// Tests for pages/RecommendationsPage.jsx: running and cancelling a request.
//
// vi.mock replaces a full module for this file. Thus the page uses fake API
// functions, not fetch, and a stub replaces the results table (which needs a
// real layout to render rows).

import { QueryClientProvider } from "@tanstack/react-query";
import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { getRecommendationPage, getRecommendations, sendFeedback } from "@/api/client";
import RecommendationsPage from "@/pages/RecommendationsPage";
import { createQueryClient } from "@/queryClient";

vi.mock("@/api/client", () => ({
  getRecommendations: vi.fn(),
  getRecommendationPage: vi.fn(async () => ({ recommendations: [] })),
  cancelRecommendation: vi.fn(async () => ({})),
  sendFeedback: vi.fn(async () => {}),
}));

vi.mock("@/components/recommendations/RecommendationBody", () => ({
  default: ({ recommendations, totalCount, onFeedback, emptyMessage }) => (
    <div>
      <button onClick={() => onFeedback("open", recommendations[1] ?? recommendations[0])}>
        open item
      </button>
      {totalCount === 0 && emptyMessage ? <div>{emptyMessage}</div> : null}
      {totalCount} results{recommendations[0] ? `: ${recommendations[0].title}` : ""}
    </div>
  ),
}));

beforeEach(() => {
  // The localStorage of jsdom does not work here. AudioPreview (its volume) needs only get/set.
  const store = new Map();
  vi.stubGlobal("localStorage", {
    getItem: (key) => store.get(key) ?? null,
    setItem: (key, value) => store.set(key, String(value)),
  });
});

function renderPage(logout = async () => {}) {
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
    getRecommendations.mockResolvedValue({
      recommendation_id: "abc",
      total_count: 1,
      recommendations: [{ title: "Song" }],
    });
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));

    expect(getRecommendations.mock.calls[0][0]).toMatchObject({ player_id: 42 });
    expect(await screen.findByText("1 results: Song")).toBeInTheDocument();
  });

  it("logs feedback with the position and the player of the result", async () => {
    getRecommendations.mockResolvedValue({
      recommendation_id: "abc",
      player_id: 77,
      total_count: 2,
      recommendations: [
        { title: "Song", variant_id: 5, final_score: 0.9 },
        { title: "Other", variant_id: 6, final_score: 0.8 },
      ],
    });
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("2 results: Song");
    await user.click(screen.getByText("open item"));

    expect(sendFeedback.mock.calls).toEqual([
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
    // The backend answers a cancelled POST /recommend with 204, and
    // getRecommendations returns that as null.
    getRecommendations.mockResolvedValue(null);
    const user = renderPage();

    await user.click(screen.getByText("Apply & Run"));
    await act(async () => {});

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByText("0 results")).toBeInTheDocument();
  });

  it("shows a logout failure", async () => {
    const user = renderPage(async () => {
      throw new Error("Failed to log out.");
    });

    await user.click(screen.getByText("Logout"));

    expect(await screen.findByRole("alert")).toHaveTextContent("Failed to log out.");
  });

  it("shows the search bar after results load, searches via API, preserves original feedback position, and clears back to full list", async () => {
    getRecommendations.mockResolvedValue({
      recommendation_id: "rec-search",
      player_id: 42,
      total_count: 3,
      recommendations: [
        { title: "Alpha", variant_id: 1, final_score: 0.9 },
        { title: "Beta", variant_id: 2, final_score: 0.8 },
        { title: "Raise My Sword", variant_id: 3, final_score: 0.7 },
      ],
    });
    getRecommendationPage.mockResolvedValue({
      recommendation_id: "rec-search",
      total_count: 1,
      offset: 0,
      recommendations: [{ title: "Raise My Sword", variant_id: 3, final_score: 0.7 }],
      positions: [2],
    });

    const user = renderPage();

    // Hidden before any recommendations exist.
    expect(screen.queryByRole("searchbox", { name: "Search recommendations" })).not.toBeInTheDocument();

    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("3 results: Alpha");

    const searchInput = screen.getByRole("searchbox", { name: "Search recommendations" });
    await user.type(searchInput, "ralse swrd");

    // Wait for debounce + API response.
    expect(await screen.findByText("1 results: Raise My Sword")).toBeInTheDocument();
    expect(screen.getByText("1 of 3")).toBeInTheDocument();
    expect(getRecommendationPage).toHaveBeenCalledWith(
      "rec-search",
      0,
      1000,
      expect.objectContaining({ query: "ralse swrd" })
    );

    // Feedback while searching reports original rank index (2), not filtered index (0).
    sendFeedback.mockClear();
    await user.click(screen.getByText("open item"));
    expect(sendFeedback).toHaveBeenCalledWith(
      expect.objectContaining({
        variant_id: 3,
        position: 2,
      })
    );

    // Clearing restores the full list immediately.
    await user.click(screen.getByRole("button", { name: "Clear search" }));
    expect(screen.getByText("3 results: Alpha")).toBeInTheDocument();
    expect(screen.getByText("3 results")).toBeInTheDocument();

    // Re-running the same search query serves from the TanStack Query cache without re-fetching.
    getRecommendationPage.mockClear();
    await user.type(searchInput, "ralse swrd");
    expect(await screen.findByText("1 results: Raise My Sword")).toBeInTheDocument();
    expect(getRecommendationPage).not.toHaveBeenCalled();
  });

  it("shows a helpful empty message when no recommendations match the search", async () => {
    getRecommendations.mockResolvedValue({
      recommendation_id: "rec-empty",
      player_id: 42,
      total_count: 1,
      recommendations: [{ title: "Alpha", variant_id: 1, final_score: 0.9 }],
    });
    getRecommendationPage.mockResolvedValue({
      recommendation_id: "rec-empty",
      total_count: 0,
      offset: 0,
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
});
