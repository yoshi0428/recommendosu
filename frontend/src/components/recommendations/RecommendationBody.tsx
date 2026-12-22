import { useCallback, useEffect, useRef, useState } from "react";
import { Button, Spinner } from "react-bootstrap";
import { ArrowUp, MusicNoteList } from "react-bootstrap-icons";
import { useVirtualizer } from "@tanstack/react-virtual";
import { variantKeyOf } from "../../hooks/useRecommendationResults";
import type {
  FeedbackEventType,
  Recommendation,
  VariantKey,
} from "../../types/recommendation";
import { previewKeyOf, useAudioPreview } from "./AudioPreview";
import { MemoizedRecommendationRow } from "./RecommendationRow";

const COLUMNS: ReadonlyArray<readonly [string, string]> = [
  ["Artist - Title", "40%"],
  ["PP", "7%"],
  ["Mods", "7.5%"],
  ["Stars", "6.5%"],
  ["BPM", "6.5%"],
  ["CS", "5.5%"],
  ["AR", "5.5%"],
  ["OD", "5.5%"],
  ["Length", "7.5%"],
  ["Combo", "8.5%"],
];

// The estimated height of a row in pixels, before the table measures it.
const ROW_HEIGHT = 70;

// Uses a full-width colSpan spacer row instead of CSS transforms or padding on <tbody>
// so sticky <thead> cells and column widths remain aligned under native table layout.
function SpacerRow({ height }: Readonly<{ height: number }>) {
  return (
    <tr>
      <td
        colSpan={COLUMNS.length}
        style={{ height: `${height}px`, padding: 0, border: 0 }}
      />
    </tr>
  );
}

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
  const [showBackToTop, setShowBackToTop] = useState(false);
  const {
    activeKey,
    loadingKey,
    isPlaying: previewPlaying,
    playerOpen,
    togglePreview,
  } = useAudioPreview();

  // The React Compiler cannot optimize TanStack Virtual. This project does not
  // use the React Compiler, so the warning does not apply.
  // eslint-disable-next-line react-hooks/incompatible-library
  const rowVirtualizer = useVirtualizer({
    count: totalCount,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 6,
  });

  const measureRow = useCallback(
    (node: HTMLTableRowElement | null) => {
      rowVirtualizer.measureElement(node);
    },
    [rowVirtualizer]
  );

  useEffect(() => {
    rowVirtualizer.measure();
  }, [rowVirtualizer, totalCount]);

  useEffect(() => {
    if (!loading) {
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

  const topPadding = firstRow?.start ?? 0;
  const bottomPadding = lastRow
    ? rowVirtualizer.getTotalSize() - lastRow.end
    : 0;

  return (
    <div className="recommendation-body-wrap flex-grow-1 position-relative d-flex flex-column">
      <div
        ref={scrollRef}
        className="recommendation-scroll flex-grow-1 position-relative"
        // minHeight: 0 overrides flex items' default min-height: auto so the container
        // can shrink and scroll inside the viewport; extra bottom padding clears the audio bar.
        style={{ minHeight: 0, paddingBottom: playerOpen ? "5rem" : 0 }}
        onScroll={(e) => {
          const next = e.currentTarget.scrollTop > 900;
          if (next !== showBackToTop) {
            setShowBackToTop(next);
          }
        }}
      >
      <div className="w-100">
        <table className="recommendation-table table table-hover table-sm align-middle mb-0">
          <colgroup>
            {COLUMNS.map(([column, width]) => (
              <col key={column} style={{ width }} />
            ))}
          </colgroup>
          <thead className="sticky-top bg-body">
            <tr>
              {COLUMNS.map(([column]) => (
                <th key={column} className="text-center">
                  {column}
                </th>
              ))}
            </tr>
          </thead>

          <tbody>
            {topPadding > 0 && <SpacerRow height={topPadding} />}

            {virtualRows.map((virtualRow) => {
              const recommendation = recommendations[virtualRow.index];

              if (recommendation === undefined) {
                return (
                  <tr
                    key={`loading-${virtualRow.index}`}
                    data-index={virtualRow.index}
                    ref={measureRow}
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
                  deferCover={Boolean(rowVirtualizer.isScrolling)}
                  isPlaying={isPlaying}
                  isLoading={isLoading}
                  onTogglePreview={togglePreview}
                  rowIndex={virtualRow.index}
                  measureRef={measureRow}
                />
              );
            })}

            {bottomPadding > 0 && <SpacerRow height={bottomPadding} />}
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
            scrollRef.current?.scrollTo({ top: 0, behavior: "smooth" });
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
