import { useEffect, useRef, useState } from "react";
import { Button, Form, Modal } from "react-bootstrap";
import { BookmarkPlus, Check2, X } from "react-bootstrap-icons";

import BasicOptions from "../BasicOptions";
import ModOptions from "../ModOptions";
import CandidateFilters from "../CandidateFilters";
import DifficultyProfile from "../DifficultyProfile";
import ScoringOptions from "../ScoringOptions";
import {
  MAX_PRESET_NAME_LENGTH,
  normalizePresetName,
} from "../../utils/filterPresets";

/**
 * Trigger button and modal dialog containing all advanced recommendation settings
 * (basic options, mod filters, candidate bounds, difficulty profile, and scoring weights).
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings state.
 * @param {(key: string, value: *) => void} props.updateSetting - Updates a top-level setting.
 * @param {(key: string, name: string, value: number) => void} props.updateNestedSetting - Updates a nested difficulty setting.
 * @param {() => void} props.onRunRecommendations - Starts recommendation generation.
 * @param {() => void} props.onCancelRecommendations - Cancels an in-flight recommendation run.
 * @param {(name: string) => { ok: boolean }} [props.onSavePreset] - Saves current settings as a named preset.
 * @param {boolean} props.loading - Whether a recommendation request is currently running.
 * @returns {import("react").JSX.Element} Advanced settings trigger button and modal.
 */
function RecommendationSettingsModal({
  settings,
  updateSetting,
  updateNestedSetting,
  onRunRecommendations,
  onCancelRecommendations,
  onSavePreset,
  loading,
}) {
  const [show, setShow] = useState(false);
  const [savingPreset, setSavingPreset] = useState(false);
  const [presetName, setPresetName] = useState("");
  const [savedNotice, setSavedNotice] = useState("");
  const presetInputRef = useRef(null);

  useEffect(() => {
    if (savingPreset) {
      presetInputRef.current?.focus();
    }
  }, [savingPreset]);

  useEffect(() => {
    if (!savedNotice) {
      return;
    }
    const timer = setTimeout(() => setSavedNotice(""), 2000);
    return () => clearTimeout(timer);
  }, [savedNotice]);

  const handleClose = () => {
    setShow(false);
    setSavingPreset(false);
    setPresetName("");
    setSavedNotice("");
  };

  const trimmedPresetName = normalizePresetName(presetName);

  const handleSavePreset = (e) => {
    e.preventDefault();
    if (!trimmedPresetName || !onSavePreset) {
      return;
    }
    const result = onSavePreset(trimmedPresetName);
    if (result?.ok) {
      setSavingPreset(false);
      setPresetName("");
      setSavedNotice(`Saved "${trimmedPresetName}"`);
    }
  };

  const footerButtonStyle = { minWidth: "min(160px, 40vw)" };

  return (
    <>
      <Button
        variant="outline-secondary"
        size="sm"
        onClick={() => setShow(true)}
      >
        Advanced
      </Button>

      <Modal
        show={show}
        onHide={handleClose}
        size="xl"
        fullscreen="sm-down"
        scrollable
        centered
      >
        <Modal.Header closeButton>
          <Modal.Title>Recommendation Settings</Modal.Title>
        </Modal.Header>

        <Modal.Body>
          <BasicOptions settings={settings} updateSetting={updateSetting} />

          <ModOptions settings={settings} updateSetting={updateSetting} />

          <CandidateFilters settings={settings} updateSetting={updateSetting} />

          <DifficultyProfile
            settings={settings}
            updateNestedSetting={updateNestedSetting}
          />

          <ScoringOptions settings={settings} updateSetting={updateSetting} />
        </Modal.Body>

        <Modal.Footer className="justify-content-between flex-wrap gap-2">
          {onSavePreset ? (
            <div className="d-flex align-items-center gap-2">
              {savingPreset ? (
                <Form
                  onSubmit={handleSavePreset}
                  className="d-flex align-items-center gap-1"
                >
                  <Form.Control
                    ref={presetInputRef}
                    type="text"
                    size="sm"
                    value={presetName}
                    maxLength={MAX_PRESET_NAME_LENGTH}
                    placeholder="Preset name..."
                    aria-label="Modal preset name"
                    style={{ width: "11rem" }}
                    onChange={(e) => setPresetName(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Escape") {
                        e.preventDefault();
                        e.stopPropagation();
                        setSavingPreset(false);
                        setPresetName("");
                      }
                    }}
                  />
                  <Button
                    type="submit"
                    size="sm"
                    variant="primary"
                    disabled={!trimmedPresetName}
                  >
                    Save
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline-secondary"
                    aria-label="Cancel saving preset in modal"
                    onClick={() => {
                      setSavingPreset(false);
                      setPresetName("");
                    }}
                  >
                    <X aria-hidden="true" />
                  </Button>
                </Form>
              ) : (
                <Button
                  type="button"
                  variant="outline-secondary"
                  className="d-inline-flex align-items-center gap-1"
                  onClick={() => setSavingPreset(true)}
                >
                  <BookmarkPlus aria-hidden="true" />
                  Save as Preset
                </Button>
              )}

              {savedNotice && (
                <span className="small text-success d-inline-flex align-items-center gap-1">
                  <Check2 aria-hidden="true" />
                  {savedNotice}
                </span>
              )}
            </div>
          ) : (
            <div />
          )}

          <div className="d-flex gap-2 justify-content-center">
            <Button variant="secondary" onClick={handleClose} style={footerButtonStyle}>
              Close
            </Button>

            {loading ? (
              <Button
                variant="outline-danger"
                onClick={onCancelRecommendations}
                style={footerButtonStyle}
              >
                Cancel Request
              </Button>
            ) : (
              <Button
                variant="primary"
                onClick={onRunRecommendations}
                style={footerButtonStyle}
              >
                Run Recommender
              </Button>
            )}
          </div>
        </Modal.Footer>
      </Modal>
    </>
  );
}

export default RecommendationSettingsModal;
