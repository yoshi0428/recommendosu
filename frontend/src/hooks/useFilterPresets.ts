import { useCallback, useEffect, useMemo, useRef, useState } from "react";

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
} from "../utils/filters";
import { readStorage, writeStorage } from "../utils/storage";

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

function migrateLocalPresetsOnce(): void {
  if (readStorage(PRESETS_SYNCED_KEY, "local", "1") === "1") return;
  const localCustom = loadFilterPresets().filter(
    (p) => !p.id.startsWith("starter-")
  );
  if (localCustom.length > 0) {
    void Promise.allSettled(
      localCustom.map((p) => saveRemotePreset(p.name, p.filters))
    );
  }
  writeStorage(PRESETS_SYNCED_KEY, "1");
}

/**
 * Manages user-saved recommendation filter presets persisted in `localStorage`
 * and synchronized with the backend.
 */
export function useFilterPresets(
  currentSettings: RecommendationSettings
): UseFilterPresetsResult {
  const [presets, setPresets] = useState<FilterPreset[]>(() =>
    loadFilterPresets()
  );
  const presetsRef = useRef(presets);

  const commitPresets = useCallback((next: FilterPreset[]) => {
    presetsRef.current = next;
    setPresets(next);
    saveFilterPresets(next);
  }, []);

  useEffect(() => {
    let active = true;
    listRemotePresets()
      .then((remote) => {
        if (!active || !Array.isArray(remote)) return;
        if (remote.length > 0) {
          commitPresets(
            remote.map((r) => ({
              id: `remote-${r.name.toLowerCase()}`,
              name: r.name,
              createdAt: r.created_at,
              filters: extractPresetFilters(r.settings),
            }))
          );
          return;
        }
        migrateLocalPresetsOnce();
      })
      .catch(() => {
        // Offline, unauthenticated, or unit-test harness: stay on localStorage cache.
      });
    return () => {
      active = false;
    };
  }, [commitPresets]);

  const savePreset = useCallback(
    (
      rawName: string,
      settings: Partial<RecommendationFilters> | RecommendationSettings = currentSettings
    ): SavePresetResult => {
      const name = normalizePresetName(rawName);
      if (!name) return { ok: false, reason: "empty" };

      const filters = extractPresetFilters(settings);
      const prev = presetsRef.current;
      const lower = name.toLowerCase();
      const existingIndex = prev.findIndex((p) => p.name.toLowerCase() === lower);

      const overwritten = existingIndex >= 0;
      const savedPreset: FilterPreset = overwritten
        ? { ...prev[existingIndex], name, filters }
        : {
            id: `preset-${crypto.randomUUID()}`,
            name,
            createdAt: new Date().toISOString(),
            filters,
          };
      const next = overwritten
        ? prev.map((p, idx) => (idx === existingIndex ? savedPreset : p))
        : [...prev, savedPreset];

      commitPresets(next);
      void saveRemotePreset(name, filters).catch(() => {});
      return { ok: true, preset: savedPreset, overwritten };
    },
    [currentSettings, commitPresets]
  );

  const deletePreset = useCallback(
    (id: string) => {
      const prev = presetsRef.current;
      const found = prev.find((preset) => preset.id === id);
      commitPresets(prev.filter((preset) => preset.id !== id));
      if (found) void deleteRemotePreset(found.name).catch(() => {});
    },
    [commitPresets]
  );

  const activePresetId = useMemo(() => {
    if (areFiltersEqual(currentSettings, DEFAULT_FILTERS)) {
      return DEFAULT_PRESET_ID;
    }
    return (
      presets.find((preset) => areFiltersEqual(currentSettings, preset.filters))
        ?.id ?? null
    );
  }, [presets, currentSettings]);

  return { presets, activePresetId, savePreset, deletePreset };
}
