// Component tests for RecommendationBody (virtualized table, loading, empty, scroll reset).

import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import {
  AudioPreviewProvider,
  useAudioPreview,
} from "@/components/recommendations/AudioPreview";
import RecommendationBody, {
  type RecommendationBodyProps,
} from "@/components/recommendations/RecommendationBody";
import type { Recommendation } from "@/types/recommendation";

interface MockVirtualItem {
  index: number;
  start: number;
  end: number;
  size: number;
}

const mockVirtualizerState = {
  items: [] as MockVirtualItem[],
  totalSize: 0,
  measure: vi.fn(),
  measureElement: vi.fn(),
  scrollToOffset: vi.fn(),
};

vi.mock("@tanstack/react-virtual", () => ({
  useVirtualizer: (options: {
    count: number;
    getScrollElement: () => HTMLElement | null;
    estimateSize: () => number;
  }) => {
    options.getScrollElement();
    options.estimateSize();
    return {
      getVirtualItems: () => mockVirtualizerState.items,
      getTotalSize: () => mockVirtualizerState.totalSize,
      measure: mockVirtualizerState.measure,
      measureElement: mockVirtualizerState.measureElement,
      scrollToOffset: mockVirtualizerState.scrollToOffset,
    };
  },
}));

const ROW_A: Recommendation = {
  variant_id: 1,
  beatmap_id: 101,
  beatmapset_id: 201,
  artist: "Artist A",
  title: "Song A",
  version: "Hard",
  pp: 250,
  star_rating: 5.5,
};

const ROW_B: Recommendation = {
  variant_id: 2,
  beatmap_id: 102,
  beatmapset_id: 202,
  artist: "Artist B",
  title: "Song B",
  version: "Insane",
  pp: 350,
  star_rating: 6.2,
};

beforeEach(() => {
  mockVirtualizerState.items = [];
  mockVirtualizerState.totalSize = 0;
  mockVirtualizerState.measure.mockClear();
  mockVirtualizerState.measureElement.mockClear();
  mockVirtualizerState.scrollToOffset.mockClear();
});

