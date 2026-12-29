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
  parseFiltersFromSearchParams,
  parseSeedFromSearchParams,
  saveFilterPresets,
  serializeFiltersToSearchParams,
  summarizePresetFilters,
} from "@/utils/filters";
import {
  BEATMAP_STATUSES,
  DEFAULT_EXCLUDED_MODS,
  computeRelativeDateCutoff,
  createDefaultSettings,
  formatUtcDate,
  sanitizeBeatmapDate,
} from "@/utils/recommendation";
import { stubStorage } from "./setup";

describe("createDefaultSettings", () => {
  it("returns fresh independent copies with default exclusions and omits backend-only keys", () => {
    const first = createDefaultSettings();
    const second = createDefaultSettings();

    expect(first.beatmap_statuses).toEqual(["ranked", "loved"]);
    expect(first.mods).toEqual([]);
    expect(first.excluded_mods).toEqual(["EZ", "HT", "FL"]);

    first.excluded_mods.push("DT");
    first.difficulty_std_floors.star_rating = 99;
    first.difficulty_feature_weights.ar = 0;

    expect(second.excluded_mods).toEqual(["EZ", "HT", "FL"]);
    expect(DEFAULT_EXCLUDED_MODS).toEqual(["EZ", "HT", "FL"]);
    expect(second.difficulty_std_floors.star_rating).toBe(0.35);
    expect(second.difficulty_feature_weights.ar).toBe(1.5);

    for (const key of [
      "goal",
      "limit",
      "similarity_feature_weights",
      "recommendation_config",
      "feature_target_z",
      "feature_max_z",
    ]) {
      expect(first, key).not.toHaveProperty(key);
    }
  });
});

