import { Form, Spinner } from "react-bootstrap";
import { Search, X } from "react-bootstrap-icons";

import "./RecommendationSearchBar.css";

function RecommendationSearchBar({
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
  const countText = isFiltered
    ? `${filteredCount.toLocaleString()} of ${totalCount.toLocaleString()}`
    : `${totalCount.toLocaleString()} ${totalCount === 1 ? "result" : "results"}`;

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
    <div
      className={`recommendation-search-bar flex-shrink-0 border-bottom${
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
          onChange={(e) => onChange(e.target.value)}
          onKeyDown={handleKeyDown}
          placeholder="Search artist, title, difficulty, or mapper..."
          aria-label="Search recommendations"
          className="recommendation-search-input"
          autoComplete="off"
          spellCheck={false}
        />

        {query && (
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
  );
}

export default RecommendationSearchBar;
