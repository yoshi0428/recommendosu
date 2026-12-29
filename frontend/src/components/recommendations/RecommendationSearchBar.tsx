import type { KeyboardEvent, ReactNode, RefObject } from "react";
import { Form, Spinner } from "react-bootstrap";
import { Search, X } from "react-bootstrap-icons";

import "./RecommendationToolbar.css";

export interface RecommendationSearchBarProps {
  disabled?: boolean;
  presetsBar?: ReactNode;
  query: string;
  onChange: (nextQuery: string) => void;
  onClear: () => void;
  inputRef?: RefObject<HTMLInputElement | null>;
  totalCount: number;
  filteredCount: number;
  isFiltered: boolean;
  searching: boolean;
}

/**
 * Combined results toolbar containing the search input, filter preset bar, and
 * live match count. On tablet/desktop (`>= 768px`), all three sit on one row
 * (`[Search] [Presets] [Count]`); on mobile (`< 768px`), presets stay visible
 * as a single-row scrollable strip beneath the search row.
 */
function RecommendationSearchBar({
  disabled = false,
  presetsBar = null,
  query,
  onChange,
  onClear,
  inputRef,
  totalCount,
  filteredCount,
  isFiltered,
  searching,
}: Readonly<RecommendationSearchBarProps>) {
  const resultLabel = totalCount === 1 ? "result" : "results";
  const countText = isFiltered
    ? `${filteredCount.toLocaleString()} of ${totalCount.toLocaleString()}`
    : `${totalCount.toLocaleString()} ${resultLabel}`;

  // Two-step Escape: clear an active query first while keeping focus for quick re-entry,
  // then blur on a second press when already empty.
  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key !== "Escape") {
      return;
    }

    if (query) {
      e.preventDefault();
      onClear();
    } else {
      e.currentTarget.blur();
    }
  };

  return (
    <div className="recommendation-search-bar flex-shrink-0 border-bottom">
      <div className="recommendation-search-row">
        <div className="recommendation-search-input-wrap position-relative flex-grow-1">
          <span
            className="recommendation-search-icon position-absolute top-50 translate-middle-y d-inline-flex align-items-center text-body-secondary"
            aria-hidden="true"
          >
            {searching ? (
              <Spinner
                animation="border"
                size="sm"
                className="recommendation-search-spinner"
              />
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

        <span className="recommendation-search-count tabular-nums small text-body-secondary text-nowrap">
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
