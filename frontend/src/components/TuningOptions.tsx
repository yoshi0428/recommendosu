import { Fragment } from "react";
import { Card, Col, Row } from "react-bootstrap";

import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import {
  DIFFICULTY_FEATURE_FIELDS,
  NESTED_DIFFICULTY_GROUPS,
  SCORING_SECTIONS,
} from "../utils/recommendation";
import NumberInput from "./NumberInput";

export interface TuningOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings cards for tuning per-feature difficulty floors/weights and
 * scoring/ability profile parameters.
 */
function TuningOptions({ settings, updateSetting }: Readonly<TuningOptionsProps>) {
  return (
    <>
      <Card className="mb-3">
        <Card.Header className="py-2">
          <strong className="small">Difficulty Profile</strong>
        </Card.Header>
        <Card.Body className="py-3">
          <p className="small text-body-secondary mb-3">
            Controls how strongly the recommender compares a candidate&apos;s
            difficulty to the player&apos;s estimated ability.
          </p>

          {NESTED_DIFFICULTY_GROUPS.map((group, idx) => (
            <div key={group.key}>
              <h6 className="small fw-semibold mb-2">{group.title}</h6>
              <Row
                className={`g-2 g-md-3${
                  idx < NESTED_DIFFICULTY_GROUPS.length - 1 ? " mb-3" : ""
                }`}
              >
                {DIFFICULTY_FEATURE_FIELDS.map(({ key, label }) => (
                  <Col xs={6} md={3} key={key}>
                    <NumberInput
                      label={label}
                      value={settings[group.key][key]}
                      onChange={(value) =>
                        updateSetting(group.key, {
                          ...settings[group.key],
                          [key]: value,
                        })
                      }
                    />
                  </Col>
                ))}
              </Row>
            </div>
          ))}
        </Card.Body>
      </Card>

      <Card className="mb-0">
        <Card.Header className="py-2">
          <strong className="small">Scoring &amp; Ability</strong>
        </Card.Header>
        <Card.Body className="py-3">
          {SCORING_SECTIONS.map(([heading, fields], idx) => (
            <Fragment key={heading}>
              <h6 className="small fw-semibold mb-2">{heading}</h6>
              <Row
                className={`g-2 g-md-3${
                  idx < SCORING_SECTIONS.length - 1 ? " mb-3" : ""
                }`}
              >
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
    </>
  );
}

export default TuningOptions;
