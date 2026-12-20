import { Form } from "react-bootstrap";
import type {
  ModName,
  RecommendationSettings,
  UpdateSettingFn,
} from "../types/recommendation";

// The checkboxes, in the order that they show. Keep in sync with
// shared/.../Mods.java (verified by SharedConstantsAndFrontendContractTest).
const INDIVIDUAL_MODS: readonly ModName[] = [
  "NM",
  "HD",
  "HR",
  "DT",
  "EZ",
  "HT",
  "FL",
];

// The mod combinations that have variants in the recommender database.
const MOD_COMBINATIONS: ReadonlyArray<readonly ModName[]> = [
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

export interface ModCheckboxesProps {
  settings: Pick<
    RecommendationSettings,
    "mods" | "excluded_mods" | "exact_mods"
  >;
  updateSetting: UpdateSettingFn;
  idPrefix: string;
  compact?: boolean;
}

/**
 * Renders mod filter checkboxes shared by the header quick bar and Advanced Settings modal.
 * In normal mode, each click cycles a mod through required (checked), excluded
 * (indeterminate), and allowed (unchecked). In `exact_mods` mode, checked mods
 * specify an exact variant combination and incompatible mods are disabled.
 */
function ModCheckboxes({
  settings,
  updateSetting,
  idPrefix,
  compact = false,
}: Readonly<ModCheckboxesProps>) {
  const currentMods = settings.mods ?? [];
  const excludedMods = settings.excluded_mods ?? [];
  const exactMods = settings.exact_mods ?? false;

  const isModCompatible = (mod: ModName): boolean => {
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

  const handleModChange = (mod: ModName) => {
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

  return (
    <>
      {INDIVIDUAL_MODS.map((mod) => {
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
            ref={(element: HTMLInputElement | null) => {
              if (element) {
                element.indeterminate = !exactMods && isExcluded;
              }
            }}
            onChange={() => handleModChange(mod)}
          />
        );
      })}
    </>
  );
}

export default ModCheckboxes;
