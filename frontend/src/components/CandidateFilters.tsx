import { Card } from "react-bootstrap";

import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import NumberInput from "./NumberInput";
import "./CandidateFilters.css";

type RangeFilterName =
  | "stars"
  | "bpm"
  | "pp"
  | "cs"
  | "ar"
  | "od"
  | "length"
  | "combo";

// One column for each filter: [setting name (min_<name> / max_<name>), label].
const RANGE_FILTERS: ReadonlyArray<readonly [RangeFilterName, string]> = [
  ["stars", "Stars"],
  ["bpm", "BPM"],
  ["pp", "PP"],
  ["cs", "CS"],
  ["ar", "AR"],
  ["od", "OD"],
  ["length", "Length"],
  ["combo", "Combo"],
];

export interface CandidateFiltersProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings card rendering min/max numeric filter pairs for candidate beatmap attributes.
 */
function CandidateFilters({ settings, updateSetting }: Readonly<CandidateFiltersProps>) {
  return (
    <Card className="mb-0">
      <Card.Header className="py-2">
        <strong className="small">Candidate Filters</strong>
      </Card.Header>
      <Card.Body className="candidate-filters-body py-3">
        <div className="candidate-filters-grid">
          {RANGE_FILTERS.map(([name, label]) => (
            <div key={name}>
              <div className="d-flex gap-2">
                {(["min", "max"] as const).map((bound) => {
                  const key = `${bound}_${name}` as const;

                  return (
                    <NumberInput
                      key={key}
                      label={`${bound === "min" ? "Min" : "Max"} ${label}`}
                      value={settings[key]}
                      onChange={(value) => updateSetting(key, value)}
                      emptyValue={null}
                      className="flex-fill"
                      style={{ minWidth: 0 }}
                      labelClassName="small mb-1"
                    />
                  );
                })}
              </div>
            </div>
          ))}
        </div>
      </Card.Body>
    </Card>
  );
}

export default CandidateFilters;
