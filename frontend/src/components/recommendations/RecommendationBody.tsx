import { useEffect, useRef } from "react";
import { Alert, Spinner } from "react-bootstrap";
import { useVirtualizer } from "@tanstack/react-virtual";
import { variantKeyOf } from "../../hooks/useRecommendationResults";
import type {
  FeedbackEventType,
  Recommendation,
  VariantKey,
} from "../../types/recommendation";
import { useAudioPreview } from "./AudioPreview";
import RecommendationRow from "./RecommendationRow";

const COLUMNS = [
  "Artist - Title",
  "PP",
  "Mods",
  "Stars",
  "BPM",
  "CS",
  "AR",
  "OD",
  "Length",
  "Combo",
] as const;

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
  dismissingIds,
  emptyMessage = "No recommendations yet. Apply some settings and run the recommender.",
  listKey = "",
}: Readonly<RecommendationBodyProps>) {
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const { playerOpen } = useAudioPreview();

  // The React Compiler cannot optimize TanStack Virtual. This project does not
  // use the React Compiler, so the warning does not apply.
  // eslint-disable-next-line react-hooks/incompatible-library
  const rowVirtualizer = useVirtualizer({
    count: totalCount,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 10,
  });

  useEffect(() => {
    rowVirtualizer.measure();
  }, [rowVirtualizer, totalCount]);

  useEffect(() => {
    if (scrollRef.current) {
      scrollRef.current.scrollTop = 0;
    }
  }, [listKey]);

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
      <div className="flex-grow-1 d-flex flex-column pt-2">
        <Alert variant="secondary" className="mb-0">
          {emptyMessage}
        </Alert>
      </div>
    );
  }

  const topPadding = firstRow?.start ?? 0;
  const bottomPadding = lastRow
    ? rowVirtualizer.getTotalSize() - lastRow.end
    : 0;

  return (
    <div
      ref={scrollRef}
      className="recommendation-scroll flex-grow-1 position-relative"
      // minHeight: 0 overrides flex items' default min-height: auto so the container
      // can shrink and scroll inside the viewport; extra bottom padding clears the audio bar.
      style={{ minHeight: 0, paddingBottom: playerOpen ? "5rem" : 0 }}
    >
      <div className="w-100">
        <table className="recommendation-table table table-hover table-sm align-middle mb-0">
          <thead className="sticky-top bg-body">
            <tr>
              {COLUMNS.map((column) => (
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
                    ref={(node) => {
                      rowVirtualizer.measureElement(node);
                    }}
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
              return (
                <RecommendationRow
                  key={variantKey ?? virtualRow.index}
                  recommendation={recommendation}
                  onSelectRecommendation={onSelectRecommendation}
                  onFeedback={onFeedback}
                  onDirectOpen={onDirectOpen}
                  onDismiss={onDismiss}
                  isDismissing={
                    variantKey !== undefined &&
                    (dismissingIds?.has(variantKey) ?? false)
                  }
                  virtualRow={virtualRow}
                  rowVirtualizer={rowVirtualizer}
                />
              );
            })}

            {bottomPadding > 0 && <SpacerRow height={bottomPadding} />}
          </tbody>
        </table>
      </div>
    </div>
  );
}

export default RecommendationBody;
