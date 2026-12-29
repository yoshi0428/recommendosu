import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Button, Card, Form } from "react-bootstrap";

import { clearDismissedMaps, getDismissedCount } from "../api/client";
import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import {
  EXCLUSION_FILTER_FIELDS,
  MIN_BEATMAP_DATE,
  computeRelativeDateCutoff,
  getMaxBeatmapDate,
  sanitizeBeatmapDate,
} from "../utils/recommendation";
import "./SettingsModal.css";

const EXCLUSION_OPTIONS: ReadonlyArray<readonly [string, string]> = [
  ["true", "Exclude"],
  ["false", "Include"],
];

const RELATIVE_DATE_PRESETS: ReadonlyArray<{
  label: string;
  ariaLabel: string;
  unit: "days" | "months" | "years";
  amount: number;
}> = [
  { label: "30d", ariaLabel: "Last 30 days", unit: "days", amount: 30 },
  { label: "3m", ariaLabel: "Last 3 months", unit: "months", amount: 3 },
  { label: "1y", ariaLabel: "Last 1 year", unit: "years", amount: 1 },
];

const DISMISSED_COUNT_KEY = ["dismissedCount"] as const;

export interface BasicOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings card for player ID, played/dismissed/recent exclusions, and beatmap last-updated date range.
 */
