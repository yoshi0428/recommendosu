import { Card, Col, Form, Row } from "react-bootstrap";
import { useState } from "react";

// The years that have ranked maps (MIN_BEATMAP_YEAR / maxBeatmapYear() in
// shared/.../Mods.java).
const MIN_YEAR = 2007;
const MAX_YEAR = Math.max(2026, new Date().getUTCFullYear());

const SELECT_FIELDS = [
  {
    id: "exclude-already-played",
    label: "Already Played",
    key: "exclude_already_played",
    boolean: true,
    fallback: true,
    options: [["true", "Exclude"], ["false", "Include"]],
  },
  {
    id: "exclude-recent-plays",
    label: "Recent Plays",
    key: "exclude_recent_plays",
    boolean: true,
    fallback: false,
    options: [["false", "Include"], ["true", "Exclude"]],
  },
  {
    id: "beatmap-status",
    label: "Map Status",
    key: "beatmap_status",
    fallback: "all",
    options: [["all", "All"], ["ranked", "Ranked"], ["loved", "Loved"]],
  },
];

// Validate and commit only on blur rather than per keystroke so users can
// freely edit partial 4-digit years without mid-entry rejection; invalid
// entries revert to the last committed value.
function YearInput({ id, label, placeholder, value, min, max, onCommit }) {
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

/**
 * Settings card for player ID, played/recent/status filters, and beatmap year range.
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings state.
 * @param {(key: string, value: *) => void} props.updateSetting - Updates a top-level setting.
 * @returns {import("react").JSX.Element} Basic options card.
 */
function BasicOptions({ settings, updateSetting }) {
  return (
    <Card className="mb-4">
      <Card.Header>
        <strong>Basic Options</strong>
      </Card.Header>

      <Card.Body>
        <Row className="g-3">
          <Col xl={2}>
            <Form.Group controlId="player-id">
              <Form.Label>Player ID</Form.Label>

              <Form.Control
                type="number"
                min={1}
                step={1}
                maxLength={20}
                value={settings.player_id ?? ""}
                onChange={(event) => {
                  const val = event.target.value;
                  if (val === "") {
                    updateSetting("player_id", null);
                  } else if (val.length <= 20) {
                    const parsed = Number.parseInt(val, 10);
                    updateSetting("player_id", Math.max(1, Number.isNaN(parsed) ? 1 : parsed));
                  }
                }}
              />

              <Form.Text className="text-muted">Defaults to your ID.</Form.Text>
            </Form.Group>
          </Col>

          {SELECT_FIELDS.map(({ id, label, key, boolean, fallback, options }) => (
            <Col xl={2} key={key}>
              <Form.Group controlId={id}>
                <Form.Label>{label}</Form.Label>
                <Form.Select
                  value={String(settings[key] ?? fallback)}
                  onChange={(e) =>
                    updateSetting(key, boolean ? e.target.value === "true" : e.target.value)
                  }
                >
                  {options.map(([value, text]) => (
                    <option key={value} value={value}>
                      {text}
                    </option>
                  ))}
                </Form.Select>
              </Form.Group>
            </Col>
          ))}

          <Col xl={4}>
            <Form.Group>
              <Form.Label as="div">Year range</Form.Label>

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

              <Form.Text className="text-muted">
                Lower/upper bounds default to {MIN_YEAR}/{MAX_YEAR}
              </Form.Text>
            </Form.Group>
          </Col>
        </Row>
      </Card.Body>
    </Card>
  );
}

export default BasicOptions;
