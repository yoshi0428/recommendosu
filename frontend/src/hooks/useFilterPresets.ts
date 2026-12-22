import { useCallback, useEffect, useMemo, useState } from "react";

import {
  deleteRemotePreset,
  listRemotePresets,
  saveRemotePreset,
} from "../api/client";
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
const PRESETS_SYNCED_KEY = "recommendosu.filterPresets.synced.v1";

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

  // Sync presets with the backend (shared across devices & linked Discord accounts).
  useEffect(() => {
    let active = true;
    if (typeof listRemotePresets !== "function") {
      return;
    }
    listRemotePresets()
      .then((remote) => {
        if (!active || !Array.isArray(remote)) {
          return;
        }
        if (remote.length > 0) {
          const mapped: FilterPreset[] = remote.map((r) => ({
            id: `remote-${r.name.toLowerCase()}`,
            name: r.name,
            createdAt: r.created_at,
            filters: extractPresetFilters(r.settings),
          }));
          setPresets(mapped);
          saveFilterPresets(mapped);
          return;
        }
        // One-time silent migration of custom local presets when server has none.
        let alreadySynced: boolean;
        try {
          alreadySynced = localStorage.getItem(PRESETS_SYNCED_KEY) === "1";
        } catch {
          alreadySynced = true;
        }
        if (!alreadySynced) {
          const localCustom = loadFilterPresets().filter(
            (p) => !p.id.startsWith("starter-")
          );
          if (localCustom.length > 0 && typeof saveRemotePreset === "function") {
            void Promise.allSettled(
              localCustom.map((p) => saveRemotePreset(p.name, p.filters))
            );
          }
          try {
            localStorage.setItem(PRESETS_SYNCED_KEY, "1");
          } catch {
            // Ignore storage errors.
          }
        }
      })
      .catch(() => {
        // Offline, unauthenticated, or unit-test harness: stay on localStorage cache.
      });
    return () => {
      active = false;
    };
  }, []);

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

      if (typeof saveRemotePreset === "function") {
        void saveRemotePreset(name, filters).catch(() => {
          // Local cache already saved; ignore transient sync errors.
        });
      }

      return { ok: true, preset: savedPreset, overwritten };
    },
    [currentSettings]
  );

  const deletePreset = useCallback((id: string) => {
    let deletedName: string | null = null;
    setPresets((prev) => {
      const found = prev.find((preset) => preset.id === id);
      deletedName = found?.name ?? null;
      const next = prev.filter((preset) => preset.id !== id);
      saveFilterPresets(next);
      return next;
    });
    if (deletedName && typeof deleteRemotePreset === "function") {
      void deleteRemotePreset(deletedName).catch(() => {
        // Ignore transient sync errors.
      });
    }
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
