import {
  useCallback,
  useEffect,
  useId,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";
import { Button, Spinner } from "react-bootstrap";
import { ArrowUp, MusicNoteList } from "react-bootstrap-icons";

import { useTimeout } from "../../hooks/useTimerMap";
import type {
  EntityId,
  FeedbackEventType,
  Recommendation,
  RecommendationRowList,
} from "../../types/recommendation";
import { variantKeyOf } from "../../utils/recommendation";
import {
  computeProgrammaticScroll,
  computeRecenter,
  computeScrollbarShift,
  computeVisibleRange,
  getDomTrackHeight,
  isLargeScrollJump,
  MAX_DOM_SCROLL_HEIGHT,
} from "../../utils/virtualScroll";
import { useAudioPreview } from "./AudioPreview";
import RecommendationRow from "./RecommendationRow";
import VirtualScrollbar from "./VirtualScrollbar";

const COMPACT_VIEWPORT_QUERY = "(max-width: 899.98px)";
const PHONE_VIEWPORT_QUERY = "(max-width: 575.98px)";
const OVERSCAN = 10;
const DEFAULT_VIEWPORT_HEIGHT = 600;
export const SCRUB_FETCH_DEBOUNCE_MS = 90;

// Exact fixed row heights matching RecommendationRow.css for O(1) virtualization.
export const DESKTOP_ROW_HEIGHT = 67;
export const TABLET_ROW_HEIGHT = 108;
export const PHONE_ROW_HEIGHT = 122;

type ViewportTier = "desktop" | "tablet" | "phone";

const TIER_HEIGHTS: Record<ViewportTier, number> = {
  desktop: DESKTOP_ROW_HEIGHT,
  tablet: TABLET_ROW_HEIGHT,
  phone: PHONE_ROW_HEIGHT,
};

function readViewportTier(): ViewportTier {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
    return "desktop";
  }
  if (window.matchMedia(PHONE_VIEWPORT_QUERY).matches) return "phone";
  if (window.matchMedia(COMPACT_VIEWPORT_QUERY).matches) return "tablet";
  return "desktop";
}

function subscribeViewportTier(onStoreChange: () => void): () => void {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
    return () => {};
  }
  const compactMq = window.matchMedia(COMPACT_VIEWPORT_QUERY);
  const phoneMq = window.matchMedia(PHONE_VIEWPORT_QUERY);
  compactMq.addEventListener("change", onStoreChange);
  phoneMq.addEventListener("change", onStoreChange);
  return () => {
    compactMq.removeEventListener("change", onStoreChange);
    phoneMq.removeEventListener("change", onStoreChange);
  };
}

const getDomMax = (
  element: HTMLDivElement,
  domTotalHeight: number,
  viewportHeight: number
): number =>
  Math.max(
    1,
    (element.scrollHeight || domTotalHeight) -
      (element.clientHeight || viewportHeight)
  );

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

const TABLE_COLGROUP = (
  <colgroup>
    {COLUMNS.map(([column, width]) => (
      <col key={column} style={{ width }} />
    ))}
  </colgroup>
);

export interface RecommendationBodyProps {
  recommendations: RecommendationRowList;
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
  dismissingIds?: Set<EntityId>;
  emptyMessage?: string;
  listKey?: string;
}

