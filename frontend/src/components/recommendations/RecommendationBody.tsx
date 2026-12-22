import { useCallback, useEffect, useRef, useState } from "react";
import { Button, Spinner } from "react-bootstrap";
import { ArrowUp, MusicNoteList } from "react-bootstrap-icons";
import { useVirtualizer, type Virtualizer } from "@tanstack/react-virtual";
import { variantKeyOf } from "../../hooks/useRecommendationResults";
import type {
  FeedbackEventType,
  Recommendation,
  VariantKey,
} from "../../types/recommendation";
import {
  computeProgrammaticScroll,
  computeRecenter,
  computeScrollbarShift,
  getDomTrackHeight,
  MAX_DOM_SCROLL_HEIGHT,
  SCROLLBAR_ZONE_PX,
} from "../../utils/virtualScroll";
import { previewKeyOf, useAudioPreview } from "./AudioPreview";
import { MemoizedRecommendationRow } from "./RecommendationRow";

const COMPACT_VIEWPORT_QUERY = "(max-width: 899.98px)";
const DIRECT_INPUT_WINDOW_MS = 500;

function readIsCompactViewport(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof window.matchMedia === "function" &&
    window.matchMedia(COMPACT_VIEWPORT_QUERY).matches
  );
}

const COLUMNS: ReadonlyArray<readonly [string, string]> = [
  ["Artist - Title", "52%"],
  ["PP", "5.5%"],
  ["Mods", "6%"],
  ["Stars", "5.5%"],
  ["BPM", "5.5%"],
  ["CS", "4.5%"],
  ["AR", "4.5%"],
  ["OD", "4.5%"],
  ["Length", "5.5%"],
  ["Combo", "6.5%"],
];

// Exact height of a single-line desktop row (58px cover + 8px table-sm padding + 1px border),
// so single-line rows measure delta === 0 and skip TanStack Virtual re-measurement work.
const ROW_HEIGHT = 67;

export interface RecommendationBodyProps {
  recommendations: Array<Recommendation | undefined>;
  totalCount: number;
  onVisibleRangeChange: (startIndex: number, endIndex: number) => void;
  loading: boolean;
  onSelectRecommendation?: (recommendation: Recommendation) => void;
  onFeedback?: (
    eventType: FeedbackEventType,
    recommendation: Recommendation
  ) => void;
  onDirectOpen?: (recommendation: Recommendation) => void;
  onDismiss?: (recommendation: Recommendation) => void;
  onFindSimilar?: (recommendation: Recommendation) => void;
  onRunRecommendations?: () => void;
  dismissingIds?: Set<VariantKey>;
  emptyMessage?: string;
  listKey?: string;
}

/**
 * Virtualized recommendations table with lazy page loading, empty/loading states,
 * and automatic scroll reset when the active result list changes.
 */