function renderBody(props: Partial<RecommendationBodyProps> = {}) {
  const defaultProps: RecommendationBodyProps = {
    recommendations: [],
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
  it("shows a loading spinner while generating recommendations", () => {
    renderBody({ loading: true });

    expect(
      screen.getByText("Generating recommendations...")
    ).toBeInTheDocument();
  });

  it("shows the default empty message when totalCount is 0", () => {
    renderBody({ totalCount: 0 });

    expect(
      screen.getByText(
        "No recommendations yet. Apply some settings and run the recommender."
      )
    ).toBeInTheDocument();
  });

  it("shows a custom empty message when provided", () => {
    renderBody({
      totalCount: 0,
      emptyMessage: 'No recommendations match "freedom".',
    });

    expect(
      screen.getByText('No recommendations match "freedom".')
    ).toBeInTheDocument();
  });

  it("renders virtualized rows, loading placeholders, spacer rows, and notifies visible range", () => {
    mockVirtualizerState.items = [
      { index: 1, start: 70, end: 140, size: 70 },
      { index: 2, start: 140, end: 210, size: 70 },
      { index: 3, start: 210, end: 280, size: 70 },
    ];
    mockVirtualizerState.totalSize = 420;

    const onVisibleRangeChange = vi.fn();
    const { container } = renderBody({
      recommendations: [ROW_A, ROW_B, undefined, { ...ROW_A, variant_id: undefined, beatmap_id: 999 }],
      totalCount: 6,
      onVisibleRangeChange,
      dismissingIds: new Set([2]),
    });

    expect(onVisibleRangeChange).toHaveBeenCalledWith(1, 3);
    expect(mockVirtualizerState.measure).toHaveBeenCalled();

    // Column headers are rendered.
    expect(screen.getByText("Artist - Title")).toBeInTheDocument();
    expect(screen.getByText("Combo")).toBeInTheDocument();

    // Loaded row and placeholder row are rendered.
    expect(screen.getByText("Artist B - Song B [Insane]")).toBeInTheDocument();
    expect(screen.getByText("Loading...")).toBeInTheDocument();

    // Dismissing state is passed down.
    const rowB = container.querySelector('tr[data-index="1"]');
    expect(rowB).toHaveClass("is-dismissing");

    // Virtual track has full list height and body table is translated to the first row's offset.
    const virtualTrack = container.querySelector(
      ".recommendation-virtual-track"
    ) as HTMLDivElement;
    expect(virtualTrack.style.height).toBe("420px");
    const bodyTable = container.querySelector(
      ".recommendation-body-table"
    ) as HTMLTableElement;
    expect(bodyTable.style.transform).toBe("translate3d(0, 70px, 0)");
  });

  it("resets scrollTop to 0 when listKey changes", () => {
    mockVirtualizerState.items = [{ index: 0, start: 0, end: 70, size: 70 }];
    mockVirtualizerState.totalSize = 70;

    const props: RecommendationBodyProps = {
      recommendations: [ROW_A],
      totalCount: 1,
      onVisibleRangeChange: vi.fn(),
      loading: false,
      listKey: "rec-1:",
    };

    const { container, rerender } = render(
      <AudioPreviewProvider playlist={[ROW_A]}>
        <RecommendationBody {...props} />
      </AudioPreviewProvider>
    );

    const scrollContainer = container.querySelector(
      ".recommendation-scroll"
    ) as HTMLDivElement;
    scrollContainer.scrollTop = 250;
    expect(scrollContainer.scrollTop).toBe(250);

    rerender(
      <AudioPreviewProvider playlist={[ROW_A]}>
        <RecommendationBody {...props} listKey="rec-1:song" />
      </AudioPreviewProvider>
    );

    expect(scrollContainer.scrollTop).toBe(0);
  });

  it("adds bottom padding when the audio preview player is open", async () => {
    vi.spyOn(HTMLMediaElement.prototype, "play").mockImplementation(function (
      this: HTMLMediaElement
    ) {
      this.dispatchEvent(new Event("play"));
      return Promise.resolve();
    });
    vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => {});
    vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => {});

    mockVirtualizerState.items = [{ index: 0, start: 0, end: 70, size: 70 }];
    mockVirtualizerState.totalSize = 70;

    function TriggerPreview() {
      const { togglePreview } = useAudioPreview();
      return (
        <button type="button" onClick={() => void togglePreview(ROW_A)}>
          Open preview
        </button>
      );
    }

    const { container } = render(
      <AudioPreviewProvider playlist={[ROW_A]}>
        <TriggerPreview />
        <RecommendationBody
          recommendations={[ROW_A]}
          totalCount={1}
          onVisibleRangeChange={vi.fn()}
          loading={false}
        />
      </AudioPreviewProvider>
    );

    const scrollContainer = container.querySelector(
      ".recommendation-scroll"
    ) as HTMLDivElement;
    expect(scrollContainer.style.paddingBottom).toBe("0px");

    screen.getByRole("button", { name: "Open preview" }).click();

    await screen.findByRole("button", { name: "Close audio preview" });
    expect(scrollContainer.style.paddingBottom).toBe("5rem");
  });

  it("shows the Back to top button after scrolling down and jumps directly to offset 0 when clicked", () => {
    mockVirtualizerState.items = [{ index: 0, start: 0, end: 70, size: 70 }];
    mockVirtualizerState.totalSize = 3000;

    const { container } = renderBody({
      recommendations: [ROW_A],
      totalCount: 50,
    });

    const scrollContainer = container.querySelector(
      ".recommendation-scroll"
    ) as HTMLDivElement;

    expect(
      screen.queryByRole("button", { name: "Back to top" })
    ).not.toBeInTheDocument();

    scrollContainer.scrollTop = 1200;
    fireEvent.scroll(scrollContainer);

    const topButton = screen.getByRole("button", { name: "Back to top" });
    mockVirtualizerState.scrollToOffset.mockClear();

    fireEvent.click(topButton);

    expect(mockVirtualizerState.scrollToOffset).toHaveBeenCalledWith(0);
    expect(scrollContainer.scrollTop).toBe(0);
    expect(
      screen.queryByRole("button", { name: "Back to top" })
    ).not.toBeInTheDocument();
  });
});
