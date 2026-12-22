import type {
  BeatmapStatus,
  DifficultyFeatureKey,
  DifficultyFeatureMap,
  FilterPreset,
  FilterSummaryEntry,
  ModName,
  RecommendationFilters,
  RecommendationSettings,
} from "../types/recommendation";
import { createDefaultSettings } from "./recommendation";

/** Versioned localStorage key for user-saved recommendation filter presets. */
export const PRESETS_STORAGE_KEY = "recommendosu.filterPresets.v1";

/** Maximum character length for a saved preset name. */
export const MAX_PRESET_NAME_LENGTH = 24;

/** Sentinel ID representing the built-in Default (reset) chip. */
export const DEFAULT_PRESET_ID = "__default__";

// UI-editable keys that are omitted from createDefaultSettings() until touched.
const OPTIONAL_FILTER_DEFAULTS = {
  exclude_already_played: true,
  exclude_dismissed: true,
  exclude_recent_plays: false,
  exact_mods: false,
  min_year: null as number | null,
  max_year: null as number | null,
  min_cs: null as number | null,
  max_cs: null as number | null,
  min_length: null as number | null,
  max_length: null as number | null,
  min_combo: null as number | null,
  max_combo: null as number | null,
};

const VALID_MODS = new Set<ModName>(["NM", "HD", "HR", "DT", "EZ", "HT", "FL"]);
const VALID_STATUSES = new Set<BeatmapStatus>(["all", "ranked", "loved"]);

type NestedNumericKey = "difficulty_std_floors" | "difficulty_feature_weights";

const NESTED_NUMERIC_KEYS = new Set<NestedNumericKey>([
  "difficulty_std_floors",
  "difficulty_feature_weights",
]);

function isModName(value: unknown): value is ModName {
  return typeof value === "string" && VALID_MODS.has(value as ModName);
}

function isBeatmapStatus(value: unknown): value is BeatmapStatus {
  return typeof value === "string" && VALID_STATUSES.has(value as BeatmapStatus);
}

/**
 * Returns the full canonical default filter object (all UI-editable settings,
 * excluding `player_id`).
 */
export function createDefaultFilters(): RecommendationFilters {
  const defaults: Partial<RecommendationSettings> & RecommendationFilters = {
    ...OPTIONAL_FILTER_DEFAULTS,
    ...createDefaultSettings(),
  };
  delete defaults.player_id;
  return defaults;
}

/**
 * Normalizes a candidate preset name by trimming whitespace and capping length.
 */
export function normalizePresetName(rawName: unknown): string {
  if (typeof rawName !== "string") {
    return "";
  }
  return rawName.trim().slice(0, MAX_PRESET_NAME_LENGTH);
}

function sanitizeModList(value: unknown, fallback: ModName[]): ModName[] {
  if (!Array.isArray(value)) {
    return [...fallback];
  }
  const seen = new Set<ModName>();
  const result: ModName[] = [];
  for (const item of value) {
    if (isModName(item) && !seen.has(item)) {
      seen.add(item);
      result.push(item);
    }
  }
  return result;
}

function sanitizeNestedNumeric(
  value: unknown,
  fallback: DifficultyFeatureMap
): DifficultyFeatureMap {
  const result: DifficultyFeatureMap = { ...fallback };
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return result;
  }
  const record = value as Record<string, unknown>;
  for (const key of Object.keys(fallback) as DifficultyFeatureKey[]) {
    const candidate = record[key];
    if (typeof candidate === "number" && Number.isFinite(candidate)) {
      result[key] = candidate;
    }
  }
  return result;
}

function sanitizeNullableNumber(candidate: unknown): number | null {
  if (typeof candidate === "number" && Number.isFinite(candidate)) {
    return candidate;
  }
  return null;
}

function sanitizeFilterField(
  key: keyof RecommendationFilters,
  defaultVal: RecommendationFilters[keyof RecommendationFilters],
  rawValue: unknown
): RecommendationFilters[keyof RecommendationFilters] {
  if (key === "mods" || key === "excluded_mods") {
    return sanitizeModList(rawValue, defaultVal as ModName[]);
  }
  if (NESTED_NUMERIC_KEYS.has(key as NestedNumericKey)) {
    return sanitizeNestedNumeric(rawValue, defaultVal as DifficultyFeatureMap);
  }
  if (key === "beatmap_status") {
    return isBeatmapStatus(rawValue) ? rawValue : (defaultVal as BeatmapStatus);
  }
  if (typeof defaultVal === "boolean") {
    return typeof rawValue === "boolean" ? rawValue : defaultVal;
  }
  if (typeof defaultVal === "number") {
    return typeof rawValue === "number" && Number.isFinite(rawValue)
      ? rawValue
      : defaultVal;
  }
  return sanitizeNullableNumber(rawValue);
}

