import { useEffect, useRef, useState } from "react";
import { Button, Form } from "react-bootstrap";
import { Check2, X } from "react-bootstrap-icons";

import {
  MAX_PRESET_NAME_LENGTH,
  normalizePresetName,
} from "../../utils/filterPresets";

/**
 * Reusable inline trigger + name input for saving the current recommendation
 * settings as a named preset. Shared by {@code FilterPresetBar} and
 * {@code RecommendationSettingsModal}.
 *
 * @param {object} props
 * @param {(name: string) => { ok: boolean }} props.onSave - Saves current settings under `name`.
 * @param {string} props.triggerLabel - Label shown on the idle trigger button.
 * @param {import("react").ReactNode} props.triggerIcon - Leading icon rendered inside the trigger button.
 * @param {"sm" | "lg"} [props.triggerSize] - Optional Bootstrap button size for the trigger.
 * @param {string} [props.triggerClassName] - Extra classes for the trigger button.
 * @param {string} [props.inputAriaLabel="Preset name"] - Accessible label for the name input.
 * @param {string} [props.cancelAriaLabel="Cancel saving preset"] - Accessible label for the cancel button.
 * @param {string} [props.inputClassName] - Extra classes for the name input.
 * @param {import("react").CSSProperties} [props.inputStyle] - Inline style for the name input.
 * @param {boolean} [props.stopEscapePropagation=false] - Stops Escape from bubbling to a parent modal.
 * @param {boolean} [props.showSavedNotice=false] - Shows a temporary confirmation notice after saving.
 * @returns {import("react").JSX.Element} Preset save trigger or inline form.
 */
function PresetSaveControl({
  onSave,
  triggerLabel,
  triggerIcon,
  triggerSize,
  triggerClassName = "",
  inputAriaLabel = "Preset name",
  cancelAriaLabel = "Cancel saving preset",
  inputClassName = "filter-preset-name-input",
  inputStyle,
  stopEscapePropagation = false,
  showSavedNotice = false,
}) {
  const [saving, setSaving] = useState(false);
  const [draftName, setDraftName] = useState("");
  const [savedNotice, setSavedNotice] = useState("");
  const inputRef = useRef(null);

  useEffect(() => {
    if (saving) {
      inputRef.current?.focus();
    }
  }, [saving]);

  useEffect(() => {
    if (!savedNotice) {
      return;
    }
    const timer = setTimeout(() => setSavedNotice(""), 2000);
    return () => clearTimeout(timer);
  }, [savedNotice]);

  const trimmedName = normalizePresetName(draftName);

  const handleCancel = () => {
    setSaving(false);
    setDraftName("");
  };

  const handleSubmit = (e) => {
    e.preventDefault();
    if (!trimmedName) {
      return;
    }

    const result = onSave(trimmedName);
    if (result?.ok) {
      handleCancel();
      if (showSavedNotice) {
        setSavedNotice(`Saved "${trimmedName}"`);
      }
    }
  };

  return (
    <div className="d-flex align-items-center gap-2">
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
            aria-label={inputAriaLabel}
            className={inputClassName}
            style={inputStyle}
            onChange={(e) => setDraftName(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Escape") {
                e.preventDefault();
                if (stopEscapePropagation) {
                  e.stopPropagation();
                }
                handleCancel();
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
            aria-label={cancelAriaLabel}
            onClick={handleCancel}
            className="filter-preset-cancel-btn d-inline-flex align-items-center justify-content-center"
          >
            <X aria-hidden="true" />
          </Button>
        </Form>
      ) : (
        <Button
          type="button"
          size={triggerSize}
          variant="outline-secondary"
          className={`d-inline-flex align-items-center gap-1 text-nowrap ${triggerClassName}`.trim()}
          onClick={() => setSaving(true)}
        >
          {triggerIcon}
          {triggerLabel}
        </Button>
      )}

      {savedNotice && (
        <span className="small text-success d-inline-flex align-items-center gap-1">
          <Check2 aria-hidden="true" />
          {savedNotice}
        </span>
      )}
    </div>
  );
}

export default PresetSaveControl;
