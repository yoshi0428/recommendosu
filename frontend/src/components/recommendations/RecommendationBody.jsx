import { useEffect, useRef } from "react";
import { Alert, Spinner } from "react-bootstrap";
import { useVirtualizer } from "@tanstack/react-virtual";
import RecommendationRow from "./RecommendationRow";
import { useAudioPreview } from "./AudioPreview";
import { variantKeyOf } from "../../hooks/useRecommendationResults";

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
];

// The estimated height of a row in pixels, before the table measures it.
const ROW_HEIGHT = 70;

// Uses a full-width colSpan spacer row instead of CSS transforms or padding on <tbody>
// so sticky <thead> cells and column widths remain aligned under native table layout.
function SpacerRow({ height }) {
  return (
    <tr>
      <td
        colSpan={COLUMNS.length}
        style={{ height: `${height}px`, padding: 0, border: 0 }}
      />
    </tr>
  );
}

/**
 * Virtualized recommendations table with lazy page loading, empty/loading states,
 * and automatic scroll reset when the active result list changes.
 *
 * @param {object} props
 * @param {Array<object | undefined>} props.recommendations - Sparse array of loaded recommendation rows.
 * @param {number} props.totalCount - Total number of rows in the active list or search result.
 * @param {(startIndex: number, endIndex: number) => void} props.onVisibleRangeChange - Called when the visible window shifts to trigger page fetches.
 * @param {boolean} props.loading - Whether a new recommendation run is currently executing.
 * @param {(recommendation: object) => void} [props.onSelectRecommendation] - Invoked when a user clicks a row to inspect its score breakdown.
 * @param {(eventType: string, recommendation: object) => void} [props.onFeedback] - Telemetry callback forwarded to each row.
 * @param {(recommendation: object) => void} [props.onDirectOpen] - Invoked when a user clicks a row's `osu://` direct client link.
 * @param {string} [props.emptyMessage] - Message displayed when `totalCount` is 0.
 * @param {string} [props.listKey=""] - Composite key whose change resets scroll position to the top.
 * @returns {import("react").JSX.Element} Virtualized table, loading indicator, or empty-state alert.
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
}) {
  const scrollRef = useRef(null);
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
    if (firstIndex !== undefined) {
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
      className="recommendation-scroll flex-grow-1 overflow-auto position-relative"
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
                    ref={rowVirtualizer.measureElement}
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
                  isDismissing={dismissingIds?.has(variantKey) ?? false}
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