/**
 * Extracts and sanitizes all preset-capturable filter fields from a settings
 * object (everything UI-editable except `player_id`), filling missing fields
 * with canonical defaults.
 */
export function extractPresetFilters(source: unknown): RecommendationFilters {
  const defaults = createDefaultFilters();
  if (!source || typeof source !== "object" || Array.isArray(source)) {
    return defaults;
  }

  const record = source as Record<string, unknown>;
  const normalized = { ...defaults } as Record<
    keyof RecommendationFilters,
    RecommendationFilters[keyof RecommendationFilters]
  >;
  for (const key of Object.keys(defaults) as Array<keyof RecommendationFilters>) {
    normalized[key] = sanitizeFilterField(key, defaults[key], record[key]);
  }
  return normalized as RecommendationFilters;
}

/**
 * Produces a full recommendation settings object by combining a preset's
 * filters with the active `player_id`.
 */
export function applyPresetFilters(
  filters: Partial<RecommendationFilters> | RecommendationSettings,
  playerId: number | null | undefined
): RecommendationSettings {
  return {
    ...extractPresetFilters(filters),
    player_id: playerId ?? null,
  };
}

function sameModSet(a: ModName[], b: ModName[]): boolean {
  if (a.length !== b.length) {
    return false;
  }
  const setA = new Set(a);
  return b.every((item) => setA.has(item));
}

/**
 * Compares two settings/filter objects for logical equivalence (ignoring
 * `player_id` and mod array ordering).
 */
export function areFiltersEqual(
  left: Partial<RecommendationFilters> | RecommendationSettings,
  right: Partial<RecommendationFilters> | RecommendationSettings
): boolean {
  const a = extractPresetFilters(left);
  const b = extractPresetFilters(right);

  for (const key of Object.keys(a) as Array<keyof RecommendationFilters>) {
    if (key === "mods" || key === "excluded_mods") {
      if (!sameModSet(a[key], b[key])) {
        return false;
      }
    } else if (key === "difficulty_std_floors" || key === "difficulty_feature_weights") {
      const objA = a[key];
      const objB = b[key];
      for (const nestedKey of Object.keys(objA) as DifficultyFeatureKey[]) {
        if (objA[nestedKey] !== objB[nestedKey]) {
          return false;
        }
      }
    } else if (a[key] !== b[key]) {
      return false;
    }
  }

  return true;
}

/**
 * Builds the 3 removable starter presets shown on first visit.
 */
export function createStarterPresets(): FilterPreset[] {
  const createdAt = "2026-01-01T00:00:00.000Z";
  return [
    {
      id: "starter-dt-farm",
      name: "DT Farm",
      createdAt,
      filters: extractPresetFilters({
        beatmap_status: "ranked",
        mods: ["DT"],
      }),
    },
    {
      id: "starter-200-bpm-streams",
      name: "200+ BPM Streams",
      createdAt,
      filters: extractPresetFilters({
        min_bpm: 200,
      }),
    },
    {
      id: "starter-nm-comfort",
      name: "NM Comfort",
      createdAt,
      filters: extractPresetFilters({
        mods: ["NM"],
      }),
    },
  ];
}

function sanitizeStoredPreset(entry: unknown): FilterPreset | null {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    return null;
  }

  const record = entry as Record<string, unknown>;
  const name = normalizePresetName(record.name);
  if (!name) {
    return null;
  }

  const id =
    typeof record.id === "string" &&
    record.id.trim() &&
    record.id !== DEFAULT_PRESET_ID
      ? record.id.trim()
      : `preset-${crypto.randomUUID()}`;

  const createdAt =
    typeof record.createdAt === "string" && record.createdAt.trim()
      ? record.createdAt
      : new Date().toISOString();

  if (
    !record.filters ||
    typeof record.filters !== "object" ||
    Array.isArray(record.filters)
  ) {
    return null;
  }

  return {
    id,
    name,
    createdAt,
    filters: extractPresetFilters(record.filters),
  };
}

