// Component tests for RecommendationBody (O(1) virtualized table, custom scrollbar,
// loading/empty states, Map-backed rows, scrub debounce, and scroll reset).

import { act, fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import {
  AudioPreviewProvider,
  useAudioPreview,
} from "@/components/recommendations/AudioPreview";
import RecommendationBody, {
  DESKTOP_ROW_HEIGHT,
  SCRUB_FETCH_DEBOUNCE_MS,
  type RecommendationBodyProps,
} from "@/components/recommendations/RecommendationBody";
import { makeRec, mockAudioPlayback, toRowMap } from "./helpers";

const ROW_A = makeRec({
  variant_id: 1,
  beatmap_id: 101,
  beatmapset_id: 201,
  artist: "Artist A",
  title: "Song A",
  version: "Hard",
  pp: 250,
  star_rating: 5.5,
});

const ROW_B = makeRec({
  variant_id: 2,
  beatmap_id: 102,
  beatmapset_id: 202,
  artist: "Artist B",
  title: "Song B",
  version: "Insane",
  pp: 350,
  star_rating: 6.2,
});

const SCROLLBAR_RECT = {
  top: 0,
  bottom: 600,
  height: 600,
  left: 0,
  right: 14,
  width: 14,
  x: 0,
  y: 0,
  toJSON: () => ({}),
};

function renderBody(props: Partial<RecommendationBodyProps> = {}) {
  const defaultProps: RecommendationBodyProps = {
    recommendations: new Map(),
    totalCount: 0,
    onVisibleRangeChange: vi.fn(),
    loading: false,
    ...props,
  };
  return {
    onVisibleRangeChange: defaultProps.onVisibleRangeChange,
    ...render(
      <AudioPreviewProvider playlist={defaultProps.recommendations}>
        <RecommendationBody {...defaultProps} />
      </AudioPreviewProvider>
    ),
  };
}

describe("RecommendationBody", () => {
  it("renders loading and empty states (default and custom message)", () => {
    const { unmount } = renderBody({ loading: true });
    expect(screen.getByText("Generating recommendations...")).toBeInTheDocument();
    unmount();

    const empty = renderBody({ totalCount: 0 });
    expect(
      screen.getByText("No recommendations yet. Apply some settings and run the recommender.")
    ).toBeInTheDocument();
    empty.unmount();

    renderBody({ totalCount: 0, emptyMessage: 'No recommendations match "freedom".' });
    expect(screen.getByText('No recommendations match "freedom".')).toBeInTheDocument();
  });

  it("renders virtualized rows from a Map store, loading placeholders, and notifies visible range", () => {
    const mapRows = toRowMap([
      ROW_A,
      ROW_B,
      undefined,
      { ...ROW_A, variant_id: undefined, beatmap_id: 999 },
    ]);
    const onVisibleRangeChange = vi.fn();
    const { container } = renderBody({
      recommendations: mapRows,
      totalCount: 6,
      onVisibleRangeChange,
      dismissingIds: new Set([2]),
    });

    expect(onVisibleRangeChange).toHaveBeenCalledWith(0, 5);
    expect(screen.getByText("Artist - Title")).toBeInTheDocument();
    expect(screen.getByText("Combo")).toBeInTheDocument();
    expect(screen.getByText("Artist B - Song B [Insane]")).toBeInTheDocument();
    expect(screen.getAllByText("Loading...").length).toBeGreaterThan(0);
    expect(container.querySelector('tr[data-index="1"]')).toHaveClass("is-dismissing");

    const virtualTrack = container.querySelector(".recommendation-virtual-track") as HTMLDivElement;
    expect(virtualTrack.style.height).toBe(`${6 * DESKTOP_ROW_HEIGHT}px`);
    const bodyTable = container.querySelector(".recommendation-body-table") as HTMLTableElement;
    expect(bodyTable.style.transform).toBe("translate3d(0, 0px, 0)");
  });

  it("resets scrollTop to 0 when listKey changes", () => {
    const rows = toRowMap([ROW_A]);
    const props: RecommendationBodyProps = {
      recommendations: rows,
      totalCount: 1,
      onVisibleRangeChange: vi.fn(),
      loading: false,
      listKey: "rec-1:",
    };
    const { container, rerender } = render(
      <AudioPreviewProvider playlist={rows}>
        <RecommendationBody {...props} />
      </AudioPreviewProvider>
    );

    const scroller = container.querySelector(".recommendation-scroll") as HTMLDivElement;
    scroller.scrollTop = 250;
    rerender(
      <AudioPreviewProvider playlist={rows}>
        <RecommendationBody {...props} listKey="rec-1:song" />
      </AudioPreviewProvider>
    );
    expect(scroller.scrollTop).toBe(0);
  });

  it("adds bottom padding when the audio preview player is open", async () => {
    mockAudioPlayback();
    const rows = toRowMap([ROW_A]);

    function TriggerPreview() {
      const { togglePreview } = useAudioPreview();
      return (
        <button type="button" onClick={() => void togglePreview(ROW_A)}>
          Open preview
        </button>
      );
    }

    const { container } = render(
      <AudioPreviewProvider playlist={rows}>
        <TriggerPreview />
        <RecommendationBody
          recommendations={rows}
          totalCount={50}
          onVisibleRangeChange={vi.fn()}
          loading={false}
        />
      </AudioPreviewProvider>
    );

    const scroller = container.querySelector(".recommendation-scroll") as HTMLDivElement;
    const scrollbar = screen.getByRole("scrollbar", { name: "Recommendations scroll position" });
    expect(scroller.style.paddingBottom).toBe("0px");
    expect(scrollbar.style.bottom).toBe("");

    screen.getByRole("button", { name: "Open preview" }).click();
    await screen.findByRole("button", { name: "Close audio preview" });
    expect(scroller.style.paddingBottom).toBe("5rem");
    expect(scrollbar.style.bottom).toBe("");
  });

  it("shows the Back to top button on tall lists and jumps to 0 on click", () => {
    const { container } = renderBody({ recommendations: toRowMap([ROW_A]), totalCount: 50 });
    const scroller = container.querySelector(".recommendation-scroll") as HTMLDivElement;

    expect(screen.getByRole("scrollbar", { name: "Recommendations scroll position" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Back to top" })).not.toBeInTheDocument();

    scroller.scrollTop = 1200;
    fireEvent.scroll(scroller);

    fireEvent.click(screen.getByRole("button", { name: "Back to top" }));
    expect(scroller.scrollTop).toBe(0);
    expect(screen.queryByRole("button", { name: "Back to top" })).not.toBeInTheDocument();
  });

  it("handles 10M-row lists in O(1) time with a capped 500,000px DOM track and live scrollbar scrubbing", () => {
    const onVisibleRangeChange = vi.fn();
    const { container } = renderBody({
      recommendations: toRowMap([ROW_A]),
      totalCount: 10_000_000,
      onVisibleRangeChange,
    });

    const virtualTrack = container.querySelector(".recommendation-virtual-track") as HTMLDivElement;
    expect(virtualTrack.style.height).toBe("500000px");

    const scrollbar = screen.getByRole("scrollbar", { name: "Recommendations scroll position" });
    vi.spyOn(scrollbar, "getBoundingClientRect").mockReturnValue(SCROLLBAR_RECT);

    fireEvent.pointerDown(scrollbar, { clientY: 300, button: 0, pointerType: "mouse" });
    expect(container.querySelector(".virtual-scrollbar-pill")).toHaveTextContent(/\/ 10,000,000/);
    const lastCall = onVisibleRangeChange.mock.calls.at(-1);
    expect(lastCall?.[0]).toBeGreaterThan(4_500_000);
    expect(lastCall?.[0]).toBeLessThan(5_500_000);

    fireEvent.pointerUp(scrollbar);
    expect(container.querySelector(".virtual-scrollbar-pill")).toBeNull();
  });

  it("debounces visible-range fetches while scrubbing and flushes immediately on pointer up", () => {
    vi.useFakeTimers();
    try {
      const onVisibleRangeChange = vi.fn();
      renderBody({ recommendations: toRowMap([ROW_A]), totalCount: 10000, onVisibleRangeChange });
      onVisibleRangeChange.mockClear();

      const scrollbar = screen.getByRole("scrollbar", { name: "Recommendations scroll position" });
      vi.spyOn(scrollbar, "getBoundingClientRect").mockReturnValue(SCROLLBAR_RECT);

      fireEvent.pointerDown(scrollbar, { clientY: 10, button: 0, pointerType: "mouse" });
      fireEvent.pointerMove(scrollbar, { clientY: 150 });
      fireEvent.pointerMove(scrollbar, { clientY: 300 });
      expect(onVisibleRangeChange).not.toHaveBeenCalled();

      act(() => {
        vi.advanceTimersByTime(SCRUB_FETCH_DEBOUNCE_MS);
      });
      expect(onVisibleRangeChange).toHaveBeenCalledTimes(1);

      fireEvent.pointerMove(scrollbar, { clientY: 450 });
      expect(onVisibleRangeChange).toHaveBeenCalledTimes(1);

      fireEvent.pointerUp(scrollbar);
      expect(onVisibleRangeChange).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });
});
