// Integration tests for pages/RecommendationsPage.tsx.

import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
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
import { makePage, makeRec, renderWithApp } from "./helpers";
import { stubStorage } from "./setup";

vi.mock("@/api/client", async () => (await import("./helpers")).createApiClientMock());

const capturedBodyProps: RecommendationBodyProps[] = [];

vi.mock("@/components/recommendations/RecommendationBody", () => ({
  default: (props: RecommendationBodyProps) => {
    capturedBodyProps.push(props);
    const {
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
    } = props;
    const loaded = Array.from(recommendations.values());
    return (
      <div>
        <button onClick={() => { const t = loaded[1] ?? loaded[0]; if (t) onFeedback?.("open", t); }}>
          open item
        </button>
        <button onClick={() => { if (loaded[0]) onDirectOpen?.(loaded[0]); }}>
          direct open item
        </button>
        <button onClick={() => { if (loaded[0]) onSelectRecommendation?.(loaded[0]); }}>
          select item
        </button>
        <button onClick={() => { if (loaded[0]) onFindSimilar?.(loaded[0]); }}>
          find similar item
        </button>
        <button onClick={() => onVisibleRangeChange(250, 300)}>load page 2</button>
        {loaded.map((rec) => {
          const key = rec.variant_id ?? rec.beatmap_id ?? rec.title ?? "row";
          return (
            <div key={key} data-testid={`row-${key}`} data-dismissing={dismissingIds?.has(key) ? "true" : "false"}>
              <span>{rec.title}</span>
              <button onClick={() => onDismiss?.(rec)}>dismiss {rec.title}</button>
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
  window.history.replaceState(null, "", "/");
  stubStorage("localStorage");
  capturedBodyProps.length = 0;
  getRecommendationsMock.mockReset();
  getRecommendationPageMock.mockReset();
  getRecommendationPageMock.mockResolvedValue({ recommendations: [], total_count: 0 });
  cancelRecommendationMock.mockReset();
  cancelRecommendationMock.mockResolvedValue({});
  sendFeedbackMock.mockReset();
  sendFeedbackMock.mockResolvedValue();
  submitFeedbackMock.mockReset();
  submitFeedbackMock.mockResolvedValue();
});

const renderPage = (logout: () => Promise<void> = async () => {}, strict = false) =>
  renderWithApp(
    <RecommendationsPage user={{ player_id: 42, username: "testplayer" }} logout={logout} />,
    { strict }
  ).user;

describe("RecommendationsPage", () => {
  it("runs recommendations, logs feedback with position/player, ignores confirmed cancellation, and shows logout errors", async () => {
    getRecommendationsMock.mockResolvedValueOnce(
      makePage(
        [
          makeRec({ beatmap_id: 1, title: "Song", variant_id: 5, final_score: 0.9 }),
          makeRec({ beatmap_id: 2, title: "Other", variant_id: 6, final_score: 0.8 }),
        ],
        { recommendation_id: "abc", player_id: 77 }
      )
    );
    const user = renderPage(async () => {
      throw new Error("Failed to log out.");
    });

    await user.click(screen.getByText("Apply & Run"));
    expect(getRecommendationsMock.mock.calls[0][0]).toMatchObject({ player_id: 42 });
    expect(await screen.findByText("2 results: Song")).toBeInTheDocument();

    await user.click(screen.getByText("open item"));
    expect(sendFeedbackMock).toHaveBeenCalledWith({
      event_type: "open",
      recommendation_id: "abc",
      variant_id: 6,
      position: 1,
      for_player_id: 77,
      final_score: 0.8,
    });

    // Confirmed 204 cancellation clears without showing an error alert.
    getRecommendationsMock.mockResolvedValueOnce(null);
    await user.click(screen.getByText("Apply & Run"));
    await act(async () => {});
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    // Logout error shows an alert.
    await user.click(screen.getByText("Logout"));
    expect(await screen.findByRole("alert")).toHaveTextContent("Failed to log out.");
  });

  it("searches via API, preserves original feedback position, caches repeat queries, and shows empty search message", async () => {
    const sword = makeRec({ beatmap_id: 3, title: "Raise My Sword", variant_id: 3, final_score: 0.7 });
    getRecommendationsMock.mockResolvedValue(
      makePage(
        [
          makeRec({ beatmap_id: 1, title: "Alpha", variant_id: 1 }),
          makeRec({ beatmap_id: 2, title: "Beta", variant_id: 2 }),
          sword,
        ],
        { recommendation_id: "rec-search" }
      )
    );
    getRecommendationPageMock.mockResolvedValueOnce(
      makePage([sword], { recommendation_id: "rec-search", positions: [2] })
    );

    const user = renderPage();
    const searchInput = screen.getByRole("searchbox", { name: "Search recommendations" });
    expect(searchInput).toBeDisabled();

    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("3 results: Alpha");
    expect(searchInput).toBeEnabled();

    await user.type(searchInput, "ralse swrd");
    expect(await screen.findByText("1 results: Raise My Sword")).toBeInTheDocument();
    expect(screen.getByText("1 of 3")).toBeInTheDocument();
    expect(getRecommendationPageMock).toHaveBeenCalledWith(
      "rec-search",
      0,
      250,
      expect.objectContaining({ query: "ralse swrd" })
    );

    await user.click(screen.getByText("open item"));
    expect(sendFeedbackMock).toHaveBeenCalledWith(expect.objectContaining({ variant_id: 3, position: 2 }));

    await user.click(screen.getByRole("button", { name: "Clear search" }));
    expect(screen.getByText("3 results: Alpha")).toBeInTheDocument();

    // Repeat query hits TanStack Query cache without another network request.
    getRecommendationPageMock.mockClear();
    await user.type(searchInput, "ralse swrd");
    expect(await screen.findByText("1 results: Raise My Sword")).toBeInTheDocument();
    expect(getRecommendationPageMock).not.toHaveBeenCalled();

    // Empty search displays helpful message.
    getRecommendationPageMock.mockResolvedValueOnce(makePage([], { recommendation_id: "rec-search", positions: [] }));
    await user.click(screen.getByRole("button", { name: "Clear search" }));
    await user.type(searchInput, "nomatch");
    expect(await screen.findByText('No recommendations match "nomatch".')).toBeInTheDocument();
    expect(screen.getByText("0 of 3")).toBeInTheDocument();
  });

  it("applies starter presets, resets via Default, saves presets from bar and modal, and deletes presets", async () => {
    getRecommendationsMock.mockResolvedValue(makePage([makeRec({ title: "Freedom Dive" })]));
    const user = renderPage();

    const defaultChip = screen.getByRole("button", { name: "Default" });
    const streamsChip = screen.getByRole("button", { name: "200+ BPM Streams" });
    expect(defaultChip).toHaveAttribute("aria-pressed", "true");

    await user.click(streamsChip);
    expect(getRecommendationsMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ player_id: 42, min_bpm: 200 }),
      expect.any(Object)
    );
    expect(streamsChip).toHaveAttribute("aria-pressed", "true");

    await user.click(defaultChip);
    expect(getRecommendationsMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ player_id: 42, min_bpm: null, mods: [] }),
      expect.any(Object)
    );

    // Save custom preset from bar and delete a starter preset with confirmation modal.
    await user.type(screen.getByLabelText("Minimum BPM"), "215");
    await user.click(screen.getByRole("button", { name: /Save filters/i }));
    await user.type(screen.getByLabelText("Preset name"), "  Speed Maps  ");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(screen.getByRole("button", { name: "Speed Maps" })).toHaveAttribute("aria-pressed", "true");

    await user.click(screen.getByRole("button", { name: "Delete preset DT Farm" }));
    const dialog = screen.getByRole("dialog");
    expect(within(dialog).getByText("Ranked")).toBeInTheDocument();
    expect(within(dialog).getByText("DT")).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.getByRole("button", { name: "DT Farm" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Delete preset DT Farm" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Delete" }));
    expect(screen.queryByRole("button", { name: "DT Farm" })).not.toBeInTheDocument();

    // Save preset from inside Advanced Settings modal.
    await user.click(screen.getByRole("button", { name: "Advanced" }));
    await user.click(screen.getByRole("button", { name: /Save as Preset/i }));
    await user.type(screen.getByLabelText("Modal preset name"), "Modal Preset");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText('Saved "Modal Preset"')).toBeInTheDocument();
    await user.click(screen.getByText("Close"));
    expect(screen.getByRole("button", { name: "Modal Preset" })).toBeInTheDocument();
  });

  it("shows a one-time dismissible .osz download hint with mirror and web fallbacks", async () => {
    getRecommendationsMock.mockResolvedValue(
      makePage([makeRec({ title: "Freedom Dive", beatmap_id: 129891, beatmapset_id: 39804 })])
    );
    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Freedom Dive");

    await user.click(screen.getByText("direct open item"));
    const hintAlert = screen.getByRole("alert");
    expect(hintAlert).toHaveTextContent(/osu\.direct/i);
    expect(within(hintAlert).getByRole("link", { name: /Try Beatconnect/i })).toHaveAttribute(
      "href",
      "https://beatconnect.io/b/39804"
    );
    expect(within(hintAlert).getByRole("link", { name: /open on osu\.ppy\.sh/i })).toHaveAttribute(
      "href",
      "https://osu.ppy.sh/b/129891"
    );

    await user.click(within(hintAlert).getByRole("button", { name: "Close alert" }));
    await user.click(screen.getByText("direct open item"));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("optimistically dismisses a card with Undo and rolls back only failed cards on rapid dismisses", async () => {
    getRecommendationsMock.mockResolvedValue(
      makePage([
        makeRec({ title: "One", artist: "A", variant_id: 201, beatmap_id: 11 }),
        makeRec({ title: "Two", artist: "B", variant_id: 202, beatmap_id: 12 }),
        makeRec({ title: "Three", artist: "C", variant_id: 203, beatmap_id: 13 }),
      ])
    );

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("3 results: One");

    // Dismiss + Undo restores card.
    await user.click(screen.getByRole("button", { name: "dismiss One" }));
    expect(screen.getByTestId("row-201")).toHaveAttribute("data-dismissing", "true");
    expect(screen.getByText(/Dismissed A - One/i)).toBeInTheDocument();
    await act(async () => { await new Promise((r) => setTimeout(r, 210)); });
    expect(screen.queryByTestId("row-201")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Undo" }));
    expect(screen.getByTestId("row-201")).toBeInTheDocument();
    expect(submitFeedbackMock).toHaveBeenCalledWith(
      expect.objectContaining({ event_type: "undo_dismiss", variant_id: 201, position: 0 })
    );

    // Rapid dismiss where only variant 202 fails rolls back only 202.
    submitFeedbackMock.mockImplementation(async (payload) => {
      if (payload.variant_id === 202) throw new Error("Server error 500");
    });
    await user.click(screen.getByRole("button", { name: "dismiss One" }));
    await user.click(screen.getByRole("button", { name: "dismiss Two" }));
    await user.click(screen.getByRole("button", { name: "dismiss Three" }));
    await act(async () => { await new Promise((r) => setTimeout(r, 220)); });

    expect(screen.queryByTestId("row-201")).not.toBeInTheDocument();
    expect(screen.getByTestId("row-202")).toBeInTheDocument();
    expect(screen.queryByTestId("row-203")).not.toBeInTheDocument();
    expect(screen.getByText(/Couldn't dismiss B - Two\. Restored to list\./i)).toBeInTheDocument();
  });

  it("focuses search on '/' shortcut and shows/auto-hides score breakdown on row select", async () => {
    getRecommendationsMock.mockResolvedValue(
      makePage([
        makeRec({
          artist: "xi",
          title: "Freedom Dive",
          version: "Four Dimensions",
          final_score: 0.9123,
          content_similarity: 0.85,
          difficulty_score: 0.75,
          mod_preference: 0.65,
          classifier_score: 0.55,
        }),
      ])
    );

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1 results: Freedom Dive");

    const searchInput = screen.getByRole("searchbox", { name: "Search recommendations" });
    fireEvent.keyDown(window, { key: "/", ctrlKey: true });
    expect(searchInput).not.toHaveFocus();

    const bpmInput = screen.getByLabelText("Minimum BPM");
    bpmInput.focus();
    fireEvent.keyDown(bpmInput, { key: "/" });
    expect(searchInput).not.toHaveFocus();

    bpmInput.blur();
    fireEvent.keyDown(document.body, { key: "/" });
    expect(searchInput).toHaveFocus();

    await user.click(screen.getByText("select item"));
    expect(screen.getByText(/Breakdown for xi - Freedom Dive \[Four Dimensions\]:/)).toBeInTheDocument();
    expect(screen.getByText("0.9123")).toBeInTheDocument();

    await user.click(within(screen.getByRole("alert")).getByRole("button", { name: "Close alert" }));
    expect(screen.queryByText(/Breakdown for/)).not.toBeInTheDocument();

    vi.useFakeTimers();
    try {
      fireEvent.click(screen.getByText("select item"));
      expect(screen.getByText(/Breakdown for/)).toBeInTheDocument();
      act(() => { vi.advanceTimersByTime(6000); });
      expect(screen.queryByText(/Breakdown for/)).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it("cancels in-flight runs and handles generation/pagination/search/undo errors", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    let rejectRun: (err: Error) => void = () => {};
    getRecommendationsMock.mockImplementationOnce(
      () => new Promise((_res, rej) => { rejectRun = rej; })
    );

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await user.click(await screen.findByRole("button", { name: "Cancel" }));
    expect(cancelRecommendationMock).toHaveBeenCalledTimes(1);
    rejectRun(new DOMException("aborted", "AbortError"));

    getRecommendationsMock.mockRejectedValueOnce(new Error("Backend down"));
    await user.click(screen.getByText("Apply & Run"));
    expect(await screen.findByRole("alert")).toHaveTextContent("Backend down");
    await user.click(within(screen.getByRole("alert")).getByRole("button", { name: "Close alert" }));

    getRecommendationsMock.mockResolvedValueOnce(
      makePage([makeRec({ artist: "A", title: "Page 1 Song" })], { recommendation_id: "rec-pages", total_count: 1005 })
    );
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("1005 results: Page 1 Song");

    getRecommendationPageMock.mockResolvedValueOnce(
      makePage([makeRec({ beatmap_id: 1001, variant_id: 1001, title: "Page 2 Song" })], { total_count: 1005 })
    );
    await user.click(screen.getByText("load page 2"));
    expect(await screen.findByText("Page 2 Song")).toBeInTheDocument();

    getRecommendationPageMock.mockResolvedValueOnce(
      makePage([makeRec({ title: "Search Hit 1" })], { total_count: 1005, positions: [0] })
    );
    const searchInput = screen.getByRole("searchbox", { name: "Search recommendations" });
    await user.type(searchInput, "hit");
    expect(await screen.findByText("1005 results: Search Hit 1")).toBeInTheDocument();

    getRecommendationPageMock.mockResolvedValueOnce(
      makePage([makeRec({ beatmap_id: 1002, variant_id: 1002, title: "Search Hit Page 2" })], { total_count: 1005, positions: [1000] })
    );
    await user.click(screen.getByText("load page 2"));
    expect(await screen.findByText("Search Hit Page 2")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Clear search" }));

    getRecommendationPageMock.mockRejectedValueOnce(new Error("Search timeout"));
    await user.type(searchInput, "failquery");
    expect(await screen.findByRole("alert")).toHaveTextContent("Search timeout");

    submitFeedbackMock.mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error("Undo failed"));
    await user.click(screen.getByRole("button", { name: "dismiss Page 1 Song" }));
    await user.click(await screen.findByRole("button", { name: "Undo" }));
    expect(await screen.findByText(/Couldn't undo dismiss for A - Page 1 Song\./i)).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Close notification" }));
    await waitFor(() =>
      expect(screen.queryByText(/Couldn't undo dismiss for A - Page 1 Song\./i)).not.toBeInTheDocument()
    );
  });

  it("updates nested difficulty settings via Advanced modal, supports Find Similar and Share Filters, and auto-runs shared URLs under StrictMode", async () => {
    const fd = makeRec({ beatmap_id: 777, variant_id: 7770, artist: "xi", title: "Freedom Dive", version: "Four Dimensions", mods: "HR" });
    const sim = makeRec({ beatmap_id: 888, variant_id: 8880, artist: "Camellia", title: "Exit This Earth's Atomosphere", version: "Expert", mods: "HR", matched_source: "SEED_MAP", matched_beatmap_title: "Freedom Dive" });
    getRecommendationsMock
      .mockResolvedValueOnce(makePage([fd], { recommendation_id: "rec-init" }))
      .mockResolvedValueOnce(makePage([sim], { recommendation_id: "rec-sim" }))
      .mockResolvedValueOnce(makePage([fd], { recommendation_id: "rec-back" }));

    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);
    const user = renderPage();

    await user.click(screen.getByRole("button", { name: "Advanced" }));
    fireEvent.change(screen.getAllByLabelText("Star Rating")[0], { target: { value: "0.75" } });
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Run Recommender" }));
    expect(getRecommendationsMock).toHaveBeenCalledWith(
      expect.objectContaining({ difficulty_std_floors: expect.objectContaining({ star_rating: 0.75 }) }),
      expect.any(Object)
    );
    await screen.findByText("1 results: Freedom Dive");
    await user.click(within(screen.getByRole("dialog")).getAllByRole("button", { name: "Close" })[0]);

    await user.click(screen.getByText("find similar item"));
    await screen.findByText("1 results: Exit This Earth's Atomosphere");
    expect(getRecommendationsMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ seed_beatmap_id: "777", seed_mods: "HR" }),
      expect.any(Object)
    );

    await user.click(screen.getByRole("button", { name: "Advanced" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: /Share Filters/i }));
    expect(writeText).toHaveBeenCalledWith(expect.stringContaining("seed_beatmap_id=777"));
    await user.click(within(screen.getByRole("dialog")).getAllByRole("button", { name: "Close" })[0]);

    await user.click(screen.getByRole("button", { name: "Back to my profile" }));
    await screen.findByText("1 results: Freedom Dive");

    // Shared URL auto-run under StrictMode.
    window.history.replaceState(null, "", "/?status=ranked&mods=DT");
    getRecommendationsMock.mockImplementation(async (_settings, options) => {
      await Promise.resolve();
      if (options?.signal?.aborted) throw new DOMException("Aborted", "AbortError");
      return makePage([makeRec({ beatmap_id: 501, variant_id: 5010, title: "Shared URL Map", mods: "DT" })], { recommendation_id: "rec-url" });
    });
    try {
      renderPage(async () => {}, true);
      expect(await screen.findByText("1 results: Shared URL Map")).toBeInTheDocument();
      expect(getRecommendationsMock).toHaveBeenLastCalledWith(
        expect.objectContaining({ beatmap_statuses: ["ranked"], mods: ["DT"] }),
        expect.any(Object)
      );
    } finally {
      window.history.replaceState(null, "", "/");
    }
  });

  it("keeps onFindSimilar and onDismiss callback references stable across filter edits and row dismissals", async () => {
    getRecommendationsMock.mockResolvedValue(
      makePage([
        makeRec({ beatmap_id: 1, variant_id: 1, title: "Alpha" }),
        makeRec({ beatmap_id: 2, variant_id: 2, title: "Beta" }),
      ])
    );

    const user = renderPage();
    await user.click(screen.getByText("Apply & Run"));
    await screen.findByText("2 results: Alpha");

    const before = capturedBodyProps.at(-1)!;
    await user.type(screen.getByLabelText("Minimum BPM"), "185");
    const afterEdit = capturedBodyProps.at(-1)!;
    expect(afterEdit.onFindSimilar).toBe(before.onFindSimilar);
    expect(afterEdit.onDismiss).toBe(before.onDismiss);
    expect(afterEdit.recommendations).toBe(before.recommendations);

    await user.click(screen.getByRole("button", { name: "dismiss Alpha" }));
    const afterDismiss = capturedBodyProps.at(-1)!;
    expect(afterDismiss.onDismiss).toBe(before.onDismiss);
    expect(afterDismiss.onFindSimilar).toBe(before.onFindSimilar);
  });
});