describe("filters schema, presets, URLs, and summaries", () => {
  it("normalizes preset names and extracts/migrates all filter fields except player_id", () => {
    expect(normalizePresetName("   ")).toBe("");
    expect(normalizePresetName(null)).toBe("");
    expect(normalizePresetName("  DT Farm  ")).toBe("DT Farm");

    const capped = normalizePresetName("  Very Long Preset Name Exceeding Limit  ");
    expect(capped).toHaveLength(MAX_PRESET_NAME_LENGTH);
    expect(capped).toBe("Very Long Preset Name Ex");

    const filters = extractPresetFilters({
      player_id: 999,
      beatmap_statuses: ["ranked", "graveyard"],
      mods: ["DT", "HD"],
      min_bpm: 200,
      exact_mods: true,
      top_weight: 5.5,
      difficulty_feature_weights: { star_rating: 6.0, ar: 2.0, od: 1.0, bpm: 0.5 },
    });
    expect(filters).not.toHaveProperty("player_id");
    expect(filters.beatmap_statuses).toEqual(["ranked", "graveyard"]);
    expect(filters.mods).toEqual(["DT", "HD"]);
    expect(filters.min_bpm).toBe(200);
    expect(filters.exact_mods).toBe(true);
    expect(filters.top_weight).toBe(5.5);
    expect(filters.difficulty_feature_weights.star_rating).toBe(6.0);

    // Legacy beatmap_status and min_year/max_year migrate seamlessly.
    expect(extractPresetFilters({ beatmap_status: "loved" }).beatmap_statuses).toEqual(["loved"]);
    expect(extractPresetFilters({ beatmap_status: "all" }).beatmap_statuses).toEqual(["ranked", "loved"]);
    const migratedYears = extractPresetFilters({ min_year: 2018, max_year: 2024 });
    expect(migratedYears.min_date).toBe("2018-01-01");
    expect(migratedYears.max_date).toBe("2024-12-31");
    expect(summarizePresetFilters(migratedYears)).toEqual([{ label: "Date", value: "2018 – 2024" }]);

    const applied = applyPresetFilters(filters, 42);
    expect(applied.player_id).toBe(42);
    expect(applied.min_bpm).toBe(200);
  });

  it("compares filter equivalence ignoring player_id and array order", () => {
    expect(
      areFiltersEqual(
        { player_id: 1, mods: ["HD", "DT"], min_bpm: 180 },
        { player_id: 2, mods: ["DT", "HD"], min_bpm: 180 }
      )
    ).toBe(true);
    expect(areFiltersEqual({ mods: ["HD", "DT"] }, { mods: ["DT"] })).toBe(false);
    expect(areFiltersEqual({ excluded_mods: ["FL"] }, { excluded_mods: ["EZ"] })).toBe(false);
    expect(
      areFiltersEqual(
        { difficulty_feature_weights: { star_rating: 5, ar: 1, od: 1, bpm: 1 } },
        { difficulty_feature_weights: { star_rating: 6, ar: 1, od: 1, bpm: 1 } }
      )
    ).toBe(false);
    expect(areFiltersEqual({ min_bpm: 180 }, { min_bpm: 200 })).toBe(false);
  });

  it("seeds starter presets, persists empty/large lists, and recovers from corrupted or throwing storage", () => {
    stubStorage("localStorage");
    expect(loadFilterPresets().map((p) => p.name)).toEqual([
      "DT Farm",
      "200+ BPM Streams",
      "NM Comfort",
    ]);

    saveFilterPresets([]);
    expect(loadFilterPresets()).toEqual([]);

    for (const bad of ["{not-valid-json", JSON.stringify({ wrong: "shape" }), JSON.stringify([{ bad: true }, 123])]) {
      window.localStorage.setItem(PRESETS_STORAGE_KEY, bad);
      expect(loadFilterPresets()).toEqual(createStarterPresets());
    }

    const many = Array.from({ length: 15 }, (_, i) => ({
      id: `custom-${i}`,
      name: `Preset ${i + 1}`,
      createdAt: "2026-01-01T00:00:00.000Z",
      filters: extractPresetFilters({ min_bpm: 150 + i * 5 }),
    }));
    saveFilterPresets(many);
    const loadedMany = loadFilterPresets();
    expect(loadedMany).toHaveLength(15);
    expect(loadedMany[14].filters.min_bpm).toBe(220);

    // Deduplicates IDs, replaces sentinel ID, and drops malformed entries.
    window.localStorage.setItem(
      PRESETS_STORAGE_KEY,
      JSON.stringify([
        { id: "dup", name: "Valid 1", createdAt: "2026-01-01", filters: { min_bpm: 180 } },
        { id: "dup", name: "Duplicate ID", createdAt: "2026-01-01", filters: { min_bpm: 190 } },
        { id: "__default__", name: "Default ID Replaced", filters: { min_bpm: 200 } },
        { id: "no-filters", name: "No Filters", filters: null },
      ])
    );
    const deduped = loadFilterPresets();
    expect(deduped).toHaveLength(2);
    expect(deduped[0].id).toBe("dup");
    expect(deduped[1].id).toMatch(/^preset-/);

    const throwingStorage = {
      getItem: () => { throw new Error("denied"); },
      setItem: () => { throw new Error("quota"); },
    } as unknown as Storage;
    expect(loadFilterPresets(throwingStorage)).toEqual(createStarterPresets());
    expect(() => saveFilterPresets([], throwingStorage)).not.toThrow();
  });

  it("sanitizes invalid inputs and summarizes all non-default filter branches", () => {
    expect(extractPresetFilters(null)).toEqual(extractPresetFilters({}));
    expect(extractPresetFilters([])).toEqual(extractPresetFilters({}));

    const sanitized = extractPresetFilters({
      mods: ["DT", "DT", "INVALID", 123],
      excluded_mods: "not-an-array",
      beatmap_statuses: ["invalid_status"],
      exclude_already_played: "not-bool",
      top_weight: Number.NaN,
      min_bpm: Number.POSITIVE_INFINITY,
      difficulty_std_floors: "bad",
      difficulty_feature_weights: { star_rating: 7.5, ar: Number.NaN },
    });
    expect(sanitized.mods).toEqual(["DT"]);
    expect(sanitized.beatmap_statuses).toEqual(["ranked", "loved"]);
    expect(sanitized.exclude_already_played).toBe(true);
    expect(sanitized.min_bpm).toBeNull();
    expect(sanitized.difficulty_feature_weights.star_rating).toBe(7.5);

    expect(summarizePresetFilters({})).toEqual([]);
    expect(
      summarizePresetFilters({
        beatmap_statuses: ["ranked"],
        mods: ["DT", "HD"],
        min_bpm: 200,
        min_stars: 6.0,
        max_stars: 7.5,
        top_weight: 4.5,
      })
    ).toEqual([
      { label: "Map Status", value: "Ranked" },
      { label: "Mods", value: "DT, HD" },
      { label: "Stars", value: "6 – 7.5" },
      { label: "BPM", value: "≥ 200" },
      { label: "Top Play Weight", value: "4.5" },
    ]);

    expect(summarizePresetFilters({ beatmap_statuses: ["qualified", "pending", "wip", "graveyard"] })).toEqual([
      { label: "Map Status", value: "Unranked" },
    ]);
    expect(summarizePresetFilters({ beatmap_statuses: [...BEATMAP_STATUSES] })).toEqual([
      { label: "Map Status", value: "All" },
    ]);
    expect(summarizePresetFilters({ excluded_mods: [] })).toEqual([{ label: "Excluded Mods", value: "None" }]);
    expect(summarizePresetFilters({ excluded_mods: ["DT"] })).toEqual([{ label: "Excluded Mods", value: "DT" }]);
    expect(summarizePresetFilters({ exclude_dismissed: false })).toEqual([
      { label: "Dismissed Maps", value: "Include" },
    ]);

    expect(
      summarizePresetFilters({
        exclude_already_played: false,
        exclude_recent_plays: true,
        exact_mods: true,
        mods: [],
        max_bpm: 180,
        difficulty_std_floors: { star_rating: 0.99, ar: 0.5, od: 0.5, bpm: 10 },
      })
    ).toEqual(
      expect.arrayContaining([
        { label: "Already Played", value: "Include" },
        { label: "Recent Plays", value: "Exclude" },
        { label: "Exact Mods", value: "Any" },
        { label: "BPM", value: "≤ 180" },
        { label: "Difficulty Std Floors", value: "Stars: 0.99, BPM: 10" },
      ])
    );

    expect(summarizePresetFilters({ min_date: "2025-11-01", max_date: "2026-01-15" })).toEqual([
      { label: "Date", value: "2025-11-01 – 2026-01-15" },
    ]);
    expect(summarizePresetFilters({ min_date: "2025-06-01" })).toEqual([{ label: "Date", value: "≥ 2025-06-01" }]);
    expect(summarizePresetFilters({ min_date: "2024-01-01" })).toEqual([{ label: "Date", value: "≥ 2024" }]);
    expect(summarizePresetFilters({ max_date: "2024-06-15" })).toEqual([{ label: "Date", value: "≤ 2024-06-15" }]);
    expect(summarizePresetFilters({ max_date: "2024-12-31" })).toEqual([{ label: "Date", value: "≤ 2024" }]);
    expect(summarizePresetFilters({ min_date: "2020-01-01", max_date: "2020-12-31" })).toEqual([
      { label: "Date", value: "2020" },
    ]);
    expect(summarizePresetFilters({ min_date: "2025-11-15", max_date: "2025-11-15" })).toEqual([
      { label: "Date", value: "2025-11-15" },
    ]);
  });

  it("serializes and parses shareable filter URLs, legacy years, seeds, and date utilities", () => {
    expect(serializeFiltersToSearchParams({})).toBe("");
    expect(parseFiltersFromSearchParams("")).toBeNull();
    expect(parseFiltersFromSearchParams("?")).toBeNull();
    expect(parseFiltersFromSearchParams("?unrelated=1")).toBeNull();

    const qs = serializeFiltersToSearchParams({
      beatmap_statuses: ["ranked", "graveyard"],
      mods: ["HD", "DT"],
      excluded_mods: ["EZ"],
      exact_mods: true,
      exclude_already_played: false,
      min_bpm: 180,
      max_stars: 6.5,
      min_date: "2025-06-01",
      max_date: "2026-01-15",
      seed_beatmap_id: "129891",
      seed_mods: "HDDT",
    });
    expect(qs).toContain("status=ranked%2Cgraveyard");
    expect(qs).toContain("seed_beatmap_id=129891");
    expect(qs).toContain("seed_mods=HDDT");

    const parsed = parseFiltersFromSearchParams(qs);
    expect(parsed).toMatchObject({
      beatmap_statuses: ["ranked", "graveyard"],
      mods: ["HD", "DT"],
      excluded_mods: ["EZ"],
      exact_mods: true,
      exclude_already_played: false,
      min_bpm: 180,
      max_stars: 6.5,
      min_date: "2025-06-01",
      max_date: "2026-01-15",
    });

    const allQs = serializeFiltersToSearchParams({ beatmap_statuses: [...BEATMAP_STATUSES] });
    expect(allQs).toBe("?status=all");
    expect(parseFiltersFromSearchParams(allQs)?.beatmap_statuses).toEqual([...BEATMAP_STATUSES]);

    const legacyUrl = parseFiltersFromSearchParams("?min_year=2019&max_year=2022");
    expect(legacyUrl?.min_date).toBe("2019-01-01");
    expect(legacyUrl?.max_date).toBe("2022-12-31");

    expect(parseSeedFromSearchParams("")).toBeNull();
    expect(parseSeedFromSearchParams("?seed_beatmap_id=bad")).toBeNull();
    expect(parseSeedFromSearchParams("?seed_beatmap_id=129891")).toEqual({
      beatmapId: "129891",
      mods: "NM",
    });
    expect(parseSeedFromSearchParams(qs)).toEqual({ beatmapId: "129891", mods: "HDDT" });

    expect(sanitizeBeatmapDate("2025-02-30")).toBeNull();
    expect(sanitizeBeatmapDate("not-a-date")).toBeNull();
    expect(formatUtcDate(null)).toBeNull();
    expect(formatUtcDate("not-a-date")).toBeNull();
    expect(formatUtcDate("2026-12-27T18:00:00Z", "short")).toBe("Dec 27, 2026");
    expect(formatUtcDate("2026-11-01", "long")).toBe("November 1, 2026");

    const ref = new Date("2026-12-28T00:00:00Z");
    expect(computeRelativeDateCutoff("days", 30, ref)).toBe("2026-11-28");
    expect(computeRelativeDateCutoff("months", 3, ref)).toBe("2026-09-28");
    expect(computeRelativeDateCutoff("years", 1, ref)).toBe("2025-12-28");
    expect(computeRelativeDateCutoff("years", 50, ref)).toBe("2007-01-01");
  });
});