/**
 * O(1) virtualized recommendations table with compressed scroll track,
 * custom proportional scrollbar rail, lazy page loading, and automatic scroll reset.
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
  const scrollAreaId = useId();
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const headerRef = useRef<HTMLTableElement | null>(null);
  const bodyTableRef = useRef<HTMLTableElement | null>(null);

  const scrollShiftRef = useRef(0);
  const prevDomScrollTopRef = useRef(0);
  const isScrubbingRef = useRef(false);
  const latestRangeRef = useRef<{ start: number; end: number } | null>(null);
  const { schedule: scheduleRangeNotify, clear: clearRangeNotify } = useTimeout();

  const [scrollState, setScrollState] = useState({
    virtualOffset: 0,
    scrollShift: 0,
    listKey,
  });
  const [viewportHeight, setViewportHeight] = useState(DEFAULT_VIEWPORT_HEIGHT);
  const [headerHeight, setHeaderHeight] = useState(0);
  const viewportTier = useSyncExternalStore<ViewportTier>(
    subscribeViewportTier,
    readViewportTier,
    () => "desktop"
  );

  const {
    activeKey,
    loadingKey,
    isPlaying: previewPlaying,
    playerOpen,
    togglePreview,
  } = useAudioPreview();

  const rowHeight = TIER_HEIGHTS[viewportTier];
  const virtualTotalHeight = totalCount * rowHeight;
  const domTotalHeight = getDomTrackHeight(virtualTotalHeight);
  const visibleContentHeight = Math.max(1, viewportHeight - headerHeight);
  const maxVirtualScroll = Math.max(0, virtualTotalHeight - visibleContentHeight);
  const maxDomScroll = Math.max(0, domTotalHeight - visibleContentHeight);

  // Observe only the single scroll container & sticky header (O(1)).
  useEffect(() => {
    const scroller = scrollRef.current;
    if (!scroller) return;

    const syncMetrics = () => {
      setViewportHeight(scroller.clientHeight || DEFAULT_VIEWPORT_HEIGHT);
      const hdr = headerRef.current;
      setHeaderHeight(
        hdr && getComputedStyle(hdr).display !== "none" ? hdr.offsetHeight : 0
      );
    };
    syncMetrics();

    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(syncMetrics);
    observer.observe(scroller);
    if (headerRef.current) observer.observe(headerRef.current);
    return () => observer.disconnect();
  }, [loading, totalCount, viewportTier]);

  // Reset DOM scrollTop and imperative refs whenever listKey or loading changes.
  useEffect(() => {
    if (loading) return;
    scrollShiftRef.current = 0;
    prevDomScrollTopRef.current = 0;
    if (scrollRef.current) scrollRef.current.scrollTop = 0;
  }, [listKey, loading]);

  // Synchronously updates GPU transform and DOM scrollTop in the same frame so
  // programmatic jumps and compressed-track recentering never flash or judder.
  const applyDomScroll = useCallback(
    (
      element: HTMLDivElement,
      targetVirtual: number,
      domScrollTop: number,
      scrollShift: number
    ) => {
      scrollShiftRef.current = scrollShift;
      prevDomScrollTopRef.current = domScrollTop;
      if (bodyTableRef.current) {
        const range = computeVisibleRange(
          targetVirtual,
          visibleContentHeight,
          totalCount,
          rowHeight,
          OVERSCAN
        );
        const firstStart = range ? range.startIndex * rowHeight : 0;
        bodyTableRef.current.style.transform = `translate3d(0, ${firstStart - scrollShift}px, 0)`;
      }
      element.scrollTop = domScrollTop;
      setScrollState({ virtualOffset: targetVirtual, scrollShift, listKey });
    },
    [listKey, rowHeight, totalCount, visibleContentHeight]
  );

  const scrollToVirtualOffset = useCallback(
    (targetVirtual: number) => {
      const element = scrollRef.current;
      const clampedTarget = Math.max(0, Math.min(maxVirtualScroll, targetVirtual));
      if (!element) {
        scrollShiftRef.current = 0;
        prevDomScrollTopRef.current = 0;
        setScrollState({ virtualOffset: clampedTarget, scrollShift: 0, listKey });
        return;
      }

      const domMax = getDomMax(element, domTotalHeight, viewportHeight);
      const next = computeProgrammaticScroll(
        clampedTarget,
        scrollShiftRef.current,
        domMax,
        Math.max(1, maxVirtualScroll)
      );
      applyDomScroll(element, clampedTarget, next.domScrollTop, next.scrollShift);
    },
    [applyDomScroll, domTotalHeight, listKey, maxVirtualScroll, viewportHeight]
  );

  const handleScroll = useCallback(() => {
    const element = scrollRef.current;
    if (!element) return;

    const domScrollTop = element.scrollTop;
    if (virtualTotalHeight <= MAX_DOM_SCROLL_HEIGHT) {
      scrollShiftRef.current = 0;
      prevDomScrollTopRef.current = domScrollTop;
      setScrollState({
        virtualOffset: Math.min(maxVirtualScroll, domScrollTop),
        scrollShift: 0,
        listKey,
      });
      return;
    }

    const domMax = getDomMax(element, domTotalHeight, viewportHeight);
    const virtMax = Math.max(1, maxVirtualScroll);
    const domDelta = Math.abs(domScrollTop - prevDomScrollTopRef.current);

    if (isLargeScrollJump(domDelta, element.clientHeight || viewportHeight)) {
      const nextShift = computeScrollbarShift(domScrollTop, domMax, virtMax);
      scrollShiftRef.current = nextShift;
      prevDomScrollTopRef.current = domScrollTop;
      setScrollState({
        virtualOffset: Math.min(virtMax, domScrollTop + nextShift),
        scrollShift: nextShift,
        listKey,
      });
      return;
    }

    const nextVirtual = Math.max(
      0,
      Math.min(virtMax, domScrollTop + scrollShiftRef.current)
    );
    const recentered = computeRecenter(
      nextVirtual,
      domScrollTop,
      scrollShiftRef.current,
      domMax,
      virtMax
    );
    if (recentered) {
      applyDomScroll(
        element,
        recentered.domScrollTop + recentered.scrollShift,
        recentered.domScrollTop,
        recentered.scrollShift
      );
      return;
    }

    prevDomScrollTopRef.current = domScrollTop;
    setScrollState({
      virtualOffset: nextVirtual,
      scrollShift: scrollShiftRef.current,
      listKey,
    });
  }, [
    applyDomScroll,
    domTotalHeight,
    listKey,
    maxVirtualScroll,
    viewportHeight,
    virtualTotalHeight,
  ]);

  const activeVirtualOffset =
    scrollState.listKey === listKey ? scrollState.virtualOffset : 0;
  const activeScrollShift =
    scrollState.listKey === listKey ? scrollState.scrollShift : 0;
  const clampedVirtualOffset = Math.min(activeVirtualOffset, maxVirtualScroll);
  const visibleRange = computeVisibleRange(
    clampedVirtualOffset,
    visibleContentHeight,
    totalCount,
    rowHeight,
    OVERSCAN
  );
  const firstIndex = visibleRange?.startIndex;
  const lastIndex = visibleRange?.endIndex;

  const handleScrubStateChange = useCallback(
    (scrubbing: boolean) => {
      isScrubbingRef.current = scrubbing;
      if (!scrubbing) {
        clearRangeNotify();
        const latest = latestRangeRef.current;
        if (latest) onVisibleRangeChange(latest.start, latest.end);
      }
    },
    [clearRangeNotify, onVisibleRangeChange]
  );

  // Debounce visible-range fetches briefly while dragging the VirtualScrollbar thumb.
  useEffect(() => {
    if (firstIndex === undefined || lastIndex === undefined) {
      latestRangeRef.current = null;
      clearRangeNotify();
      return;
    }
    latestRangeRef.current = { start: firstIndex, end: lastIndex };
    if (isScrubbingRef.current) {
      scheduleRangeNotify(
        () => onVisibleRangeChange(firstIndex, lastIndex),
        SCRUB_FETCH_DEBOUNCE_MS
      );
      return;
    }
    clearRangeNotify();
    onVisibleRangeChange(firstIndex, lastIndex);
  }, [
    firstIndex,
    lastIndex,
    listKey,
    onVisibleRangeChange,
    scheduleRangeNotify,
    clearRangeNotify,
  ]);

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

  const maxShift = Math.max(0, maxVirtualScroll - maxDomScroll);
  const effectiveShift =
    virtualTotalHeight <= MAX_DOM_SCROLL_HEIGHT
      ? 0
      : Math.min(activeScrollShift, maxShift);
  const topOffset = (firstIndex ?? 0) * rowHeight - effectiveShift;
  const showBackToTop = clampedVirtualOffset > 900;

  const renderedIndices: number[] = [];
  if (firstIndex !== undefined && lastIndex !== undefined) {
    for (let i = firstIndex; i <= lastIndex; i++) {
      renderedIndices.push(i);
    }
  }

  return (
    <div className="recommendation-body-wrap flex-grow-1 position-relative d-flex flex-column">
      <div
        id={scrollAreaId}
        ref={scrollRef}
        className="recommendation-scroll scrollbar-hidden flex-grow-1 position-relative"
        style={{ minHeight: 0, paddingBottom: playerOpen ? "5rem" : 0 }}
        onScroll={handleScroll}
      >
        <table
          ref={headerRef}
          className="recommendation-table recommendation-header-table table table-sm align-middle mb-0 sticky-top bg-body"
        >
          {TABLE_COLGROUP}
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
            {TABLE_COLGROUP}

            <tbody>
              {renderedIndices.map((rowIndex) => {
                const recommendation = recommendations.get(rowIndex);

                if (recommendation === undefined) {
                  return (
                    <tr
                      key={`loading-${rowIndex}`}
                      data-index={rowIndex}
                      className="recommendation-row"
                    >
                      <td
                        colSpan={COLUMNS.length}
                        className="text-center text-muted"
                        style={{ height: `${rowHeight}px` }}
                      >
                        Loading...
                      </td>
                    </tr>
                  );
                }

                const variantKey = variantKeyOf(recommendation);
                const isPlaying =
                  variantKey !== undefined &&
                  activeKey === variantKey &&
                  previewPlaying;
                const isLoading =
                  variantKey !== undefined && loadingKey === variantKey;
                return (
                  <RecommendationRow
                    key={variantKey ?? rowIndex}
                    recommendation={recommendation}
                    rowIndex={rowIndex}
                    isPlaying={isPlaying}
                    isLoading={isLoading}
                    onTogglePreview={togglePreview}
                    onSelectRecommendation={onSelectRecommendation}
                    onFeedback={onFeedback}
                    onDirectOpen={onDirectOpen}
                    onDismiss={onDismiss}
                    onFindSimilar={onFindSimilar}
                    isDismissing={
                      variantKey !== undefined &&
                      (dismissingIds?.has(variantKey) ?? false)
                    }
                  />
                );
              })}
            </tbody>
          </table>
        </div>
      </div>

      <VirtualScrollbar
        controlsId={scrollAreaId}
        virtualOffset={clampedVirtualOffset}
        viewportHeight={visibleContentHeight}
        virtualTotalHeight={virtualTotalHeight}
        totalCount={totalCount}
        rowHeight={rowHeight}
        topInsetPx={headerHeight}
        onScrollToOffset={scrollToVirtualOffset}
        onScrubStateChange={handleScrubStateChange}
      />

      {showBackToTop && (
        <Button
          type="button"
          size="sm"
          variant="dark"
          className="recommendation-scroll-top-btn border border-secondary-subtle shadow-sm d-inline-flex align-items-center gap-1"
          aria-label="Back to top"
          title="Back to top"
          onClick={() => scrollToVirtualOffset(0)}
        >
          <ArrowUp size={13} aria-hidden="true" />
          <span>Top</span>
        </Button>
      )}
    </div>
  );
}

export default RecommendationBody;
