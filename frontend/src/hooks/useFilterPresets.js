import { useCallback, useMemo, useState } from "react";

import {
  DEFAULT_PRESET_ID,
  areFiltersEqual,
  createDefaultFilters,
  extractPresetFilters,
  loadFilterPresets,
  normalizePresetName,
  saveFilterPresets,
} from "../utils/filterPresets";

const DEFAULT_FILTERS = createDefaultFilters();

/**
 * Manages user-saved recommendation filter presets persisted in `localStorage`.
 *
 * @param {object} currentSettings - Active recommendation settings state.
 * @returns {{
 *   presets: Array<{ id: string, name: string, createdAt: string, filters: object }>,
 *   activePresetId: string | null,
 *   savePreset: (rawName: string, settings?: object) => { ok: boolean, preset?: object, overwritten?: boolean, reason?: string },
 *   deletePreset: (id: string) => void
 * }} Preset list, active preset match, and mutation handlers.
 */
export function useFilterPresets(currentSettings) {
  const [presets, setPresets] = useState(() => loadFilterPresets());

  const savePreset = useCallback(
    (rawName, settings = currentSettings) => {
      const name = normalizePresetName(rawName);
      if (!name) {
        return { ok: false, reason: "empty" };
      }

      const filters = extractPresetFilters(settings);
      let savedPreset = null;
      let overwritten = false;

      setPresets((prev) => {
        const lower = name.toLowerCase();
        const existingIndex = prev.findIndex((p) => p.name.toLowerCase() === lower);

        let next;
        if (existingIndex >= 0) {
          overwritten = true;
          savedPreset = { ...prev[existingIndex], name, filters };
          next = prev.map((p, idx) => (idx === existingIndex ? savedPreset : p));
        } else {
          savedPreset = {
            id: `preset-${crypto.randomUUID()}`,
            name,
            createdAt: new Date().toISOString(),
            filters,
          };
          next = [...prev, savedPreset];
        }

        saveFilterPresets(next);
        return next;
      });

      return { ok: true, preset: savedPreset, overwritten };
    },
    [currentSettings]
  );

  const deletePreset = useCallback((id) => {
    setPresets((prev) => {
      const next = prev.filter((preset) => preset.id !== id);
      saveFilterPresets(next);
      return next;
    });
  }, []);

  const activePresetId = useMemo(() => {
    if (areFiltersEqual(currentSettings, DEFAULT_FILTERS)) {
      return DEFAULT_PRESET_ID;
    }

    const match = presets.find((preset) => areFiltersEqual(currentSettings, preset.filters));
    return match ? match.id : null;
  }, [presets, currentSettings]);

  return {
    presets,
    activePresetId,
    savePreset,
    deletePreset,
  };
}
