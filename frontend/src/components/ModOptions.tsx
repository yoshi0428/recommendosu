import { Card, Form } from "react-bootstrap";
import type {
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";
import { DEFAULT_EXCLUDED_MODS } from "../utils/recommendation";
import ModCheckboxes from "./ModCheckboxes";
import "./SettingsModal.css";

export interface ModOptionsProps {
  settings: RecommendationSettings;
  updateSetting: UpdateSettingFn;
}

/**
 * Settings card for toggling exact-combination mod matching and selecting required/excluded mods.
 */
function ModOptions({ settings, updateSetting }: Readonly<ModOptionsProps>) {
  const exactMods = settings.exact_mods ?? false;

  const handleExactModsChange = (enabled: boolean) => {
    updateSetting("exact_mods", enabled);

    // Clear the mod selection when the mode changes. Exact mode uses only the
    // checked mods, so it removes the default exclusions. Normal mode puts
    // them back.
    updateSetting("mods", []);
    updateSetting("excluded_mods", enabled ? [] : [...DEFAULT_EXCLUDED_MODS]);
  };

  return (
    <Card className="mb-3">
      <Card.Header className="py-2 d-flex align-items-center justify-content-between gap-2">
        <strong className="small">Mods</strong>
        <Form.Check
          type="switch"
          id="exact-mods"
          label="Exact combination"
          checked={exactMods}
          onChange={(event) => handleExactModsChange(event.target.checked)}
          className="mb-0 small"
        />
      </Card.Header>

      <Card.Body className="py-3">
        <div className="mod-options-checks">
          <ModCheckboxes
            settings={settings}
            updateSetting={updateSetting}
            idPrefix="mod-"
          />
        </div>
      </Card.Body>
    </Card>
  );
}

export default ModOptions;
