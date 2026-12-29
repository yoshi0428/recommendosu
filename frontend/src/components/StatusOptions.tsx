import { Button, Card, Form } from "react-bootstrap";
import type {
  BeatmapStatus,
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import {
  BEATMAP_STATUSES,
  BEATMAP_STATUS_OPTIONS,
  DEFAULT_BEATMAP_STATUSES,
  UNRANKED_BEATMAP_STATUSES,
  formatUtcDate,
} from "../utils/recommendation";
import "./SettingsModal.css";

export interface StatusOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
  catalogSyncedAt?: string | null;
}

/**
 * Settings card for multi-selecting beatmap leaderboard statuses (Ranked, Loved,
 * Qualified, Pending, WIP, Graveyard) with quick presets and last-sync timestamp.
 */
function StatusOptions({
  settings,
  updateSetting,
  catalogSyncedAt,
}: Readonly<StatusOptionsProps>) {
  const selectedStatuses = settings.beatmap_statuses ?? [
    ...DEFAULT_BEATMAP_STATUSES,
  ];
  const syncedLabel = formatUtcDate(catalogSyncedAt, "short");

  const handleToggleStatus = (status: BeatmapStatus) => {
    const isSelected = selectedStatuses.includes(status);
    if (isSelected) {
      if (selectedStatuses.length <= 1) {
        return;
      }
      updateSetting(
        "beatmap_statuses",
        selectedStatuses.filter((s) => s !== status)
      );
      return;
    }
    const nextSet = new Set<BeatmapStatus>([...selectedStatuses, status]);
    updateSetting(
      "beatmap_statuses",
      BEATMAP_STATUSES.filter((s) => nextSet.has(s))
    );
  };

  return (
    <Card className="mb-3" role="group" aria-label="Map Status">
      <Card.Header className="py-2 d-flex align-items-center justify-content-between flex-wrap gap-2">
        <div className="d-flex align-items-center flex-wrap gap-2">
          <strong className="small">Map Status</strong>
          {syncedLabel && (
            <span
              className="small text-body-secondary"
              title={`Beatmap statuses last synced ${catalogSyncedAt} (UTC)`}
            >
              (synced {syncedLabel})
            </span>
          )}
        </div>

        <div className="d-flex align-items-center gap-2">
          <Button
            size="sm"
            variant="link"
            className="p-0 small text-decoration-none"
            onClick={() =>
              updateSetting("beatmap_statuses", [...DEFAULT_BEATMAP_STATUSES])
            }
          >
            Ranked + Loved
          </Button>
          <span className="text-body-secondary small" aria-hidden="true">
            ·
          </span>
          <Button
            size="sm"
            variant="link"
            className="p-0 small text-decoration-none"
            onClick={() =>
              updateSetting("beatmap_statuses", [...UNRANKED_BEATMAP_STATUSES])
            }
          >
            Unranked
          </Button>
          <span className="text-body-secondary small" aria-hidden="true">
            ·
          </span>
          <Button
            size="sm"
            variant="link"
            className="p-0 small text-decoration-none"
            onClick={() =>
              updateSetting("beatmap_statuses", [...BEATMAP_STATUSES])
            }
          >
            All
          </Button>
        </div>
      </Card.Header>

      <Card.Body className="py-3">
        <div className="status-options-checks">
          {BEATMAP_STATUS_OPTIONS.map(([value, text]) => {
            const isChecked = selectedStatuses.includes(value);
            const isLastSelected = isChecked && selectedStatuses.length === 1;
            return (
              <Form.Check
                inline
                type="checkbox"
                id={`beatmap-status-${value}`}
                key={value}
                label={
                  <span className={`beatmap-status-${value}`}>{text}</span>
                }
                checked={isChecked}
                disabled={isLastSelected}
                title={
                  isLastSelected
                    ? "At least one status must remain selected"
                    : undefined
                }
                onChange={() => handleToggleStatus(value)}
              />
            );
          })}
        </div>
      </Card.Body>
    </Card>
  );
}

export default StatusOptions;
