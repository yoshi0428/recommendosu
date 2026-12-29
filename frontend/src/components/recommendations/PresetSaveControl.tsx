import {
  type CSSProperties,
  type ReactNode,
  type SyntheticEvent,
  useCallback,
  useState,
} from "react";
import { Button, Form } from "react-bootstrap";
import { Check2, X } from "react-bootstrap-icons";

import type { SavePresetResult } from "../../hooks/useFilterPresets";
import { useTimeout } from "../../hooks/useTimerMap";
import {
  MAX_PRESET_NAME_LENGTH,
  normalizePresetName,
} from "../../utils/filters";
import "./RecommendationToolbar.css";

const SAVED_NOTICE_DURATION_MS = 2000;

export interface PresetSaveControlProps {
  onSave: (name: string) => SavePresetResult | { ok: boolean } | void;
  triggerLabel: string;
  triggerIcon: ReactNode;
  triggerSize?: "sm" | "lg";
  triggerClassName?: string;
  inputAriaLabel?: string;
  cancelAriaLabel?: string;
  inputClassName?: string;
  inputStyle?: CSSProperties;
  stopEscapePropagation?: boolean;
  showSavedNotice?: boolean;
}

/**
 * Reusable inline trigger + name input for saving the current recommendation
 * settings as a named preset. Shared by `FilterPresetBar` and
 * `RecommendationSettingsModal`.
 */
function PresetSaveControl({
  onSave,
  triggerLabel,
  triggerIcon,
  triggerSize,
  triggerClassName = "",
  inputAriaLabel = "Preset name",
  cancelAriaLabel = "Cancel saving preset",
  inputClassName = "preset-save-input",
  inputStyle,
  stopEscapePropagation = false,
  showSavedNotice = false,
}: Readonly<PresetSaveControlProps>) {
  const [saving, setSaving] = useState(false);
  const [draftName, setDraftName] = useState("");
  const [savedNotice, setSavedNotice] = useState("");
  const { schedule: scheduleNoticeClear } = useTimeout();

  const focusOnMount = useCallback((node: HTMLInputElement | null) => {
    node?.focus();
  }, []);

  const trimmedName = normalizePresetName(draftName);

  const handleCancel = () => {
    setSaving(false);
    setDraftName("");
  };

  const handleSubmit = (e: SyntheticEvent<HTMLFormElement>) => {
    e.preventDefault();
    if (!trimmedName) {
      return;
    }

    const result = onSave(trimmedName);
    if (result?.ok) {
      handleCancel();
      if (showSavedNotice) {
        setSavedNotice(`Saved "${trimmedName}"`);
        scheduleNoticeClear(() => setSavedNotice(""), SAVED_NOTICE_DURATION_MS);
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
            ref={focusOnMount}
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
            className="preset-save-cancel-btn d-inline-flex align-items-center justify-content-center"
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
