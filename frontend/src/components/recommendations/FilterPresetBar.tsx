import { useEffect, useRef, useState } from "react";
import { Button, Modal } from "react-bootstrap";
import { Plus, Trash3, X } from "react-bootstrap-icons";

import type { SavePresetResult } from "../../hooks/useFilterPresets";
import type { FilterPreset } from "../../types/recommendation";
import { DEFAULT_PRESET_ID, summarizePresetFilters } from "../../utils/filters";
import PresetSaveControl from "./PresetSaveControl";
import "./RecommendationToolbar.css";

export interface ActiveModePill {
  label: string;
  title?: string;
  clearLabel?: string;
  onClear: () => void;
}

export interface FilterPresetBarProps {
  presets: FilterPreset[];
  activePresetId: string | null;
  activeMode?: ActiveModePill | null;
  onSelectDefault: () => void;
  onSelectPreset: (preset: FilterPreset) => void;
  onSavePreset: (name: string) => SavePresetResult;
  onDeletePreset: (id: string) => void;
}

/**
 * Horizontally scrollable preset chip bar displayed above the recommendation
 * list, with Default reset chip, user-saved preset chips, and inline save form.
 */
function FilterPresetBar({
  presets,
  activePresetId,
  activeMode = null,
  onSelectDefault,
  onSelectPreset,
  onSavePreset,
  onDeletePreset,
}: Readonly<FilterPresetBarProps>) {
  const [pendingDelete, setPendingDelete] = useState<FilterPreset | null>(null);
  const [deleteModalOpen, setDeleteModalOpen] = useState(false);
  const scrollRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const handleWheel = (e: WheelEvent) => {
      if (el.scrollWidth <= el.clientWidth) return;
      if (Math.abs(e.deltaY) > Math.abs(e.deltaX)) {
        e.preventDefault();
        el.scrollLeft += e.deltaY;
      }
    };
    el.addEventListener("wheel", handleWheel, { passive: false });
    return () => el.removeEventListener("wheel", handleWheel);
  }, []);

  const isDefaultActive = activePresetId === DEFAULT_PRESET_ID;
  const pendingSummary = pendingDelete
    ? summarizePresetFilters(pendingDelete.filters)
    : [];

  const handleConfirmDelete = () => {
    if (!pendingDelete) return;
    onDeletePreset(pendingDelete.id);
    setDeleteModalOpen(false);
  };

  return (
    <>
      <section
        className="filter-preset-bar flex-shrink-0"
        aria-label="Filter presets"
      >
        <div ref={scrollRef} className="filter-preset-scroll scrollbar-hidden">
          {activeMode && (
            <div
              className="filter-preset-mode-pill"
              title={activeMode.title ?? activeMode.label}
            >
              <span className="filter-preset-mode-label text-truncate">
                {activeMode.label}
              </span>
              <button
                type="button"
                className="filter-preset-pill-delete"
                aria-label={activeMode.clearLabel ?? "Clear active mode"}
                title={activeMode.clearLabel ?? "Clear active mode"}
                onClick={activeMode.onClear}
              >
                <X aria-hidden="true" />
              </button>
            </div>
          )}

          <button
            type="button"
            className={`filter-preset-chip filter-preset-default${
              isDefaultActive && !activeMode ? " is-active" : ""
            }`}
            aria-pressed={isDefaultActive && !activeMode}
            onClick={onSelectDefault}
          >
            Default
          </button>

          {presets.map((preset) => {
            const isActive = activePresetId === preset.id;
            return (
              <div
                key={preset.id}
                className={`filter-preset-pill${isActive ? " is-active" : ""}`}
              >
                <button
                  type="button"
                  className="filter-preset-pill-select"
                  aria-pressed={isActive}
                  onClick={() => onSelectPreset(preset)}
                >
                  {preset.name}
                </button>
                <button
                  type="button"
                  className="filter-preset-pill-delete"
                  aria-label={`Delete preset ${preset.name}`}
                  onClick={() => {
                    setPendingDelete(preset);
                    setDeleteModalOpen(true);
                  }}
                >
                  <X aria-hidden="true" />
                </button>
              </div>
            );
          })}
        </div>

        <div className="flex-shrink-0">
          <PresetSaveControl
            onSave={onSavePreset}
            triggerLabel="Save filters"
            triggerIcon={<Plus aria-hidden="true" />}
            triggerSize="sm"
            triggerClassName="filter-preset-add-btn"
          />
        </div>
      </section>

      <Modal
        show={deleteModalOpen}
        onHide={() => setDeleteModalOpen(false)}
        onExited={() => setPendingDelete(null)}
        centered
        contentClassName="border"
      >
        <Modal.Header closeButton className="border-0 pb-0 align-items-start">
          {pendingDelete && (
            <div className="d-flex align-items-center gap-3">
              <div
                className="d-inline-flex align-items-center justify-content-center flex-shrink-0 rounded-circle bg-danger-subtle text-danger-emphasis border border-danger-subtle"
                style={{ width: "2.35rem", height: "2.35rem" }}
                aria-hidden="true"
              >
                <Trash3 size={18} />
              </div>
              <div>
                <Modal.Title as="h5" className="mb-0 fs-6 fw-semibold">
                  Delete &ldquo;{pendingDelete.name}&rdquo;?
                </Modal.Title>
                <p className="small text-body-secondary mb-0 mt-1">
                  Are you sure? This action can&apos;t be undone.
                </p>
              </div>
            </div>
          )}
        </Modal.Header>

        <Modal.Body className="pt-3 pb-2">
          {pendingDelete && (
            <div className="bg-body-tertiary rounded-3 border p-3">
              <div
                className="text-body-secondary text-uppercase fw-semibold mb-2"
                style={{ fontSize: "0.7rem", letterSpacing: "0.05em" }}
              >
                Saved settings
              </div>

              {pendingSummary.length > 0 ? (
                <div className="d-flex flex-wrap gap-2">
                  {pendingSummary.map(({ label, value }) => (
                    <span
                      key={label}
                      className="d-inline-flex align-items-baseline gap-1 px-2 py-1 rounded-pill border bg-body small"
                    >
                      <span className="text-body-secondary">{label}:</span>{" "}
                      <span className="fw-semibold">{value}</span>
                    </span>
                  ))}
                </div>
              ) : (
                <p className="small text-body-secondary mb-0">
                  Uses default filter settings.
                </p>
              )}
            </div>
          )}
        </Modal.Body>

        <Modal.Footer className="border-0 pt-2">
          <Button
            variant="outline-secondary"
            size="sm"
            onClick={() => setDeleteModalOpen(false)}
          >
            Cancel
          </Button>
          <Button
            variant="danger"
            size="sm"
            className="d-inline-flex align-items-center gap-1"
            onClick={handleConfirmDelete}
          >
            <Trash3 size={13} aria-hidden="true" />
            Delete
          </Button>
        </Modal.Footer>
      </Modal>
    </>
  );
}

export default FilterPresetBar;
