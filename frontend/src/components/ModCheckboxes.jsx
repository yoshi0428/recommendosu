import { Form } from "react-bootstrap";

// The checkboxes, in the order that they show. Keep in sync with
// shared/.../Mods.java (verified by SharedConstantsAndFrontendContractTest).
const INDIVIDUAL_MODS = ["NM", "HD", "HR", "DT", "EZ", "HT", "FL"];

// The mod combinations that have variants in the recommender database.
const MOD_COMBINATIONS = [
  ["HD"],
  ["HR"],
  ["DT"],
  ["EZ"],
  ["HT"],
  ["FL"],
  ["HD", "HR"],
  ["HD", "DT"],
  ["HD", "HR", "DT"],
  ["HR", "DT"],
  ["EZ", "DT"],
  ["EZ", "HD"],
  ["EZ", "HT"],
  ["HD", "HT"],
  ["HR", "HT"],
  ["HD", "HR", "FL"],
  ["HD", "FL"],
  ["HR", "FL"],
  ["DT", "FL"],
];

/**
 * Renders mod filter checkboxes shared by the header quick bar and Advanced Settings modal.
 * In normal mode, each click cycles a mod through required (checked), excluded
 * (indeterminate), and allowed (unchecked). In `exact_mods` mode, checked mods
 * specify an exact variant combination and incompatible mods are disabled.
 *
 * @param {object} props
 * @param {object} props.settings - Current recommendation settings (`mods`, `excluded_mods`, `exact_mods`).
 * @param {(key: string, value: *) => void} props.updateSetting - Updates a top-level setting.
 * @param {string} props.idPrefix - Prefix ensuring unique checkbox IDs across header and modal instances.
 * @param {boolean} [props.compact=false] - Applies tighter spacing for the header toolbar.
 * @returns {import("react").JSX.Element[]} List of inline mod checkboxes.
 */
function ModCheckboxes({ settings, updateSetting, idPrefix, compact = false }) {
  const currentMods = settings.mods ?? [];
  const excludedMods = settings.excluded_mods ?? [];
  const exactMods = settings.exact_mods ?? false;

  const isModCompatible = (mod) => {
    if (!exactMods || currentMods.length === 0) return true;
    if (currentMods.includes(mod)) return true;
    if (mod === "NM" || currentMods.includes("NM")) return false;

    const proposedMods = [...currentMods, mod];

    return MOD_COMBINATIONS.some(
      (mods) =>
        mods.length === proposedMods.length &&
        mods.every((m) => proposedMods.includes(m))
    );
  };

  const handleModChange = (mod) => {
    const isRequired = currentMods.includes(mod);
    const isExcluded = excludedMods.includes(mod);

    if (isRequired) {
      updateSetting(
        "mods",
        currentMods.filter((m) => m !== mod)
      );

      // Required -> excluded. (Exact mode has no exclusions.)
      if (!exactMods && !isExcluded) {
        updateSetting("excluded_mods", [...excludedMods, mod]);
      }
      return;
    }

    // Excluded -> allowed
    if (isExcluded && !exactMods) {
      updateSetting(
        "excluded_mods",
        excludedMods.filter((m) => m !== mod)
      );
      return;
    }

    // Allowed -> required
    updateSetting("mods", [...currentMods, mod]);
  };

  return INDIVIDUAL_MODS.map((mod) => {
    const isRequired = currentMods.includes(mod);
    const isExcluded = excludedMods.includes(mod);
    const isDisabled = exactMods && !isModCompatible(mod);

    return (
      <Form.Check
        inline
        type="checkbox"
        id={`${idPrefix}${mod}`}
        label={mod}
        key={mod}
        checked={isRequired && !isExcluded}
        disabled={isDisabled}
        className={compact ? "mb-0" : undefined}
        style={
          compact
            ? { cursor: isDisabled ? "not-allowed" : "pointer" }
            : undefined
        }
        // HTML checkboxes expose `indeterminate` only as a DOM property, not a JSX attribute.
        ref={(element) => {
          if (element) {
            element.indeterminate = !exactMods && isExcluded;
          }
        }}
        onChange={() => handleModChange(mod)}
      />
    );
  });
}

export default ModCheckboxes;
