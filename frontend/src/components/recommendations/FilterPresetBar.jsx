import { useEffect, useRef, useState } from "react";
import { Button, Form, Modal } from "react-bootstrap";
import { Plus, Trash3, X } from "react-bootstrap-icons";

import {
  DEFAULT_PRESET_ID,
  MAX_PRESET_NAME_LENGTH,
  normalizePresetName,
  summarizePresetFilters,
} from "../../utils/filterPresets";

import "./FilterPresetBar.css";

/**
 * Horizontally scrollable preset chip bar displayed above the recommendation
 * list. Includes a built-in Default reset chip, user-saved removable preset
 * chips, active-state highlighting, and an inline "+ Save filters" form.
 *
 * @param {object} props
 * @param {Array<{ id: string, name: string, filters: object }>} props.presets - Saved presets.
 * @param {string | null} props.activePresetId - Matching preset ID, `DEFAULT_PRESET_ID`, or `null`.
 * @param {() => void} props.onSelectDefault - Resets settings to defaults and runs recommendations.
 * @param {(preset: { id: string, name: string, filters: object }) => void} props.onSelectPreset - Applies a preset and runs recommendations.
 * @param {(name: string) => { ok: boolean }} props.onSavePreset - Saves current filters under `name`.
 * @param {(id: string) => void} props.onDeletePreset - Removes a saved preset by ID.
 * @returns {import("react").JSX.Element} Filter preset chip bar.
 */
function FilterPresetBar({
  presets,
  activePresetId,
  onSelectDefault,
  onSelectPreset,
  onSavePreset,
  onDeletePreset,
}) {
  const [saving, setSaving] = useState(false);
  const [draftName, setDraftName] = useState("");
  const [pendingDelete, setPendingDelete] = useState(null);
  const [deleteModalOpen, setDeleteModalOpen] = useState(false);
  const inputRef = useRef(null);
  const scrollRef = useRef(null);

  useEffect(() => {
    if (saving) {
      inputRef.current?.focus();
    }
  }, [saving]);

  // Translate vertical mouse-wheel scrolling over the preset strip into
  // horizontal scrolling (up -> left, down -> right).
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) {
      return;
    }

    const handleWheel = (e) => {
      if (el.scrollWidth <= el.clientWidth) {
        return;
      }
      if (Math.abs(e.deltaY) > Math.abs(e.deltaX)) {
        e.preventDefault();
        el.scrollLeft += e.deltaY;
      }
    };

    el.addEventListener("wheel", handleWheel, { passive: false });
    return () => el.removeEventListener("wheel", handleWheel);
  }, []);

  const trimmedName = normalizePresetName(draftName);

  const handleCloseSave = () => {
    setSaving(false);
    setDraftName("");
  };

  const handleSubmit = (e) => {
    e.preventDefault();
    if (!trimmedName) {
      return;
    }

    const result = onSavePreset(trimmedName);
    if (result?.ok) {
      handleCloseSave();
    }
  };

  const isDefaultActive = activePresetId === DEFAULT_PRESET_ID;
  const pendingSummary = pendingDelete
    ? summarizePresetFilters(pendingDelete.filters)
    : [];

  const handleRequestDelete = (preset) => {
    setPendingDelete(preset);
    setDeleteModalOpen(true);
  };

  const handleCloseDeleteModal = () => {
    setDeleteModalOpen(false);
  };

  const handleConfirmDelete = () => {
    if (!pendingDelete) {
      return;
    }
    onDeletePreset(pendingDelete.id);
    setDeleteModalOpen(false);
  };

  return (
    <>
      <section
        className="filter-preset-bar flex-shrink-0"
        aria-label="Filter presets"
      >
      <div ref={scrollRef} className="filter-preset-scroll">
        <button
          type="button"
          className={`filter-preset-chip filter-preset-default${
            isDefaultActive ? " is-active" : ""
          }`}
          aria-pressed={isDefaultActive}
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
                onClick={() => handleRequestDelete(preset)}
              >
                <X aria-hidden="true" />
              </button>
            </div>
          );
        })}
      </div>

      <div className="filter-preset-actions">
        {saving ? (
          <Form
            onSubmit={handleSubmit}
            className="filter-preset-save-form d-flex align-items-center gap-1"
          >
            <Form.Control
              ref={inputRef}
              type="text"
              size="sm"
              value={draftName}
              maxLength={MAX_PRESET_NAME_LENGTH}
              placeholder="Preset name..."
              aria-label="Preset name"
              className="filter-preset-name-input"
              onChange={(e) => setDraftName(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Escape") {
                  e.preventDefault();
                  handleCloseSave();
                }
              }}
            />
            <Button
              type="submit"
              size="sm"
              variant="primary"
              disabled={!trimmedName}
              className="text-nowrap"
            >
              Save
            </Button>
            <Button
              type="button"
              size="sm"
              variant="outline-secondary"
              aria-label="Cancel saving preset"
              onClick={handleCloseSave}
              className="filter-preset-cancel-btn d-inline-flex align-items-center justify-content-center"
            >
              <X aria-hidden="true" />
            </Button>
          </Form>
        ) : (
          <Button
            type="button"
            size="sm"
            variant="outline-secondary"
            className="filter-preset-add-btn d-inline-flex align-items-center gap-1 text-nowrap"
            onClick={() => setSaving(true)}
          >
            <Plus aria-hidden="true" />
            Save filters
          </Button>
        )}
      </div>
    </section>

      <Modal
        show={deleteModalOpen}
        onHide={handleCloseDeleteModal}
        onExited={() => setPendingDelete(null)}
        centered
        contentClassName="filter-preset-delete-modal"
      >
        <Modal.Header closeButton className="border-0 pb-0 align-items-start">
          {pendingDelete && (
            <div className="d-flex align-items-center gap-3">
              <div className="filter-preset-delete-icon" aria-hidden="true">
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
            <div className="filter-preset-delete-summary rounded-3 border p-3">
              <div className="filter-preset-summary-heading text-body-secondary mb-2">
                Saved settings
              </div>

              {pendingSummary.length > 0 ? (
                <div className="d-flex flex-wrap gap-2">
                  {pendingSummary.map(({ label, value }) => (
                    <span key={label} className="filter-preset-summary-badge">
                      <span className="filter-preset-summary-label">{label}:</span>{" "}
                      <span className="filter-preset-summary-value">{value}</span>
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
            onClick={handleCloseDeleteModal}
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
