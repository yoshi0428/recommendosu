import { Card, Col, Row } from "react-bootstrap";

import type {
  DifficultyFeatureKey,
  NestedDifficultySettingKey,
  RecommendationSettings,
  UpdateNestedSettingFn,
} from "../types/recommendation";
import NumberInput from "./NumberInput";

const DIFFICULTY_FEATURES: ReadonlyArray<readonly [DifficultyFeatureKey, string]> = [
  ["star_rating", "Star Rating"],
  ["ar", "AR"],
  ["od", "OD"],
  ["bpm", "BPM"],
];

interface FeatureInputsProps {
  settings: RecommendationSettings;
  setting: NestedDifficultySettingKey;
  updateNestedSetting: UpdateNestedSettingFn;
  className?: string;
}

function FeatureInputs({
  settings,
  setting,
  updateNestedSetting,
  className,
}: Readonly<FeatureInputsProps>) {
  return (
    <Row className={className}>
      {DIFFICULTY_FEATURES.map(([key, label]) => (
        <Col xs={6} md={3} key={key}>
          <NumberInput
            label={label}
            value={settings[setting][key]}
            onChange={(value) => updateNestedSetting(setting, key, value)}
          />
        </Col>
      ))}
    </Row>
  );
}

export interface DifficultyProfileProps {
  settings: RecommendationSettings;
  updateNestedSetting: UpdateNestedSettingFn;
}

/**
 * Settings card for tuning per-feature difficulty standard deviation floors and weights.
 */
function DifficultyProfile({
  settings,
  updateNestedSetting,
}: Readonly<DifficultyProfileProps>) {
  return (
    <Card className="mb-3">
      <Card.Header className="py-2">
        <strong className="small">Difficulty Profile</strong>
      </Card.Header>
      <Card.Body className="py-3">
        <p className="small text-body-secondary mb-3">
          Controls how strongly the recommender compares a candidate&apos;s
          difficulty to the player&apos;s estimated ability.
        </p>

        <h6 className="small fw-semibold mb-2">
          Difficulty Standard Deviation Floors
        </h6>
        <FeatureInputs
          settings={settings}
          setting="difficulty_std_floors"
          updateNestedSetting={updateNestedSetting}
          className="g-2 g-md-3 mb-3"
        />

        <h6 className="small fw-semibold mb-2">Difficulty Feature Weights</h6>
        <FeatureInputs
          settings={settings}
          setting="difficulty_feature_weights"
          updateNestedSetting={updateNestedSetting}
          className="g-2 g-md-3"
        />
      </Card.Body>
    </Card>
  );
}

export default DifficultyProfile;
