import { useState } from "react";
import { Button, Modal, Nav, Tab } from "react-bootstrap";
import { BookmarkPlus, Check2, Link45deg } from "react-bootstrap-icons";

import type { SavePresetResult } from "../../hooks/useFilterPresets";
import { useTimeout } from "../../hooks/useTimerMap";
import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../../types/recommendation";
import BasicOptions from "../BasicOptions";
import StatusOptions from "../StatusOptions";
import ModOptions from "../ModOptions";
import CandidateFilters from "../CandidateFilters";
import TuningOptions from "../TuningOptions";
import PresetSaveControl from "./PresetSaveControl";
import "../SettingsModal.css";

export interface RecommendationSettingsModalProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
  onRunRecommendations: () => void | Promise<void>;
  onCancelRecommendations?: () => void | Promise<void>;
  onSavePreset?: (name: string) => SavePresetResult;
  onCopyFilterLink?: () => void;
  catalogSyncedAt?: string | null;
  loading: boolean;
}

/**
 * Trigger button and modal dialog containing all advanced recommendation settings
 * (basic options, map status filters, mod filters, candidate bounds, difficulty profile, and scoring weights).
 */
function RecommendationSettingsModal({
  settings,
  updateSetting,
  onRunRecommendations,
  onCancelRecommendations,
  onSavePreset,
  onCopyFilterLink,
  catalogSyncedAt,
  loading,
}: Readonly<RecommendationSettingsModalProps>) {
  const [show, setShow] = useState(false);
  const [activeTab, setActiveTab] = useState<"filters" | "tuning">("filters");
  const [copiedLink, setCopiedLink] = useState(false);
  const { schedule: scheduleCopiedReset } = useTimeout();

  const handleClose = () => {
    setShow(false);
  };

  return (
    <>
      <Button
        variant="outline-secondary"
        size="sm"
        onClick={() => setShow(true)}
      >
        <span className="d-none d-md-inline">Advanced</span>
        <span className="d-inline d-md-none" aria-hidden="true">
          Filters
        </span>
      </Button>

      <Modal
        show={show}
        onHide={handleClose}
        size="xl"
        fullscreen="sm-down"
        scrollable
        centered
        dialogClassName="settings-modal"
      >
        <Modal.Header closeButton className="py-2 px-3">
          <Modal.Title as="h5" className="mb-0">
            Recommendation Settings
          </Modal.Title>
        </Modal.Header>

        <Tab.Container
          activeKey={activeTab}
          onSelect={(key) => {
            if (key === "filters" || key === "tuning") {
              setActiveTab(key);
            }
          }}
        >
          <div className="border-bottom px-3 pt-2">
            <Nav variant="tabs" className="border-bottom-0">
              <Nav.Item>
                <Nav.Link eventKey="filters" className="py-2 small fw-semibold">
                  Filters &amp; Mods
                </Nav.Link>
              </Nav.Item>
              <Nav.Item>
                <Nav.Link eventKey="tuning" className="py-2 small fw-semibold">
                  Scoring &amp; Tuning
                </Nav.Link>
              </Nav.Item>
            </Nav>
          </div>

          <Modal.Body className="p-3">
            <Tab.Content>
              <Tab.Pane eventKey="filters">
                <BasicOptions
                  settings={settings}
                  updateSetting={updateSetting}
                />

                <StatusOptions
                  settings={settings}
                  updateSetting={updateSetting}
                  catalogSyncedAt={catalogSyncedAt}
                />

                <ModOptions settings={settings} updateSetting={updateSetting} />

                <CandidateFilters
                  settings={settings}
                  updateSetting={updateSetting}
                />
              </Tab.Pane>

              <Tab.Pane eventKey="tuning">
                <TuningOptions
                  settings={settings}
                  updateSetting={updateSetting}
                />
              </Tab.Pane>
            </Tab.Content>
          </Modal.Body>
        </Tab.Container>

        <Modal.Footer className="justify-content-between flex-wrap gap-2 py-2 px-3">
          <div className="d-flex align-items-center flex-wrap gap-2">
            {onSavePreset && (
              <PresetSaveControl
                onSave={onSavePreset}
                triggerLabel="Save as Preset"
                triggerIcon={<BookmarkPlus aria-hidden="true" />}
                triggerSize="sm"
                inputAriaLabel="Modal preset name"
                cancelAriaLabel="Cancel saving preset in modal"
                stopEscapePropagation
                showSavedNotice
              />
            )}
            {onCopyFilterLink && (
              <Button
                type="button"
                size="sm"
                variant="outline-secondary"
                className="d-inline-flex align-items-center gap-1"
                title="Copy shareable link with these filters"
                onClick={() => {
                  onCopyFilterLink();
                  setCopiedLink(true);
                  scheduleCopiedReset(() => setCopiedLink(false), 1500);
                }}
              >
                {copiedLink ? (
                  <>
                    <Check2 size={15} aria-hidden="true" />
                    <span>Link Copied</span>
                  </>
                ) : (
                  <>
                    <Link45deg size={16} aria-hidden="true" />
                    <span>Share Filters</span>
                  </>
                )}
              </Button>
            )}
          </div>

          <div className="d-flex gap-2 justify-content-end ms-auto">
            <Button variant="secondary" size="sm" onClick={handleClose}>
              Close
            </Button>

            {loading ? (
              <Button
                variant="outline-danger"
                size="sm"
                onClick={onCancelRecommendations}
              >
                Cancel Request
              </Button>
            ) : (
              <Button
                variant="primary"
                size="sm"
                onClick={onRunRecommendations}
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