/**
 * Loads saved presets from `localStorage`.
 *
 * - First visit (missing key): returns the starter presets.
 * - Corrupted / incompatible JSON: resets gracefully to the starter presets.
 * - Empty array `[]`: respected (user intentionally removed all presets).
 */
export function loadFilterPresets(storage?: Storage): FilterPreset[] {
  const target =
    storage ?? (typeof window !== "undefined" ? window.localStorage : null);
  if (!target) {
    return createStarterPresets();
  }

  let raw: string | null;
  try {
    raw = target.getItem(PRESETS_STORAGE_KEY);
  } catch {
    return createStarterPresets();
  }

  if (raw === null) {
    return createStarterPresets();
  }

  try {
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) {
      return createStarterPresets();
    }

    const seenIds = new Set<string>();
    const presets: FilterPreset[] = [];
    for (const item of parsed) {
      const clean = sanitizeStoredPreset(item);
      if (clean && !seenIds.has(clean.id)) {
        seenIds.add(clean.id);
        presets.push(clean);
      }
    }

    // If the array was non-empty but every single item was malformed, treat as corrupted.
    if (parsed.length > 0 && presets.length === 0) {
      return createStarterPresets();
    }

    return presets;
  } catch {
    return createStarterPresets();
  }
}

/**
 * Persists the preset list to `localStorage`, ignoring storage quota or
 * privacy-mode errors so the UI never crashes.
 */
export function saveFilterPresets(
  presets: FilterPreset[],
  storage?: Storage
): void {
  const target =
    storage ?? (typeof window !== "undefined" ? window.localStorage : null);
  if (!target) {
    return;
  }

  try {
    target.setItem(PRESETS_STORAGE_KEY, JSON.stringify(presets));
  } catch {
    // Ignore quota exceeded / private-mode storage errors.
  }
}

type RangeKey =
  | "stars"
  | "bpm"
  | "pp"
  | "cs"
  | "ar"
  | "od"
  | "length"
  | "combo"
  | "year";

const RANGE_SUMMARY_FIELDS: ReadonlyArray<[RangeKey, string]> = [
  ["stars", "Stars"],
  ["bpm", "BPM"],
  ["pp", "PP"],
  ["cs", "CS"],
  ["ar", "AR"],
  ["od", "OD"],
  ["length", "Length"],
  ["combo", "Combo"],
  ["year", "Year"],
];

type ScoringKey =
  | "top_weight"
  | "recent_weight"
  | "pp_weight"
  | "ability_top_weight"
  | "ability_recent_weight"
  | "ability_pp_weight"
  | "recency_half_life_days";

const SCORING_SUMMARY_FIELDS: ReadonlyArray<[ScoringKey, string]> = [
  ["top_weight", "Top Play Weight"],
  ["recent_weight", "Recent Play Weight"],
  ["pp_weight", "PP Weight"],
  ["ability_top_weight", "Top Play Ability Weight"],
  ["ability_recent_weight", "Recent Play Ability Weight"],
  ["ability_pp_weight", "PP Ability Weight"],
  ["recency_half_life_days", "Recency Half-Life (days)"],
];

const DIFFICULTY_FEATURE_LABELS: Record<DifficultyFeatureKey, string> = {
  star_rating: "Stars",
  ar: "AR",
  od: "OD",
  bpm: "BPM",
};

const STATUS_LABELS: Record<BeatmapStatus, string> = {
  all: "All",
  ranked: "Ranked",
  loved: "Loved",
};

function formatRangeValue(minVal: number | null, maxVal: number | null): string {
  if (minVal !== null && maxVal !== null) {
    return `${minVal} – ${maxVal}`;
  }
  if (minVal !== null) {
    return `≥ ${minVal}`;
  }
  return `≤ ${maxVal}`;
}

function appendBasicSummaries(
  entries: FilterSummaryEntry[],
  filters: RecommendationFilters,
  defaults: RecommendationFilters
): void {
  if (filters.beatmap_status !== defaults.beatmap_status) {
    entries.push({
      label: "Map Status",
      value: STATUS_LABELS[filters.beatmap_status] ?? filters.beatmap_status,
    });
  }
  if (filters.exclude_already_played !== defaults.exclude_already_played) {
    entries.push({
      label: "Already Played",
      value: filters.exclude_already_played ? "Exclude" : "Include",
    });
  }
  if (filters.exclude_recent_plays !== defaults.exclude_recent_plays) {
    entries.push({
      label: "Recent Plays",
      value: filters.exclude_recent_plays ? "Exclude" : "Include",
    });
  }
}

