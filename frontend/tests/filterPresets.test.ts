import { describe, expect, it } from "vitest";

import {
  MAX_PRESET_NAME_LENGTH,
  PRESETS_STORAGE_KEY,
  applyPresetFilters,
  areFiltersEqual,
  createStarterPresets,
  extractPresetFilters,
  loadFilterPresets,
  normalizePresetName,
  saveFilterPresets,
  summarizePresetFilters,
} from "@/utils/filterPresets";
import { stubStorage } from "./setup";

describe("filterPresets utilities", () => {
  it("trims preset names and caps them at 24 characters", () => {
    expect(normalizePresetName("   ")).toBe("");
    expect(normalizePresetName(null)).toBe("");
    expect(normalizePresetName("  DT Farm  ")).toBe("DT Farm");

    const longName = "  Very Long Preset Name Exceeding Limit  ";
    const normalized = normalizePresetName(longName);
    expect(normalized).toHaveLength(MAX_PRESET_NAME_LENGTH);
    expect(normalized).toBe("Very Long Preset Name Ex");
  });

  it("extracts all UI-editable settings except player_id", () => {
    const filters = extractPresetFilters({
      player_id: 999,
      beatmap_status: "ranked",
      mods: ["DT", "HD"],
      min_bpm: 200,
      exact_mods: true,
      top_weight: 5.5,
      difficulty_feature_weights: {
        star_rating: 6.0,
        ar: 2.0,
        od: 1.0,
        bpm: 0.5,
      },
    });

    expect(filters).not.toHaveProperty("player_id");
    expect(filters.beatmap_status).toBe("ranked");
    expect(filters.mods).toEqual(["DT", "HD"]);
    expect(filters.min_bpm).toBe(200);
    expect(filters.exact_mods).toBe(true);
    expect(filters.top_weight).toBe(5.5);
    expect(filters.difficulty_feature_weights.star_rating).toBe(6.0);

    const applied = applyPresetFilters(filters, 42);
    expect(applied.player_id).toBe(42);
    expect(applied.min_bpm).toBe(200);
  });

  it("compares filter equivalence regardless of player_id or mod order", () => {
    const a = { player_id: 1, mods: ["HD", "DT"] as const, min_bpm: 180 };
    const b = { player_id: 2, mods: ["DT", "HD"] as const, min_bpm: 180 };
    const c = { player_id: 1, mods: ["DT"] as const, min_bpm: 180 };

    expect(
      areFiltersEqual(
        { ...a, mods: [...a.mods] },
        { ...b, mods: [...b.mods] }
      )
    ).toBe(true);
    expect(
      areFiltersEqual(
        { ...a, mods: [...a.mods] },
        { ...c, mods: [...c.mods] }
      )
    ).toBe(false);
  });

  it("seeds starter presets on first visit and persists empty array when all are deleted", () => {
    stubStorage("localStorage");

    const firstVisit = loadFilterPresets();
    expect(firstVisit.map((p) => p.name)).toEqual([
      "DT Farm",
      "200+ BPM Streams",
      "NM Comfort",
    ]);

    saveFilterPresets([]);
    expect(loadFilterPresets()).toEqual([]);
  });

  it("falls back gracefully on corrupted or incompatible localStorage payloads", () => {
    stubStorage("localStorage");

    window.localStorage.setItem(PRESETS_STORAGE_KEY, "{not-valid-json");
    expect(loadFilterPresets()).toEqual(createStarterPresets());

    window.localStorage.setItem(
      PRESETS_STORAGE_KEY,
      JSON.stringify({ wrong: "shape" })
    );
    expect(loadFilterPresets()).toEqual(createStarterPresets());

    window.localStorage.setItem(
      PRESETS_STORAGE_KEY,
      JSON.stringify([{ bad: true }, 123])
    );
    expect(loadFilterPresets()).toEqual(createStarterPresets());
  });

  it("supports persisting an unlimited number of custom presets", () => {
    stubStorage("localStorage");
    const manyPresets = Array.from({ length: 15 }, (_, index) => ({
      id: `custom-${index}`,
      name: `Preset ${index + 1}`,
      createdAt: "2026-01-01T00:00:00.000Z",
      filters: extractPresetFilters({ min_bpm: 150 + index * 5 }),
    }));

    saveFilterPresets(manyPresets);
    const loaded = loadFilterPresets();
    expect(loaded).toHaveLength(15);
    expect(loaded[14].filters.min_bpm).toBe(220);
  });

  it("summarizes only non-default settings for delete confirmation display", () => {
    expect(summarizePresetFilters({})).toEqual([]);

    const summary = summarizePresetFilters({
      beatmap_status: "ranked",
      mods: ["DT", "HD"],
      min_bpm: 200,
      min_stars: 6.0,
      max_stars: 7.5,
      top_weight: 4.5,
    });

    expect(summary).toEqual([
      { label: "Map Status", value: "Ranked" },
      { label: "Mods", value: "DT, HD" },
      { label: "Stars", value: "6 – 7.5" },
      { label: "BPM", value: "≥ 200" },
      { label: "Top Play Weight", value: "4.5" },
    ]);
  });

  it("sanitizes invalid inputs, handles storage errors, and summarizes all filter branches", () => {
    // Non-object / array input falls back to defaults.
    expect(extractPresetFilters(null)).toEqual(extractPresetFilters({}));
    expect(extractPresetFilters([])).toEqual(extractPresetFilters({}));

    // Invalid mods, non-finite numbers, invalid status, and invalid nested objects are sanitized.
    const sanitized = extractPresetFilters({
      mods: ["DT", "DT", "INVALID", 123],
      excluded_mods: "not-an-array",
      beatmap_status: "invalid_status",
      exclude_already_played: "not-bool",
      top_weight: Number.NaN,
      min_bpm: Number.POSITIVE_INFINITY,
      difficulty_std_floors: "bad",
      difficulty_feature_weights: { star_rating: 7.5, ar: Number.NaN },
    });
    expect(sanitized.mods).toEqual(["DT"]);
    expect(sanitized.beatmap_status).toBe("all");
    expect(sanitized.exclude_already_played).toBe(true);
    expect(sanitized.min_bpm).toBeNull();
    expect(sanitized.difficulty_feature_weights.star_rating).toBe(7.5);

    // areFiltersEqual detects differences in excluded_mods, nested maps, and scalar fields.
    expect(
      areFiltersEqual(
        { excluded_mods: ["FL"] },
        { excluded_mods: ["EZ"] }
      )
    ).toBe(false);
    expect(
      areFiltersEqual(
        {
          difficulty_feature_weights: {
            star_rating: 5,
            ar: 1,
            od: 1,
            bpm: 1,
          },
        },
        {
          difficulty_feature_weights: {
            star_rating: 6,
            ar: 1,
            od: 1,
            bpm: 1,
          },
        }
      )
    ).toBe(false);
    expect(areFiltersEqual({ min_bpm: 180 }, { min_bpm: 200 })).toBe(false);

    // Storage errors are handled gracefully.
    const throwingStorage = {
      getItem: () => {
        throw new Error("denied");
      },
      setItem: () => {
        throw new Error("quota");
      },
    } as unknown as Storage;
    expect(loadFilterPresets(throwingStorage)).toEqual(createStarterPresets());
    expect(() => saveFilterPresets([], throwingStorage)).not.toThrow();

    // Missing/invalid id/createdAt/filters and duplicate IDs in stored presets.
    stubStorage("localStorage");
    window.localStorage.setItem(
      PRESETS_STORAGE_KEY,
      JSON.stringify([
        { id: "dup", name: "Valid 1", createdAt: "2026-01-01", filters: { min_bpm: 180 } },
        { id: "dup", name: "Duplicate ID", createdAt: "2026-01-01", filters: { min_bpm: 190 } },
        { id: "__default__", name: "Default ID Replaced", filters: { min_bpm: 200 } },
        { id: "no-filters", name: "No Filters", filters: null },
      ])
    );
    const loaded = loadFilterPresets();
    expect(loaded).toHaveLength(2);
    expect(loaded[0].id).toBe("dup");
    expect(loaded[1].id).toMatch(/^preset-/);

    // Summarize exact_mods, excluded_mods, max-only range, boolean toggles, and difficulty overrides.
    expect(
      summarizePresetFilters({
        exclude_already_played: false,
        exclude_recent_plays: true,
        exact_mods: true,
        mods: [],
        max_bpm: 180,
        difficulty_std_floors: {
          star_rating: 0.99,
          ar: 0.5,
          od: 0.5,
          bpm: 10,
        },
      })
    ).toEqual(
      expect.arrayContaining([
        { label: "Already Played", value: "Include" },
        { label: "Recent Plays", value: "Exclude" },
        { label: "Exact Mods", value: "Any" },
        { label: "BPM", value: "≤ 180" },
      ])
    );

    expect(
      summarizePresetFilters({
        excluded_mods: [],
      })
    ).toEqual([{ label: "Excluded Mods", value: "None" }]);

    expect(
      summarizePresetFilters({
        excluded_mods: ["DT"],
      })
    ).toEqual([{ label: "Excluded Mods", value: "DT" }]);
  });
});
