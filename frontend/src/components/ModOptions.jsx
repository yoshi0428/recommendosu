import { Card, Form } from "react-bootstrap";
import { DEFAULT_EXCLUDED_MODS } from "../utils/recommendation";
import ModCheckboxes from "./ModCheckboxes";
import "./ModOptions.css";

/**
 * Settings card for toggling exact-combination mod matching and selecting required/excluded mods.
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings state.
 * @param {(key: string, value: *) => void} props.updateSetting - Updates a top-level setting.
 * @returns {import("react").JSX.Element} Mod options card.
 */
function ModOptions({ settings, updateSetting }) {
  const exactMods = settings.exact_mods ?? false;

  const handleExactModsChange = (enabled) => {
    updateSetting("exact_mods", enabled);

    // Clear the mod selection when the mode changes. Exact mode uses only the
    // checked mods, so it removes the default exclusions. Normal mode puts
    // them back.
    updateSetting("mods", []);
    updateSetting("excluded_mods", enabled ? [] : [...DEFAULT_EXCLUDED_MODS]);
  };

  return (
    <Card className="mb-4">
      <Card.Header>
        <strong>Mods</strong>
      </Card.Header>

      <Card.Body>
        <Form.Check
          type="switch"
          id="exact-mods"
          label="Exact combination"
          checked={exactMods}
          onChange={(event) => handleExactModsChange(event.target.checked)}
          className="mb-3"
        />

        <div className="mod-options-checks">
          <ModCheckboxes settings={settings} updateSetting={updateSetting} idPrefix="mod-" />
        </div>
      </Card.Body>
    </Card>
  );
}

export default ModOptions;
