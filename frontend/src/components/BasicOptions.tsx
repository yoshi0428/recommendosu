import { Button, Card, Form } from "react-bootstrap";
import { useEffect, useState } from "react";
import { clearDismissedMaps, getDismissedCount } from "../api/client";
import type {
  BeatmapStatus,
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import "./BasicOptions.css";

// The years that have ranked maps (MIN_BEATMAP_YEAR / maxBeatmapYear() in
// shared/.../Mods.java).
const MIN_YEAR = 2007;
const MAX_YEAR = Math.max(2026, new Date().getUTCFullYear());

interface ExclusionFieldConfig {
  id: string;
  label: string;
  key: "exclude_already_played" | "exclude_dismissed" | "exclude_recent_plays";
  fallback: boolean;
  options: ReadonlyArray<readonly [string, string]>;
}

const STATUS_OPTIONS: ReadonlyArray<readonly [BeatmapStatus, string]> = [
  ["all", "All"],
  ["ranked", "Ranked"],
  ["loved", "Loved"],
];

const EXCLUSION_FIELDS: readonly ExclusionFieldConfig[] = [
  {
    id: "exclude-already-played",
    label: "Already Played",
    key: "exclude_already_played",
    fallback: true,
    options: [
      ["true", "Exclude"],
      ["false", "Include"],
    ],
  },
  {
    id: "exclude-dismissed",
    label: "Dismissed Maps",
    key: "exclude_dismissed",
    fallback: true,
    options: [
      ["true", "Exclude"],
      ["false", "Include"],
    ],
  },
  {
    id: "exclude-recent-plays",
    label: "Recent Plays",
    key: "exclude_recent_plays",
    fallback: false,
    options: [
      ["false", "Include"],
      ["true", "Exclude"],
    ],
  },
];

interface YearInputProps {
  id: string;
  label: string;
  placeholder: string;
  value: number | null | undefined;
  min: number;
  max: number;
  onCommit: (year: number | null) => void;
}

// Validate and commit only on blur rather than per keystroke so users can
// freely edit partial 4-digit years without mid-entry rejection; invalid
// entries revert to the last committed value.
function YearInput({
  id,
  label,
  placeholder,
  value,
  min,
  max,
  onCommit,
}: Readonly<YearInputProps>) {
  const [text, setText] = useState(value?.toString() ?? "");

  const handleBlur = () => {
    if (text === "") {
      onCommit(null);
      return;
    }

    const year = Number.parseInt(text, 10);
    if (text.length !== 4 || year < min || year > max) {
      setText(value?.toString() ?? "");
      return;
    }

    onCommit(year);
  };

  return (
    <>
      <Form.Label htmlFor={id} visuallyHidden>
        {label}
      </Form.Label>
      <Form.Control
        id={id}
        size="sm"
        type="text"
        inputMode="numeric"
        maxLength={4}
        placeholder={placeholder}
        value={text}
        onChange={(e) => setText(e.target.value.replace(/\D/g, "").slice(0, 4))}
        onBlur={handleBlur}
      />
    </>
  );
}

export interface BasicOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings card for player ID, played/recent/status filters, and beatmap year range.
 */
function BasicOptions({ settings, updateSetting }: Readonly<BasicOptionsProps>) {
  const [dismissedCount, setDismissedCount] = useState<number | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);
  const [clearingDismissed, setClearingDismissed] = useState(false);

  useEffect(() => {
    let active = true;
    getDismissedCount()
      .then((res) => {
        if (active && typeof res?.count === "number") {
          setDismissedCount(res.count);
        }
      })
      .catch(() => {
        // Ignore when running in tests or unauthenticated harness.
      });
    return () => {
      active = false;
    };
  }, []);

  const handleResetDismissed = async () => {
    setClearingDismissed(true);
    try {
      await clearDismissedMaps();
      setDismissedCount(0);
      setConfirmReset(false);
    } catch {
      // Leave count intact on error.
    } finally {
      setClearingDismissed(false);
    }
  };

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

          <Form.Group controlId="beatmap-status">
            <Form.Label className="small mb-1 text-nowrap">
              Map Status
            </Form.Label>
            <Form.Select
              size="sm"
              value={String(settings.beatmap_status ?? "all")}
              onChange={(e) =>
                updateSetting("beatmap_status", e.target.value as BeatmapStatus)
              }
            >
              {STATUS_OPTIONS.map(([value, text]) => (
                <option key={value} value={value}>
                  {text}
                </option>
              ))}
            </Form.Select>
          </Form.Group>

          {EXCLUSION_FIELDS.map((field) => (
            <Form.Group controlId={field.id} key={field.key}>
              <Form.Label className="small mb-1 text-nowrap">
                {field.label}
              </Form.Label>
              <Form.Select
                size="sm"
                value={String(settings[field.key] ?? field.fallback)}
                onChange={(e) =>
                  updateSetting(field.key, e.target.value === "true")
                }
              >
                {field.options.map(([value, text]) => (
                  <option key={value} value={value}>
                    {text}
                  </option>
                ))}
              </Form.Select>
            </Form.Group>
          ))}

          <Form.Group className="basic-options-span-mobile">
            <Form.Label as="div" className="small mb-1 text-nowrap">
              Year range{" "}
              <span className="text-body-secondary">
                ({MIN_YEAR}–{MAX_YEAR})
              </span>
            </Form.Label>

            <div className="d-flex gap-2">
              <YearInput
                key={`min-${settings.min_year ?? ""}`}
                id="min-year"
                label="From year"
                placeholder="From"
                value={settings.min_year}
                min={MIN_YEAR}
                max={settings.max_year ?? MAX_YEAR}
                onCommit={(year) => updateSetting("min_year", year)}
              />
              <YearInput
                key={`max-${settings.max_year ?? ""}`}
                id="max-year"
                label="To year"
                placeholder="To"
                value={settings.max_year}
                min={settings.min_year ?? MIN_YEAR}
                max={MAX_YEAR}
                onCommit={(year) => updateSetting("max_year", year)}
              />
            </div>
          </Form.Group>
        </div>

        {dismissedCount != null && dismissedCount > 0 && (
          <div className="d-flex align-items-center gap-2 mt-3 pt-2 border-top border-secondary-subtle small text-muted">
            <span>
              Dismissed maps: <strong className="text-body">{dismissedCount}</strong>
            </span>
            {confirmReset ? (
              <>
                <Button
                  size="sm"
                  variant="outline-danger"
                  disabled={clearingDismissed}
                  onClick={() => void handleResetDismissed()}
                >
                  {clearingDismissed ? "Resetting..." : "Confirm reset"}
                </Button>
                <Button
                  size="sm"
                  variant="outline-secondary"
                  disabled={clearingDismissed}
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