function BasicOptions({ settings, updateSetting }: Readonly<BasicOptionsProps>) {
  const queryClient = useQueryClient();
  const [confirmReset, setConfirmReset] = useState(false);
  const maxDate = getMaxBeatmapDate();

  const { data: dismissedData } = useQuery({
    queryKey: DISMISSED_COUNT_KEY,
    queryFn: getDismissedCount,
  });
  const dismissedCount = dismissedData?.count ?? 0;

  const clearDismissedMutation = useMutation({
    mutationFn: clearDismissedMaps,
    onSuccess: () => {
      queryClient.setQueryData(DISMISSED_COUNT_KEY, { count: 0 });
      setConfirmReset(false);
    },
  });

  const handleDateChange = (key: "min_date" | "max_date", rawValue: string) => {
    if (rawValue === "") {
      updateSetting(key, null);
      return;
    }
    const clean = sanitizeBeatmapDate(rawValue);
    if (!clean) return;
    if (key === "min_date" && settings.max_date && clean > settings.max_date) return;
    if (key === "max_date" && settings.min_date && clean < settings.min_date) return;
    updateSetting(key, clean);
  };

  const handleRelativePreset = (
    unit: "days" | "months" | "years",
    amount: number
  ) => {
    updateSetting("min_date", computeRelativeDateCutoff(unit, amount));
    updateSetting("max_date", null);
  };

  const hasDateBound = Boolean(settings.min_date || settings.max_date);

  return (
    <Card className="mb-3">
      <Card.Header className="py-2">
        <strong className="small">Basic Options</strong>
      </Card.Header>

      <Card.Body className="basic-options-body py-3">
        <div className="basic-options-grid">
          <Form.Group controlId="player-id" className="basic-options-span-mobile">
            <Form.Label className="small mb-1 text-nowrap">Player ID</Form.Label>
            <Form.Control
              size="sm"
              type="number"
              min={1}
              step={1}
              maxLength={20}
              placeholder="Your ID"
              value={settings.player_id ?? ""}
              onChange={(event) => {
                const val = event.target.value;
                if (val === "") {
                  updateSetting("player_id", null);
                } else if (val.length <= 20) {
                  const parsed = Number.parseInt(val, 10);
                  updateSetting(
                    "player_id",
                    Math.max(1, Number.isNaN(parsed) ? 1 : parsed)
                  );
                }
              }}
            />
          </Form.Group>

          {EXCLUSION_FILTER_FIELDS.map((field) => {
            const options = field.defaultValue
              ? EXCLUSION_OPTIONS
              : [...EXCLUSION_OPTIONS].reverse();
            return (
              <Form.Group controlId={field.id} key={field.key}>
                <Form.Label className="small mb-1 text-nowrap">
                  {field.label}
                </Form.Label>
                <Form.Select
                  size="sm"
                  value={String(settings[field.key] ?? field.defaultValue)}
                  onChange={(e) =>
                    updateSetting(field.key, e.target.value === "true")
                  }
                >
                  {options.map(([value, text]) => (
                    <option key={value} value={value}>
                      {text}
                    </option>
                  ))}
                </Form.Select>
              </Form.Group>
            );
          })}

          <Form.Group className="basic-options-date-group">
            <div className="d-flex align-items-center justify-content-between gap-2 mb-1">
              <Form.Label as="div" className="small mb-0 text-nowrap">
                Date updated
              </Form.Label>
              <div className="d-flex align-items-center gap-1 small">
                {RELATIVE_DATE_PRESETS.map((preset, idx) => (
                  <span
                    key={preset.label}
                    className="d-inline-flex align-items-center gap-1"
                  >
                    {idx > 0 && (
                      <span className="text-body-secondary" aria-hidden="true">
                        ·
                      </span>
                    )}
                    <Button
                      size="sm"
                      variant="link"
                      className="p-0 small text-decoration-none"
                      aria-label={preset.ariaLabel}
                      title={`Maps updated in the ${preset.ariaLabel.toLowerCase()}`}
                      onClick={() =>
                        handleRelativePreset(preset.unit, preset.amount)
                      }
                    >
                      {preset.label}
                    </Button>
                  </span>
                ))}
                {hasDateBound && (
                  <>
                    <span className="text-body-secondary" aria-hidden="true">
                      ·
                    </span>
                    <Button
                      size="sm"
                      variant="link"
                      className="p-0 small text-decoration-none text-body-secondary"
                      aria-label="Clear date range"
                      onClick={() => {
                        updateSetting("min_date", null);
                        updateSetting("max_date", null);
                      }}
                    >
                      Clear
                    </Button>
                  </>
                )}
              </div>
            </div>

            <div className="basic-options-date-inputs">
              <div>
                <Form.Label htmlFor="min-date" visuallyHidden>
                  From date
                </Form.Label>
                <Form.Control
                  id="min-date"
                  size="sm"
                  type="date"
                  min={MIN_BEATMAP_DATE}
                  max={settings.max_date ?? maxDate}
                  value={settings.min_date ?? ""}
                  onChange={(e) => handleDateChange("min_date", e.target.value)}
                />
              </div>
              <div>
                <Form.Label htmlFor="max-date" visuallyHidden>
                  To date
                </Form.Label>
                <Form.Control
                  id="max-date"
                  size="sm"
                  type="date"
                  min={settings.min_date ?? MIN_BEATMAP_DATE}
                  max={maxDate}
                  value={settings.max_date ?? ""}
                  onChange={(e) => handleDateChange("max_date", e.target.value)}
                />
              </div>
            </div>
          </Form.Group>
        </div>

        {dismissedCount > 0 && (
          <div className="d-flex align-items-center gap-2 mt-3 pt-2 border-top border-secondary-subtle small text-muted">
            <span>
              Dismissed maps:{" "}
              <strong className="text-body">{dismissedCount}</strong>
            </span>
            {confirmReset ? (
              <>
                <Button
                  size="sm"
                  variant="outline-danger"
                  disabled={clearDismissedMutation.isPending}
                  onClick={() => clearDismissedMutation.mutate()}
                >
                  {clearDismissedMutation.isPending
                    ? "Resetting..."
                    : "Confirm reset"}
                </Button>
                <Button
                  size="sm"
                  variant="outline-secondary"
                  disabled={clearDismissedMutation.isPending}
                  onClick={() => setConfirmReset(false)}
                >
                  Cancel
                </Button>
              </>
            ) : (
              <Button
                size="sm"
                variant="outline-secondary"
                onClick={() => setConfirmReset(true)}
              >
                Reset dismissed
              </Button>
            )}
          </div>
        )}
      </Card.Body>
    </Card>
  );
}

export default BasicOptions;