function appendModSummaries(
  entries: FilterSummaryEntry[],
  filters: RecommendationFilters,
  defaults: RecommendationFilters
): void {
  if (filters.exact_mods) {
    entries.push({
      label: "Exact Mods",
      value: filters.mods.length > 0 ? filters.mods.join(", ") : "Any",
    });
    return;
  }
  if (filters.mods.length > 0) {
    entries.push({ label: "Mods", value: filters.mods.join(", ") });
  }
  if (!sameModSet(filters.excluded_mods, defaults.excluded_mods)) {
    entries.push({
      label: "Excluded Mods",
      value:
        filters.excluded_mods.length > 0
          ? filters.excluded_mods.join(", ")
          : "None",
    });
  }
}

function appendRangeSummaries(
  entries: FilterSummaryEntry[],
  filters: RecommendationFilters
): void {
  for (const [key, label] of RANGE_SUMMARY_FIELDS) {
    const minVal = filters[`min_${key}`];
    const maxVal = filters[`max_${key}`];
    if (minVal !== null || maxVal !== null) {
      entries.push({ label, value: formatRangeValue(minVal, maxVal) });
    }
  }
}

function appendDifficultyAndScoringSummaries(
  entries: FilterSummaryEntry[],
  filters: RecommendationFilters,
  defaults: RecommendationFilters
): void {
  const difficultyGroups: ReadonlyArray<[NestedNumericKey, string]> = [
    ["difficulty_std_floors", "Difficulty Std Floors"],
    ["difficulty_feature_weights", "Difficulty Weights"],
  ];

  for (const [nestedKey, groupLabel] of difficultyGroups) {
    const changed = (
      Object.entries(filters[nestedKey]) as Array<[DifficultyFeatureKey, number]>
    )
      .filter(([k, v]) => v !== defaults[nestedKey][k])
      .map(([k, v]) => `${DIFFICULTY_FEATURE_LABELS[k] ?? k}: ${v}`);
    if (changed.length > 0) {
      entries.push({ label: groupLabel, value: changed.join(", ") });
    }
  }

  for (const [key, label] of SCORING_SUMMARY_FIELDS) {
    if (filters[key] !== defaults[key]) {
      entries.push({ label, value: String(filters[key]) });
    }
  }
}

/**
 * Returns a human-readable list of `{ label, value }` entries describing every
 * non-default setting stored in a preset.
 */
export function summarizePresetFilters(
  rawFilters: Partial<RecommendationFilters> | RecommendationSettings
): FilterSummaryEntry[] {
  const filters = extractPresetFilters(rawFilters);
  const defaults = createDefaultFilters();
  const entries: FilterSummaryEntry[] = [];

  appendBasicSummaries(entries, filters, defaults);
  appendModSummaries(entries, filters, defaults);
  appendRangeSummaries(entries, filters);
  appendDifficultyAndScoringSummaries(entries, filters, defaults);

  return entries;
}

const URL_NUMERIC_FILTER_KEYS: ReadonlyArray<keyof RecommendationFilters> =
  RANGE_SUMMARY_FIELDS.flatMap(([key]) => [
    `min_${key}` as keyof RecommendationFilters,
    `max_${key}` as keyof RecommendationFilters,
  ]);

const URL_BOOLEAN_FILTER_KEYS: ReadonlyArray<keyof RecommendationFilters> = [
  "exclude_already_played",
  "exclude_dismissed",
  "exclude_recent_plays",
  "exact_mods",
];

function appendScalarSearchParams(
  params: URLSearchParams,
  filters: RecommendationFilters,
  defaults: RecommendationFilters
): void {
  for (const key of URL_BOOLEAN_FILTER_KEYS) {
    if (filters[key] !== defaults[key]) {
      params.set(key, filters[key] ? "1" : "0");
    }
  }
  for (const key of URL_NUMERIC_FILTER_KEYS) {
    const val = filters[key];
    if (typeof val === "number" && Number.isFinite(val)) {
      params.set(key, String(val));
    }
  }
}

