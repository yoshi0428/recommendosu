import { Form, Spinner } from "react-bootstrap";
import { Search, X } from "react-bootstrap-icons";

import "./RecommendationSearchBar.css";

/**
 * Combined results toolbar containing the search input, filter preset bar, and
 * live match count. On tablet/desktop (`>= 768px`), all three sit on one row
 * (`[Search] [Presets] [Count]`); on mobile (`< 768px`), presets stay visible
 * as a single-row scrollable strip while search expands via the header toggle.
 *
 * @param {object} props
 * @param {boolean} [props.disabled=false] - Disables search input before results exist or while loading.
 * @param {import("react").ReactNode} [props.presetsBar] - Optional filter preset bar element.
 * @param {string} props.query - Current search input text.
 * @param {(nextQuery: string) => void} props.onChange - Called when the input value changes.
 * @param {() => void} props.onClear - Clears the query and restores unfiltered results.
 * @param {() => void} [props.onCloseMobile] - Collapses the search bar on mobile screens.
 * @param {boolean} props.mobileOpen - Whether the mobile search drawer is explicitly opened.
 * @param {import("react").RefObject<HTMLInputElement | null>} [props.inputRef] - Ref forwarded to the search input for programmatic focus.
 * @param {number} props.totalCount - Total number of recommendations in the current run.
 * @param {number} props.filteredCount - Number of recommendations matching the active search.
 * @param {boolean} props.isFiltered - Whether filtered search results are currently displayed.
 * @param {boolean} props.searching - Whether a debounced search request is in flight.
 * @returns {import("react").JSX.Element} Unified results toolbar.
 */
function RecommendationSearchBar({
  disabled = false,
  presetsBar = null,
  query,
  onChange,
  onClear,
  onCloseMobile,
  mobileOpen,
  inputRef,
  totalCount,
  filteredCount,
  isFiltered,
  searching,
}) {
  const resultLabel = totalCount === 1 ? "result" : "results";
  const countText = isFiltered
    ? `${filteredCount.toLocaleString()} of ${totalCount.toLocaleString()}`
    : `${totalCount.toLocaleString()} ${resultLabel}`;

  // Two-step Escape: clear an active query first while keeping focus for quick re-entry,
  // then blur and dismiss the mobile bar on a second press when already empty.
  const handleKeyDown = (e) => {
    if (e.key !== "Escape") {
      return;
    }

    if (query) {
      e.preventDefault();
      onClear();
    } else {
      e.currentTarget.blur();
      onCloseMobile?.();
    }
  };

  return (
    <div className="recommendation-search-bar flex-shrink-0 border-bottom">
      <div
        className={`recommendation-search-row${
          mobileOpen || query ? " mobile-open" : ""
        }`}
      >
        <div className="recommendation-search-input-wrap position-relative flex-grow-1">
          <span
            className="recommendation-search-icon position-absolute top-50 translate-middle-y d-inline-flex align-items-center text-body-secondary"
            aria-hidden="true"
          >
            {searching ? (
              <Spinner animation="border" size="sm" className="recommendation-search-spinner" />
            ) : (
              <Search size={14} />
            )}
          </span>

          <Form.Control
            ref={inputRef}
            type="search"
            size="sm"
            value={query}
            disabled={disabled}
            onChange={(e) => onChange(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder="Search artist, title, difficulty, or mapper..."
            aria-label="Search recommendations"
            className="recommendation-search-input"
            autoComplete="off"
            spellCheck={false}
          />

          {query && !disabled && (
            <button
              type="button"
              className="recommendation-search-clear btn btn-sm position-absolute top-50 end-0 translate-middle-y d-inline-flex align-items-center justify-content-center"
              onClick={() => {
                onClear();
                inputRef?.current?.focus();
              }}
              aria-label="Clear search"
              title="Clear search"
            >
              <X size={16} />
            </button>
          )}
        </div>

        <span className="recommendation-search-count small text-body-secondary text-nowrap">
          {countText}
        </span>
      </div>

      {presetsBar && (
        <div className="recommendation-presets-slot">{presetsBar}</div>
      )}
    </div>
  );
}

export default RecommendationSearchBar;
