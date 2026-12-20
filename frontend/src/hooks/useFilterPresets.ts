import { useCallback, useMemo, useState } from "react";

import type {
  FilterPreset,
  RecommendationFilters,
  RecommendationSettings,
} from "../types/recommendation";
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

export type SavePresetResult =
  | { ok: false; reason: "empty" }
  | { ok: true; preset: FilterPreset | null; overwritten: boolean };

export interface UseFilterPresetsResult {
  presets: FilterPreset[];
  activePresetId: string | null;
  savePreset: (
    rawName: string,
    settings?: Partial<RecommendationFilters> | RecommendationSettings
  ) => SavePresetResult;
  deletePreset: (id: string) => void;
}

/**
 * Manages user-saved recommendation filter presets persisted in `localStorage`.
 */
export function useFilterPresets(
  currentSettings: RecommendationSettings
): UseFilterPresetsResult {
  const [presets, setPresets] = useState<FilterPreset[]>(() =>
    loadFilterPresets()
  );

  const savePreset = useCallback(
    (
      rawName: string,
      settings: Partial<RecommendationFilters> | RecommendationSettings = currentSettings
    ): SavePresetResult => {
      const name = normalizePresetName(rawName);
      if (!name) {
        return { ok: false, reason: "empty" };
      }

      const filters = extractPresetFilters(settings);
      let savedPreset: FilterPreset | null = null;
      let overwritten = false;

      setPresets((prev) => {
        const lower = name.toLowerCase();
        const existingIndex = prev.findIndex(
          (p) => p.name.toLowerCase() === lower
        );

        let next: FilterPreset[];
        if (existingIndex >= 0) {
          overwritten = true;
          const updated: FilterPreset = {
            ...prev[existingIndex],
            name,
            filters,
          };
          savedPreset = updated;
          next = prev.map((p, idx) => (idx === existingIndex ? updated : p));
        } else {
          const created: FilterPreset = {
            id: `preset-${crypto.randomUUID()}`,
            name,
            createdAt: new Date().toISOString(),
            filters,
          };
          savedPreset = created;
          next = [...prev, created];
        }

        saveFilterPresets(next);
        return next;
      });

      return { ok: true, preset: savedPreset, overwritten };
    },
    [currentSettings]
  );

  const deletePreset = useCallback((id: string) => {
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

    const match = presets.find((preset) =>
      areFiltersEqual(currentSettings, preset.filters)
    );
    return match ? match.id : null;
  }, [presets, currentSettings]);

  return {
    presets,
    activePresetId,
    savePreset,
    deletePreset,
  };
}
