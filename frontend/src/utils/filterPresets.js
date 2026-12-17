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
  exclude_recent_plays: false,
  exact_mods: false,
  min_year: null,
  max_year: null,
  min_cs: null,
  max_cs: null,
  min_length: null,
  max_length: null,
  min_combo: null,
  max_combo: null,
};

const VALID_MODS = new Set(["NM", "HD", "HR", "DT", "EZ", "HT", "FL"]);
const VALID_STATUSES = new Set(["all", "ranked", "loved"]);

const NESTED_NUMERIC_KEYS = new Set([
  "difficulty_std_floors",
  "difficulty_feature_weights",
]);

/**
 * Returns the full canonical default filter object (all UI-editable settings,
 * excluding `player_id`).
 *
 * @returns {object} Canonical default filters.
 */
export function createDefaultFilters() {
  const defaults = createDefaultSettings();
  delete defaults.player_id;
  return {
    ...OPTIONAL_FILTER_DEFAULTS,
    ...defaults,
  };
}

/**
 * Normalizes a candidate preset name by trimming whitespace and capping length.
 *
 * @param {unknown} rawName - Raw user input.
 * @returns {string} Trimmed name up to `MAX_PRESET_NAME_LENGTH` chars, or `""`.
 */
export function normalizePresetName(rawName) {
  if (typeof rawName !== "string") {
    return "";
  }
  return rawName.trim().slice(0, MAX_PRESET_NAME_LENGTH);
}

function sanitizeModList(value, fallback) {
  if (!Array.isArray(value)) {
    return [...fallback];
  }
  const seen = new Set();
  const result = [];
  for (const item of value) {
    if (typeof item === "string" && VALID_MODS.has(item) && !seen.has(item)) {
      seen.add(item);
      result.push(item);
    }
  }
  return result;
}

function sanitizeNestedNumeric(value, fallback) {
  const result = { ...fallback };
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return result;
  }
  for (const key of Object.keys(fallback)) {
    const candidate = value[key];
    if (typeof candidate === "number" && Number.isFinite(candidate)) {
      result[key] = candidate;
    }
  }
  return result;
}

function sanitizeNullableNumber(candidate) {
  if (typeof candidate === "number" && Number.isFinite(candidate)) {
    return candidate;
  }
  return null;
}