function RecommendationBody({
  recommendations,
  totalCount,
  onVisibleRangeChange,
  loading,
  onSelectRecommendation,
  onFeedback,
  onDirectOpen,
  onDismiss,
  onFindSimilar,
  onRunRecommendations,
  dismissingIds,
  emptyMessage = "No recommendations yet. Apply some settings and run the recommender.",
  listKey = "",
}: Readonly<RecommendationBodyProps>) {
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const bodyTableRef = useRef<HTMLTableElement | null>(null);
  const scrollShiftRef = useRef(0);
  const firstRowStartRef = useRef(0);
  const [showBackToTop, setShowBackToTop] = useState(false);
  const [isCompactViewport, setIsCompactViewport] = useState(
    readIsCompactViewport
  );
  const {
    activeKey,
    loadingKey,
    isPlaying: previewPlaying,
    playerOpen,
    togglePreview,
  } = useAudioPreview();

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
      return;
    }
    const mediaQuery = window.matchMedia(COMPACT_VIEWPORT_QUERY);
    const onChange = (event: MediaQueryListEvent) => {
      setIsCompactViewport(event.matches);
    };
    mediaQuery.addEventListener("change", onChange);
    return () => mediaQuery.removeEventListener("change", onChange);
  }, []);

  const observeCompressedOffset = useCallback(
    (
      instance: Virtualizer<HTMLDivElement, Element>,
      cb: (offset: number, isScrolling: boolean) => void
    ) => {
      const element = instance.scrollElement;
      if (!element) {
        return;
      }

      let prevDomScrollTop = element.scrollTop;
      let isScrollbarDrag = false;
      let lastDirectInputMs = 0;
      let scrollEndTimer: ReturnType<typeof setTimeout> | null = null;

      const markDirectInput = () => {
        isScrollbarDrag = false;
        lastDirectInputMs = performance.now();
      };

      const onPointerDown = (e: PointerEvent) => {
        const rect = element.getBoundingClientRect();
        const scrollbarZone = Math.max(
          element.offsetWidth - element.clientWidth,
          SCROLLBAR_ZONE_PX
        );
        if (e.clientX - rect.left >= element.offsetWidth - scrollbarZone) {
          isScrollbarDrag = true;
          lastDirectInputMs = 0;
        }
      };

      const onPointerUp = () => {
        isScrollbarDrag = false;
      };

      const readVirtualOffset = (): number => {
        const virtualTotalHeight = instance.getTotalSize();
        const domTotalHeight = getDomTrackHeight(virtualTotalHeight);
        const domScrollTop = element.scrollTop;

        if (virtualTotalHeight <= MAX_DOM_SCROLL_HEIGHT) {
          scrollShiftRef.current = 0;
          prevDomScrollTop = domScrollTop;
          return domScrollTop;
        }

        const viewportHeight = element.clientHeight || 1;
        const maxDomScroll = Math.max(1, domTotalHeight - viewportHeight);
        const maxVirtualScroll = Math.max(1, virtualTotalHeight - viewportHeight);
        const domDelta = Math.abs(domScrollTop - prevDomScrollTop);
        const isDirectInput =
          !isScrollbarDrag &&
          performance.now() - lastDirectInputMs < DIRECT_INPUT_WINDOW_MS;
        const isLargeJump =
          !isDirectInput && domDelta > Math.max(viewportHeight, 1500);

        if (isScrollbarDrag || isLargeJump) {
          scrollShiftRef.current = computeScrollbarShift(
            domScrollTop,
            maxDomScroll,
            maxVirtualScroll
          );
          prevDomScrollTop = domScrollTop;
          return domScrollTop + scrollShiftRef.current;
        }

        const virtualOffset = Math.max(
          0,
          Math.min(maxVirtualScroll, domScrollTop + scrollShiftRef.current)
        );
        const recentered = computeRecenter(
          virtualOffset,
          domScrollTop,
          scrollShiftRef.current,
          maxDomScroll,
          maxVirtualScroll
        );

        if (recentered) {
          scrollShiftRef.current = recentered.scrollShift;
          prevDomScrollTop = recentered.domScrollTop;
          // Update the DOM transform synchronously in the same turn as scrollTop
          // so re-centering paints cleanly without a single-frame jump.
          if (bodyTableRef.current) {
            const syncTop = firstRowStartRef.current - recentered.scrollShift;
            bodyTableRef.current.style.transform = `translate3d(0, ${syncTop}px, 0)`;
          }
          element.scrollTop = recentered.domScrollTop;
          return recentered.domScrollTop + recentered.scrollShift;
        }

        prevDomScrollTop = domScrollTop;
        return virtualOffset;
      };

      const onScroll = () => {
        const offset = readVirtualOffset();
        if (scrollEndTimer !== null) {
          clearTimeout(scrollEndTimer);
        }
        scrollEndTimer = setTimeout(() => {
          scrollEndTimer = null;
          cb(readVirtualOffset(), false);
        }, instance.options.isScrollingResetDelay);
        cb(offset, true);
      };

      element.addEventListener("scroll", onScroll, { passive: true });
      element.addEventListener("wheel", markDirectInput, { passive: true });
      element.addEventListener("touchstart", markDirectInput, { passive: true });
      element.addEventListener("touchmove", markDirectInput, { passive: true });
      element.addEventListener("keydown", markDirectInput, { passive: true });
      element.addEventListener("pointerdown", onPointerDown, { passive: true });
      window.addEventListener("pointerup", onPointerUp, { passive: true });

      return () => {
        element.removeEventListener("scroll", onScroll);
        element.removeEventListener("wheel", markDirectInput);
        element.removeEventListener("touchstart", markDirectInput);
        element.removeEventListener("touchmove", markDirectInput);
        element.removeEventListener("keydown", markDirectInput);
        element.removeEventListener("pointerdown", onPointerDown);
        window.removeEventListener("pointerup", onPointerUp);
        if (scrollEndTimer !== null) {
          clearTimeout(scrollEndTimer);
        }
      };
    },
    []
  );

  const compressedElementScroll = useCallback(
    (
      offset: number,
      { adjustments = 0, behavior }: { adjustments?: number; behavior?: ScrollBehavior },
      instance: Virtualizer<HTMLDivElement, Element>
    ) => {
      const element = instance.scrollElement;
      if (!element) {
        return;
      }
      const virtualTotalHeight = instance.getTotalSize();
      const domTotalHeight = getDomTrackHeight(virtualTotalHeight);
      const viewportHeight = element.clientHeight || 1;
      const maxDomScroll = Math.max(1, domTotalHeight - viewportHeight);
      const maxVirtualScroll = Math.max(1, virtualTotalHeight - viewportHeight);

      const next = computeProgrammaticScroll(
        offset + adjustments,
        scrollShiftRef.current,
        maxDomScroll,
        maxVirtualScroll
      );
      scrollShiftRef.current = next.scrollShift;
      element.scrollTo?.({ top: next.domScrollTop, behavior });
    },
    []
  );

  // The React Compiler cannot optimize TanStack Virtual. This project does not
  // use the React Compiler, so the warning does not apply.
  // eslint-disable-next-line react-hooks/incompatible-library
  const rowVirtualizer = useVirtualizer({
    count: totalCount,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 10,
    useFlushSync: false,
    observeElementOffset: observeCompressedOffset,
    scrollToFn: compressedElementScroll,
  });

  const measureRow = useCallback(
    (node: HTMLTableRowElement | null) => {
      rowVirtualizer.measureElement(node);
    },
    [rowVirtualizer]
  );

  useEffect(() => {
    rowVirtualizer.measure();
  }, [rowVirtualizer, totalCount, isCompactViewport]);

  useEffect(() => {
    if (!loading) {
      scrollShiftRef.current = 0;
      rowVirtualizer.scrollToOffset?.(0);
      if (scrollRef.current) {
        scrollRef.current.scrollTop = 0;
      }
    }
  }, [listKey, loading, rowVirtualizer]);

  const virtualRows = rowVirtualizer.getVirtualItems();
  const firstRow = virtualRows[0];
  const lastRow = virtualRows.at(-1);
  const firstIndex = firstRow?.index;
  const lastIndex = lastRow?.index;

  // When rows after the first page scroll into view, fetch them from the server.
  useEffect(() => {
    if (firstIndex !== undefined && lastIndex !== undefined) {
      onVisibleRangeChange(firstIndex, lastIndex);
    }
  }, [firstIndex, lastIndex, onVisibleRangeChange]);

  if (loading) {
    return (
      <div
        className="d-flex flex-column align-items-center justify-content-center flex-grow-1"
        style={{ minHeight: 0 }}
      >
        <Spinner animation="border" />
        <div className="mt-3 text-muted">Generating recommendations...</div>
      </div>
    );
  }

  if (totalCount === 0) {
    return (
      <div className="flex-grow-1 d-flex flex-column align-items-center justify-content-center text-center px-3">
        <MusicNoteList
          size={32}
          className="text-body-secondary mb-2 opacity-75"
          aria-hidden="true"
        />
        <p className="text-body-secondary mb-3" style={{ maxWidth: "28rem" }}>
          {emptyMessage}
        </p>
        {onRunRecommendations && (
          <Button
            type="button"
            variant="primary"
            size="sm"
            onClick={onRunRecommendations}
          >
            Get Recommendations
          </Button>
        )}
      </div>
    );
  }

  const virtualTotalHeight = rowVirtualizer.getTotalSize();
  const domTotalHeight = getDomTrackHeight(virtualTotalHeight);
  const maxShift = Math.max(0, virtualTotalHeight - domTotalHeight);
  const effectiveShift =
    virtualTotalHeight <= MAX_DOM_SCROLL_HEIGHT
      ? 0
      : Math.min(scrollShiftRef.current, maxShift);
  const firstRowStart = firstRow?.start ?? 0;
  firstRowStartRef.current = firstRowStart;
  const topOffset = firstRowStart - effectiveShift;
  // On desktop (>= 900px), rows have a fixed 67px height so skipping ResizeObserver
  // measurement avoids per-row array copies and scrollTop write-backs during scrolling.
  const activeMeasureRef = isCompactViewport ? measureRow : undefined;

  return (
    <div className="recommendation-body-wrap flex-grow-1 position-relative d-flex flex-column">
      <div
        ref={scrollRef}
        className="recommendation-scroll flex-grow-1 position-relative"
        // minHeight: 0 overrides flex items' default min-height: auto so the container
        // can shrink and scroll inside the viewport; extra bottom padding clears the audio bar.
        style={{ minHeight: 0, paddingBottom: playerOpen ? "5rem" : 0 }}
        onScroll={(e) => {
          const next = e.currentTarget.scrollTop + scrollShiftRef.current > 900;
          if (next !== showBackToTop) {
            setShowBackToTop(next);
          }
        }}
      >
        {/* Separate sticky header table sharing the exact colgroup widths so the
            virtualized body table can move via GPU translate3d inside a capped-height
            track (preventing float32 scroll judder and browser max-height clamping). */}
        <table className="recommendation-table recommendation-header-table table table-sm align-middle mb-0 sticky-top bg-body">
          <colgroup>
            {COLUMNS.map(([column, width]) => (
              <col key={column} style={{ width }} />
            ))}
          </colgroup>
          <thead>
            <tr>
              {COLUMNS.map(([column]) => (
                <th key={column} className="text-center">
                  {column}
                </th>
              ))}
            </tr>
          </thead>
        </table>

        <div
          className="recommendation-virtual-track position-relative w-100"
          style={{ height: `${domTotalHeight}px` }}
        >
          <table
            ref={bodyTableRef}
            className="recommendation-table recommendation-body-table table table-hover table-sm align-middle mb-0"
            style={{ transform: `translate3d(0, ${topOffset}px, 0)` }}
          >
            <colgroup>
              {COLUMNS.map(([column, width]) => (
                <col key={column} style={{ width }} />
              ))}
            </colgroup>

            <tbody>
              {virtualRows.map((virtualRow) => {
                const recommendation = recommendations[virtualRow.index];

                if (recommendation === undefined) {
                  return (
                    <tr
                      key={`loading-${virtualRow.index}`}
                      data-index={virtualRow.index}
                      ref={activeMeasureRef}
                    >
                      <td
                        colSpan={COLUMNS.length}
                        className="text-center text-muted"
                        style={{ height: `${ROW_HEIGHT}px` }}
                      >
                        Loading...
                      </td>
                    </tr>
                  );
                }

                const variantKey = variantKeyOf(recommendation);
                const previewKey = previewKeyOf(recommendation);
                const isPlaying =
                  previewKey !== undefined &&
                  activeKey === previewKey &&
                  previewPlaying;
                const isLoading =
                  previewKey !== undefined && loadingKey === previewKey;
                return (
                  <MemoizedRecommendationRow
                    key={variantKey ?? virtualRow.index}
                    recommendation={recommendation}
                    onSelectRecommendation={onSelectRecommendation}
                    onFeedback={onFeedback}
                    onDirectOpen={onDirectOpen}
                    onDismiss={onDismiss}
                    onFindSimilar={onFindSimilar}
                    isDismissing={
                      variantKey !== undefined &&
                      (dismissingIds?.has(variantKey) ?? false)
                    }
                    isPlaying={isPlaying}
                    isLoading={isLoading}
                    onTogglePreview={togglePreview}
                    rowIndex={virtualRow.index}
                    measureRef={activeMeasureRef}
                  />
                );
              })}
            </tbody>
          </table>
        </div>
      </div>

      {showBackToTop && (
        <Button
          type="button"
          size="sm"
          variant="dark"
          className="recommendation-scroll-top-btn border border-secondary-subtle shadow-sm d-inline-flex align-items-center gap-1"
          aria-label="Back to top"
          title="Back to top"
          onClick={() => {
            scrollShiftRef.current = 0;
            rowVirtualizer.scrollToOffset?.(0);
            if (scrollRef.current) {
              scrollRef.current.scrollTop = 0;
            }
            setShowBackToTop(false);
          }}
        >
          <ArrowUp size={13} aria-hidden="true" />
          <span>Top</span>
        </Button>
      )}
    </div>
  );
}

export default RecommendationBody;
