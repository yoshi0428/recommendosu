import { Fragment } from "react";
import { Card, Col, Row } from "react-bootstrap";

import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import NumberInput from "./NumberInput";

type ScoringFieldKey =
  | "top_weight"
  | "recent_weight"
  | "pp_weight"
  | "ability_top_weight"
  | "ability_recent_weight"
  | "ability_pp_weight"
  | "recency_half_life_days";

// [heading, [[setting, label], ...]]
const SECTIONS: ReadonlyArray<
  readonly [string, ReadonlyArray<readonly [ScoringFieldKey, string]>]
> = [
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

export interface ScoringOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings card for configuring mod interaction weights and ability profile parameters.
 */
function ScoringOptions({ settings, updateSetting }: Readonly<ScoringOptionsProps>) {
  return (
    <Card className="mb-0">
      <Card.Header className="py-2">
        <strong className="small">Scoring &amp; Ability</strong>
      </Card.Header>
      <Card.Body className="py-3">
        {SECTIONS.map(([heading, fields], idx) => (
          <Fragment key={heading}>
            <h6 className="small fw-semibold mb-2">{heading}</h6>

            <Row className={`g-2 g-md-3${idx < SECTIONS.length - 1 ? " mb-3" : ""}`}>
              {fields.map(([key, label]) => (
                <Col xs={6} md={3} key={key}>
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