function sanitizeFilterField(key, defaultVal, rawValue) {
  if (key === "mods" || key === "excluded_mods") {
    return sanitizeModList(rawValue, defaultVal);
  }
  if (NESTED_NUMERIC_KEYS.has(key)) {
    return sanitizeNestedNumeric(rawValue, defaultVal);
  }
  if (key === "beatmap_status") {
    return VALID_STATUSES.has(rawValue) ? rawValue : defaultVal;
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
 *
 * @param {unknown} source - Settings or persisted filter object.
 * @returns {object} Sanitized, independent filter object.
 */
export function extractPresetFilters(source) {
  const defaults = createDefaultFilters();
  if (!source || typeof source !== "object" || Array.isArray(source)) {
    return defaults;
  }

  const normalized = { ...defaults };
  for (const [key, defaultVal] of Object.entries(defaults)) {
    normalized[key] = sanitizeFilterField(key, defaultVal, source[key]);
  }
  return normalized;
}

/**
 * Produces a full recommendation settings object by combining a preset's
 * filters with the active `player_id`.
 *
 * @param {object} filters - Preset filter payload.
 * @param {number | null | undefined} playerId - Current player ID to preserve.
 * @returns {object} Ready-to-use recommendation settings state.
 */
export function applyPresetFilters(filters, playerId) {
  return {
    ...extractPresetFilters(filters),
    player_id: playerId ?? null,
  };
}

function sameModSet(a, b) {
  if (a.length !== b.length) {
    return false;
  }
  const setA = new Set(a);
  return b.every((item) => setA.has(item));
}

/**
 * Compares two settings/filter objects for logical equivalence (ignoring
 * `player_id` and mod array ordering).
 *
 * @param {object} left - First settings or filter object.
 * @param {object} right - Second settings or filter object.
 * @returns {boolean} True when both produce the same filter configuration.
 */
export function areFiltersEqual(left, right) {
  const a = extractPresetFilters(left);
  const b = extractPresetFilters(right);

  for (const key of Object.keys(a)) {
    if (key === "mods" || key === "excluded_mods") {
      if (!sameModSet(a[key], b[key])) {
        return false;
      }
    } else if (NESTED_NUMERIC_KEYS.has(key)) {
      const objA = a[key];
      const objB = b[key];
      for (const nestedKey of Object.keys(objA)) {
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
 *
 * @returns {Array<{ id: string, name: string, createdAt: string, filters: object }>}
 */
export function createStarterPresets() {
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

function sanitizeStoredPreset(entry) {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    return null;
  }

  const name = normalizePresetName(entry.name);
  if (!name) {
    return null;
  }

  const id =
    typeof entry.id === "string" && entry.id.trim() && entry.id !== DEFAULT_PRESET_ID
      ? entry.id.trim()
      : `preset-${crypto.randomUUID()}`;

  const createdAt =
    typeof entry.createdAt === "string" && entry.createdAt.trim()
      ? entry.createdAt
      : new Date().toISOString();

  if (!entry.filters || typeof entry.filters !== "object" || Array.isArray(entry.filters)) {
    return null;
  }

  return {
    id,
    name,
    createdAt,
    filters: extractPresetFilters(entry.filters),
  };
}

/**
 * Loads saved presets from `localStorage`.
 *
 * - First visit (missing key): returns the starter presets.
 * - Corrupted / incompatible JSON: resets gracefully to the starter presets.
 * - Empty array `[]`: respected (user intentionally removed all presets).
 *
 * @param {Storage} [storage] - Backing storage (defaults to `window.localStorage`).
 * @returns {Array<{ id: string, name: string, createdAt: string, filters: object }>}
 */
export function loadFilterPresets(storage) {
  const target = storage ?? (typeof window !== "undefined" ? window.localStorage : null);
  if (!target) {
    return createStarterPresets();
  }

  let raw;
  try {
    raw = target.getItem(PRESETS_STORAGE_KEY);
  } catch {
    return createStarterPresets();
  }

  if (raw === null) {
    return createStarterPresets();
  }

  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) {
      return createStarterPresets();
    }

    const seenIds = new Set();
    const presets = [];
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
 *
 * @param {Array<{ id: string, name: string, createdAt: string, filters: object }>} presets
 * @param {Storage} [storage] - Backing storage (defaults to `window.localStorage`).
 */
export function saveFilterPresets(presets, storage) {
  const target = storage ?? (typeof window !== "undefined" ? window.localStorage : null);
  if (!target) {
    return;
  }

  try {
    target.setItem(PRESETS_STORAGE_KEY, JSON.stringify(presets));
  } catch {
    // Ignore quota exceeded / private-mode storage errors.
  }
}

const RANGE_SUMMARY_FIELDS = [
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

const SCORING_SUMMARY_FIELDS = [
  ["top_weight", "Top Play Weight"],
  ["recent_weight", "Recent Play Weight"],
  ["pp_weight", "PP Weight"],
  ["ability_top_weight", "Top Play Ability Weight"],
  ["ability_recent_weight", "Recent Play Ability Weight"],
  ["ability_pp_weight", "PP Ability Weight"],
  ["recency_half_life_days", "Recency Half-Life (days)"],
];

const DIFFICULTY_FEATURE_LABELS = {
  star_rating: "Stars",
  ar: "AR",
  od: "OD",
  bpm: "BPM",
};

const STATUS_LABELS = {
  all: "All",
  ranked: "Ranked",
  loved: "Loved",
};

function formatRangeValue(minVal, maxVal) {
  if (minVal !== null && maxVal !== null) {
    return `${minVal} – ${maxVal}`;
  }
  if (minVal !== null) {
    return `≥ ${minVal}`;
  }
  return `≤ ${maxVal}`;
}

function appendBasicSummaries(entries, filters, defaults) {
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

function appendModSummaries(entries, filters, defaults) {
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
      value: filters.excluded_mods.length > 0 ? filters.excluded_mods.join(", ") : "None",
    });
  }
}

function appendRangeSummaries(entries, filters) {
  for (const [key, label] of RANGE_SUMMARY_FIELDS) {
    const minVal = filters[`min_${key}`];
    const maxVal = filters[`max_${key}`];
    if (minVal !== null || maxVal !== null) {
      entries.push({ label, value: formatRangeValue(minVal, maxVal) });
    }
  }
}

function appendDifficultyAndScoringSummaries(entries, filters, defaults) {
  const difficultyGroups = [
    ["difficulty_std_floors", "Difficulty Std Floors"],
    ["difficulty_feature_weights", "Difficulty Weights"],
  ];

  for (const [nestedKey, groupLabel] of difficultyGroups) {
    const changed = Object.entries(filters[nestedKey])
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
 *
 * @param {object} rawFilters - Preset filter payload.
 * @returns {Array<{ label: string, value: string }>} Summary entries (empty if all defaults).
 */
export function summarizePresetFilters(rawFilters) {
  const filters = extractPresetFilters(rawFilters);
  const defaults = createDefaultFilters();
  const entries = [];

  appendBasicSummaries(entries, filters, defaults);
  appendModSummaries(entries, filters, defaults);
  appendRangeSummaries(entries, filters);
  appendDifficultyAndScoringSummaries(entries, filters, defaults);

  return entries;
}