function appendSeedSearchParams(
  params: URLSearchParams,
  rawFilters: Partial<RecommendationFilters> | RecommendationSettings
): void {
  const maybeSeed = rawFilters as Partial<RecommendationSettings>;
  const rawId =
    typeof maybeSeed.seed_beatmap_id === "string"
      ? maybeSeed.seed_beatmap_id.trim()
      : "";
  if (!/^\d{1,20}$/.test(rawId)) {
    return;
  }
  params.set("seed_beatmap_id", rawId);
  const mods = maybeSeed.seed_mods?.trim().toUpperCase();
  if (mods && mods !== "NM") {
    params.set("seed_mods", mods);
  }
}

/**
 * Serializes all non-default filter fields into a compact URL query string
 * (leading `?`, or `""` when all settings match defaults).
 */
export function serializeFiltersToSearchParams(
  rawFilters: Partial<RecommendationFilters> | RecommendationSettings
): string {
  const filters = extractPresetFilters(rawFilters);
  const defaults = createDefaultFilters();
  const params = new URLSearchParams();

  if (filters.beatmap_status !== defaults.beatmap_status) {
    params.set("status", filters.beatmap_status);
  }
  if (filters.mods.length > 0) {
    params.set("mods", filters.mods.join(","));
  }
  if (!sameModSet(filters.excluded_mods, defaults.excluded_mods)) {
    params.set("excluded_mods", filters.excluded_mods.join(","));
  }
  appendScalarSearchParams(params, filters, defaults);
  appendSeedSearchParams(params, rawFilters);

  const query = params.toString();
  return query ? `?${query}` : "";
}

/**
 * Parses an optional single-map similarity seed (`seed_beatmap_id` and `seed_mods`)
 * from `window.location.search`.
 */
export function parseSeedFromSearchParams(
  search: string
): { beatmapId: string; mods: string } | null {
  if (!search || search === "?") {
    return null;
  }
  const params = new URLSearchParams(search);
  const rawId = params.get("seed_beatmap_id")?.trim();
  if (!rawId || !/^\d{1,20}$/.test(rawId)) {
    return null;
  }
  const rawMods = params.get("seed_mods")?.trim().toUpperCase();
  return {
    beatmapId: rawId,
    mods: rawMods && rawMods.length > 0 ? rawMods : "NM",
  };
}

function parseModListParam(raw: string): string[] {
  return raw
    .split(",")
    .map((m) => m.trim().toUpperCase())
    .filter(Boolean);
}

function parseBooleanParams(
  params: URLSearchParams,
  raw: Record<string, unknown>
): boolean {
  let found = false;
  for (const key of URL_BOOLEAN_FILTER_KEYS) {
    const val = params.get(key);
    if (val !== null) {
      raw[key] = val === "1" || val === "true";
      found = true;
    }
  }
  return found;
}

function parseNumericParams(
  params: URLSearchParams,
  raw: Record<string, unknown>
): boolean {
  let found = false;
  for (const key of URL_NUMERIC_FILTER_KEYS) {
    const val = params.get(key);
    if (val !== null && val.trim() !== "") {
      const num = Number(val);
      if (Number.isFinite(num)) {
        raw[key] = num;
        found = true;
      }
    }
  }
  return found;
}

/**
 * Parses shareable filter query parameters from `window.location.search`.
 * Returns `null` if no recognized filter params are present.
 */
export function parseFiltersFromSearchParams(
  search: string
): RecommendationFilters | null {
  if (!search || search === "?") {
    return null;
  }
  const params = new URLSearchParams(search);
  const raw: Record<string, unknown> = {};
  let foundAny = false;

  const status = params.get("status");
  if (status !== null) {
    raw.beatmap_status = status;
    foundAny = true;
  }
  const mods = params.get("mods");
  if (mods !== null) {
    raw.mods = parseModListParam(mods);
    foundAny = true;
  }
  const excluded = params.get("excluded_mods");
  if (excluded !== null) {
    raw.excluded_mods = parseModListParam(excluded);
    foundAny = true;
  }
  if (parseBooleanParams(params, raw)) {
    foundAny = true;
  }
  if (parseNumericParams(params, raw)) {
    foundAny = true;
  }

  return foundAny ? extractPresetFilters(raw) : null;
}
