import { Fragment } from "react";
import { Card, Col, Row } from "react-bootstrap";

import NumberInput from "./NumberInput";

// [heading, [[setting, label], ...]]
const SECTIONS = [
  [
    "Mod Interaction Weights",
    [
      ["top_weight", "Top Play Weight"],
      ["recent_weight", "Recent Play Weight"],
      ["pp_weight", "PP Weight"],
    ],
  ],
  [
    "Ability Profile",
    [
      ["ability_top_weight", "Top Play Ability Weight"],
      ["ability_recent_weight", "Recent Play Ability Weight"],
      ["ability_pp_weight", "PP Ability Weight"],
      ["recency_half_life_days", "Recency Half-Life (days)"],
    ],
  ],
];

/**
 * Settings card for configuring mod interaction weights and ability profile parameters.
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings state.
 * @param {(key: string, value: number) => void} props.updateSetting - Updates a numeric scoring weight.
 * @returns {import("react").JSX.Element} Scoring and ability options card.
 */
function ScoringOptions({ settings, updateSetting }) {
  return (
    <Card className="mb-4">
      <Card.Header>
        <strong>Scoring & Ability</strong>
      </Card.Header>
      <Card.Body>
        {SECTIONS.map(([heading, fields]) => (
          <Fragment key={heading}>
            <h6>{heading}</h6>

            <Row className="g-3 mb-4">
              {fields.map(([key, label]) => (
                <Col xl={3} key={key}>
                  <NumberInput
                    label={label}
                    value={settings[key]}
                    onChange={(value) => updateSetting(key, value)}
                  />
                </Col>
              ))}
            </Row>
          </Fragment>
        ))}
      </Card.Body>
    </Card>
  );
}

export default ScoringOptions;
