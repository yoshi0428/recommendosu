import type {
  BeatmapStatus,
  DifficultyFeatureMap,
  FilterPreset,
  FilterSummaryEntry,
  ModName,
  NestedDifficultySettingKey,
  Recommendation,
  RecommendationFilters,
  RecommendationSettings,
} from "../types/recommendation";
import {
  BEATMAP_STATUSES,
  BEATMAP_STATUS_LABELS,
  DEFAULT_BEATMAP_STATUSES,
  DIFFICULTY_FEATURE_FIELDS,
  EXCLUSION_FILTER_FIELDS,
  INDIVIDUAL_MODS,
  NESTED_DIFFICULTY_GROUPS,
  RANGE_FILTER_FIELDS,
  SCORING_FIELDS,
  UNRANKED_BEATMAP_STATUSES,
  createDefaultSettings,
  formatBeatmapTitle,
  formatMatchedBeatmapTitle,
  formatModSuffix,
  legacyYearToDate,
  sanitizeBeatmapDate,
} from "./recommendation";
import { readStorage, writeStorage } from "./storage";

export const PRESETS_STORAGE_KEY = "recommendosu.filterPresets.v1";
export const MAX_PRESET_NAME_LENGTH = 24;
export const DEFAULT_PRESET_ID = "__default__";

export interface UrlSeed {
  beatmapId: string;
  mods: string;
}

export interface SimilarSeed {
  beatmapId: string;
  label: string;
}

export interface InitialUrlState {
  filters: RecommendationFilters | null;
  seed: UrlSeed | null;
  hasSharedUrl: boolean;
}

const VALID_MODS = new Set<string>(INDIVIDUAL_MODS);
const VALID_STATUSES = new Set<string>(BEATMAP_STATUSES);
const SEED_ID_RE = /^\d{1,20}$/;

type FilterKey = keyof RecommendationFilters;
type FilterKind =
  | "statuses"
  | "mods"
  | "boolean"
  | "nullableNumber"
  | "date"
  | "nestedNumeric"
  | "number";

interface FilterFieldSpec {
  readonly key: FilterKey;
  readonly kind: FilterKind;
  readonly urlParam?: string;
  readonly legacyKey?: string;
  readonly legacyDateBound?: "start" | "end";
}

// Single declarative filter schema driving sanitization, equality, and URL I/O.
const FILTER_SCHEMA: readonly FilterFieldSpec[] = [
  { key: "beatmap_statuses", kind: "statuses", urlParam: "status", legacyKey: "beatmap_status" },
  { key: "mods", kind: "mods", urlParam: "mods" },
  { key: "excluded_mods", kind: "mods", urlParam: "excluded_mods" },
  { key: "exact_mods", kind: "boolean", urlParam: "exact_mods" },
  ...EXCLUSION_FILTER_FIELDS.map(
    ({ key }): FilterFieldSpec => ({ key, kind: "boolean", urlParam: key })
  ),
  ...RANGE_FILTER_FIELDS.flatMap(([name]): FilterFieldSpec[] => [
    { key: `min_${name}`, kind: "nullableNumber", urlParam: `min_${name}` },
    { key: `max_${name}`, kind: "nullableNumber", urlParam: `max_${name}` },
  ]),
  { key: "min_date", kind: "date", urlParam: "min_date", legacyKey: "min_year", legacyDateBound: "start" },
  { key: "max_date", kind: "date", urlParam: "max_date", legacyKey: "max_year", legacyDateBound: "end" },
  ...NESTED_DIFFICULTY_GROUPS.map(
    ({ key }): FilterFieldSpec => ({ key, kind: "nestedNumeric" })
  ),
  ...SCORING_FIELDS.map(
    ([key]): FilterFieldSpec => ({ key, kind: "number" })
  ),
];

const URL_FIELDS = FILTER_SCHEMA.filter(
  (spec): spec is FilterFieldSpec & { urlParam: string } =>
    spec.urlParam !== undefined
);

export function createDefaultFilters(): RecommendationFilters {
  const defaults: Partial<RecommendationSettings> & RecommendationFilters =
    createDefaultSettings();
  delete defaults.player_id;
  return defaults;
}

export function normalizePresetName(rawName: unknown): string {
  return typeof rawName === "string"
    ? rawName.trim().slice(0, MAX_PRESET_NAME_LENGTH)
    : "";
}

export function sameStringSet(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  const setA = new Set(a);
  return b.every((item) => setA.has(item));
}

function sanitizeModList(value: unknown, fallback: ModName[]): ModName[] {
  if (!Array.isArray(value)) return [...fallback];
  const seen = new Set<ModName>();
  const result: ModName[] = [];
  for (const item of value) {
    if (typeof item === "string" && VALID_MODS.has(item) && !seen.has(item as ModName)) {
      seen.add(item as ModName);
      result.push(item as ModName);
    }
  }
  return result;
}

function extractValidStatuses(values: readonly unknown[]): BeatmapStatus[] {
  const seen = new Set<string>();
  for (const item of values) {
    if (typeof item !== "string") continue;
    const lower = item.trim().toLowerCase();
    if (VALID_STATUSES.has(lower)) seen.add(lower);
  }
  return BEATMAP_STATUSES.filter((s) => seen.has(s));
}

function sanitizeLegacyStatus(legacyValue: unknown): BeatmapStatus[] | null {
  if (typeof legacyValue !== "string") return null;
  const lower = legacyValue.trim().toLowerCase();
  if (lower === "all") return [...DEFAULT_BEATMAP_STATUSES];
  return VALID_STATUSES.has(lower) ? [lower as BeatmapStatus] : null;
}

function sanitizeStatusList(
  value: unknown,
  legacyValue: unknown,
  fallback: BeatmapStatus[]
): BeatmapStatus[] {
  if (Array.isArray(value)) {
    const valid = extractValidStatuses(value);
    return valid.length > 0 ? valid : [...fallback];
  }
  return sanitizeLegacyStatus(legacyValue) ?? [...fallback];
}

function sanitizeNestedNumeric(
  value: unknown,
  fallback: DifficultyFeatureMap
): DifficultyFeatureMap {
  const result: DifficultyFeatureMap = { ...fallback };
  if (!value || typeof value !== "object" || Array.isArray(value)) return result;
  const record = value as Record<string, unknown>;
  for (const { key } of DIFFICULTY_FEATURE_FIELDS) {
    const candidate = record[key];
    if (typeof candidate === "number" && Number.isFinite(candidate)) {
      result[key] = candidate;
    }
  }
  return result;
}

function sanitizeField(
  spec: FilterFieldSpec,
  defaultVal: unknown,
  record: Record<string, unknown>
): unknown {
  const raw = record[spec.key];
  switch (spec.kind) {
    case "statuses":
      return sanitizeStatusList(raw, record[spec.legacyKey!], defaultVal as BeatmapStatus[]);
    case "mods":
      return sanitizeModList(raw, defaultVal as ModName[]);
    case "nestedNumeric":
      return sanitizeNestedNumeric(raw, defaultVal as DifficultyFeatureMap);
    case "date":
      return sanitizeBeatmapDate(raw) ?? legacyYearToDate(record[spec.legacyKey!], spec.legacyDateBound!);
    case "boolean":
      return typeof raw === "boolean" ? raw : defaultVal;
    case "number":
      return typeof raw === "number" && Number.isFinite(raw) ? raw : defaultVal;
    case "nullableNumber":
      return typeof raw === "number" && Number.isFinite(raw) ? raw : null;
  }
}

export function extractPresetFilters(source: unknown): RecommendationFilters {
  const defaults = createDefaultFilters();
  if (!source || typeof source !== "object" || Array.isArray(source)) {
    return defaults;
  }
  const record = source as Record<string, unknown>;
  const out = { ...defaults } as Record<FilterKey, unknown>;
  for (const spec of FILTER_SCHEMA) {
    out[spec.key] = sanitizeField(spec, defaults[spec.key], record);
  }
  return out as unknown as RecommendationFilters;
}

export function applyPresetFilters(
  filters: Partial<RecommendationFilters> | RecommendationSettings,
  playerId: number | null | undefined
): RecommendationSettings {
  return { ...extractPresetFilters(filters), player_id: playerId ?? null };
}

export function areFiltersEqual(
  left: Partial<RecommendationFilters> | RecommendationSettings,
  right: Partial<RecommendationFilters> | RecommendationSettings
): boolean {
  const a = extractPresetFilters(left);
  const b = extractPresetFilters(right);
  return FILTER_SCHEMA.every(({ key, kind }) => {
    if (kind === "statuses" || kind === "mods") {
      return sameStringSet(a[key] as string[], b[key] as string[]);
    }
    if (kind === "nestedNumeric") {
      const k = key as NestedDifficultySettingKey;
      return DIFFICULTY_FEATURE_FIELDS.every((f) => a[k][f.key] === b[k][f.key]);
    }
    return a[key] === b[key];
  });
}

// --- Preset persistence ---

export function createStarterPresets(): FilterPreset[] {
  const createdAt = "2026-01-01T00:00:00.000Z";
  return [
    { id: "starter-dt-farm", name: "DT Farm", createdAt, filters: extractPresetFilters({ beatmap_statuses: ["ranked"], mods: ["DT"] }) },
    { id: "starter-200-bpm-streams", name: "200+ BPM Streams", createdAt, filters: extractPresetFilters({ min_bpm: 200 }) },
    { id: "starter-nm-comfort", name: "NM Comfort", createdAt, filters: extractPresetFilters({ mods: ["NM"] }) },
  ];
}

function sanitizeStoredPreset(entry: unknown): FilterPreset | null {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) return null;
  const r = entry as Record<string, unknown>;
  const name = normalizePresetName(r.name);
  if (!name || !r.filters || typeof r.filters !== "object" || Array.isArray(r.filters)) {
    return null;
  }
  const id =
    typeof r.id === "string" && r.id.trim() && r.id !== DEFAULT_PRESET_ID
      ? r.id.trim()
      : `preset-${crypto.randomUUID()}`;
  const createdAt =
    typeof r.createdAt === "string" && r.createdAt.trim()
      ? r.createdAt
      : new Date().toISOString();
  return { id, name, createdAt, filters: extractPresetFilters(r.filters) };
}

export function loadFilterPresets(storage?: Storage): FilterPreset[] {
  const raw = readStorage(PRESETS_STORAGE_KEY, storage ?? "local");
  if (raw === null) return createStarterPresets();
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return createStarterPresets();
    const seenIds = new Set<string>();
    const presets: FilterPreset[] = [];
    for (const item of parsed) {
      const clean = sanitizeStoredPreset(item);
      if (clean && !seenIds.has(clean.id)) {
        seenIds.add(clean.id);
        presets.push(clean);
      }
    }
    return parsed.length > 0 && presets.length === 0
      ? createStarterPresets()
      : presets;
  } catch {
    return createStarterPresets();
  }
}

export function saveFilterPresets(presets: FilterPreset[], storage?: Storage): void {
  writeStorage(PRESETS_STORAGE_KEY, JSON.stringify(presets), storage ?? "local");
}

// --- URL serialization, parsing, and similarity seed helpers ---

function normalizeSeed(rawId: unknown, rawMods: unknown): UrlSeed | null {
  const beatmapId = typeof rawId === "string" ? rawId.trim() : "";
  if (!SEED_ID_RE.test(beatmapId)) return null;
  const mods = typeof rawMods === "string" ? rawMods.trim().toUpperCase() : "";
  return { beatmapId, mods: mods || "NM" };
}

function formatStatusUrlValue(value: unknown, defaultVal: unknown): string | null {
  const statuses = value as string[];
  if (sameStringSet(statuses, defaultVal as string[])) return null;
  return sameStringSet(statuses, BEATMAP_STATUSES) ? "all" : statuses.join(",");
}

function formatModUrlValue(value: unknown, defaultVal: unknown): string | null {
  const list = value as string[];
  return sameStringSet(list, defaultVal as string[]) ? null : list.join(",");
}

function formatBoolUrlValue(value: unknown, defaultVal: unknown): string | null {
  if (value === defaultVal) return null;
  return value ? "1" : "0";
}

const URL_FIELD_FORMATTERS: Partial<
  Record<FilterKind, (value: unknown, defaultVal: unknown) => string | null>
> = {
  statuses: formatStatusUrlValue,
  mods: formatModUrlValue,
  boolean: formatBoolUrlValue,
  nullableNumber: (v) => (typeof v === "number" && Number.isFinite(v) ? String(v) : null),
  date: (v) => (typeof v === "string" && v ? v : null),
};

function serializeUrlField(
  params: URLSearchParams,
  spec: FilterFieldSpec & { urlParam: string },
  value: unknown,
  defaultVal: unknown
): void {
  const formatter = URL_FIELD_FORMATTERS[spec.kind];
  const serialized = formatter ? formatter(value, defaultVal) : null;
  if (serialized !== null) params.set(spec.urlParam, serialized);
}

export function serializeFiltersToSearchParams(
  rawFilters: Partial<RecommendationFilters> | RecommendationSettings
): string {
  const filters = extractPresetFilters(rawFilters);
  const defaults = createDefaultFilters();
  const params = new URLSearchParams();
  for (const spec of URL_FIELDS) {
    serializeUrlField(params, spec, filters[spec.key], defaults[spec.key]);
  }
  const maybeSeed = rawFilters as Partial<RecommendationSettings>;
  const seed = normalizeSeed(maybeSeed.seed_beatmap_id, maybeSeed.seed_mods);
  if (seed) {
    params.set("seed_beatmap_id", seed.beatmapId);
    if (seed.mods !== "NM") params.set("seed_mods", seed.mods);
  }
  const query = params.toString();
  return query ? `?${query}` : "";
}

export function parseSeedFromSearchParams(search: string): UrlSeed | null {
  if (!search || search === "?") return null;
  const params = new URLSearchParams(search);
  return normalizeSeed(params.get("seed_beatmap_id"), params.get("seed_mods"));
}

function parseUrlValue(
  kind: FilterKind,
  val: string
): unknown {
  if (kind === "statuses") {
    const trimmed = val.trim().toLowerCase();
    return trimmed === "all"
      ? [...BEATMAP_STATUSES]
      : trimmed.split(",").map((s) => s.trim()).filter(Boolean);
  }
  if (kind === "mods") {
    return val.split(",").map((m) => m.trim().toUpperCase()).filter(Boolean);
  }
  if (kind === "boolean") return val === "1" || val === "true";
  if (kind === "nullableNumber") {
    const trimmed = val.trim();
    const num = Number(trimmed);
    return trimmed !== "" && Number.isFinite(num) ? num : undefined;
  }
  return val.trim() || undefined;
}

function parseUrlField(
  params: URLSearchParams,
  spec: FilterFieldSpec & { urlParam: string },
  raw: Record<string, unknown>
): boolean {
  const val = params.get(spec.urlParam);
  if (val !== null) {
    const parsed = parseUrlValue(spec.kind, val);
    if (
      parsed !== undefined &&
      (spec.kind !== "date" || sanitizeBeatmapDate(parsed) !== null)
    ) {
      raw[spec.key] = parsed;
      return true;
    }
  }
  if (spec.kind === "date" && spec.legacyKey) {
    const legacy = params.get(spec.legacyKey)?.trim();
    if (legacy && Number.isInteger(Number(legacy))) {
      raw[spec.legacyKey] = Number(legacy);
      return true;
    }
  }
  return false;
}

export function parseFiltersFromSearchParams(
  search: string
): RecommendationFilters | null {
  if (!search || search === "?") return null;
  const params = new URLSearchParams(search);
  const raw: Record<string, unknown> = {};
  let foundAny = false;
  for (const spec of URL_FIELDS) {
    if (parseUrlField(params, spec, raw)) foundAny = true;
  }
  return foundAny ? extractPresetFilters(raw) : null;
}

export const withoutSeed = (
  settings: RecommendationSettings
): RecommendationSettings => {
  const next = { ...settings };
  delete next.seed_beatmap_id;
  delete next.seed_mods;
  return next;
};

export const readInitialUrlState = (): InitialUrlState => {
  if (typeof window === "undefined") {
    return { filters: null, seed: null, hasSharedUrl: false };
  }
  const filters = parseFiltersFromSearchParams(window.location.search);
  const seed = parseSeedFromSearchParams(window.location.search);
  return { filters, seed, hasSharedUrl: Boolean(filters ?? seed) };
};

export const buildInitialSettings = (
  filters: RecommendationFilters | null,
  seed: UrlSeed | null,
  playerId: number | null
): RecommendationSettings => {
  const base = filters
    ? applyPresetFilters(filters, playerId)
    : { ...createDefaultSettings(), player_id: playerId };
  return seed ? { ...base, seed_beatmap_id: seed.beatmapId, seed_mods: seed.mods } : base;
};

export const buildInitialSimilarSeed = (seed: UrlSeed | null): SimilarSeed | null =>
  seed
    ? { beatmapId: seed.beatmapId, label: `Beatmap ${seed.beatmapId}${formatModSuffix(seed.mods)}` }
    : null;

export const resolveSimilarSeedLabel = (
  similarSeed: SimilarSeed | null,
  firstRow?: Recommendation
): string | null => {
  if (
    !similarSeed ||
    firstRow?.matched_source !== "SEED_MAP" ||
    !firstRow.matched_beatmap_title ||
    !similarSeed.label.startsWith("Beatmap ")
  ) {
    return similarSeed?.label ?? null;
  }
  return `${formatMatchedBeatmapTitle(firstRow)}${formatModSuffix(firstRow.matched_mods)}`;
};

export const buildSeedLabelFromRecommendation = (
  recommendation: Recommendation,
  beatmapId: string,
  seedMods: string
): string => {
  const title = recommendation.title
    ? formatBeatmapTitle(recommendation, true)
    : `Beatmap ${beatmapId}`;
  return `${title}${formatModSuffix(seedMods)}`;
};

export const buildSimilarSettings = (
  settings: RecommendationSettings,
  playerId: number | null,
  beatmapId: string,
  seedMods: string
): RecommendationSettings => ({
  ...createDefaultSettings(),
  player_id: settings.player_id ?? playerId,
  beatmap_statuses: [...settings.beatmap_statuses],
  exclude_already_played: settings.exclude_already_played,
  exclude_dismissed: settings.exclude_dismissed,
  seed_beatmap_id: beatmapId,
  seed_mods: seedMods,
});

export const replaceUrlWithSettings = (next: RecommendationSettings): string => {
  const query = serializeFiltersToSearchParams(next);
  try {
    window.history.replaceState(null, "", `${window.location.pathname}${query}`);
  } catch {
    // Ignore history restrictions in sandboxed/test environments.
  }
  return query;
};

// --- Human-readable filter summaries ---

function formatRangeValue(minVal: number | null, maxVal: number | null): string {
  if (minVal !== null && maxVal !== null) return `${minVal} – ${maxVal}`;
  return minVal !== null ? `≥ ${minVal}` : `≤ ${maxVal}`;
}

function formatStatusListSummary(statuses: readonly string[]): string {
  if (sameStringSet(statuses, BEATMAP_STATUSES)) return "All";
  if (sameStringSet(statuses, UNRANKED_BEATMAP_STATUSES)) return "Unranked";
  return statuses
    .map((s) => BEATMAP_STATUS_LABELS[s as BeatmapStatus] ?? s)
    .join(", ");
}

function formatDateRangeSummary(minDate: string | null, maxDate: string | null): string {
  const shortMin = minDate?.endsWith("-01-01") ? minDate.slice(0, 4) : minDate;
  const shortMax = maxDate?.endsWith("-12-31") ? maxDate.slice(0, 4) : maxDate;
  if (minDate !== null && maxDate !== null) {
    if (minDate.endsWith("-01-01") && maxDate.endsWith("-12-31")) {
      return shortMin === shortMax ? shortMin! : `${shortMin} – ${shortMax}`;
    }
    return minDate === maxDate ? minDate : `${minDate} – ${maxDate}`;
  }
  return minDate !== null ? `≥ ${shortMin}` : `≤ ${shortMax}`;
}

function appendModAndStatusSummaries(
  entries: FilterSummaryEntry[],
  filters: RecommendationFilters,
  defaults: RecommendationFilters
): void {
  if (!sameStringSet(filters.beatmap_statuses, defaults.beatmap_statuses)) {
    entries.push({ label: "Map Status", value: formatStatusListSummary(filters.beatmap_statuses) });
  }
  for (const { key, label } of EXCLUSION_FILTER_FIELDS) {
    if (filters[key] !== defaults[key]) {
      entries.push({ label, value: filters[key] ? "Exclude" : "Include" });
    }
  }
  if (filters.exact_mods) {
    entries.push({ label: "Exact Mods", value: filters.mods.join(", ") || "Any" });
    return;
  }
  if (filters.mods.length > 0) entries.push({ label: "Mods", value: filters.mods.join(", ") });
  if (!sameStringSet(filters.excluded_mods, defaults.excluded_mods)) {
    entries.push({ label: "Excluded Mods", value: filters.excluded_mods.join(", ") || "None" });
  }
}

export function summarizePresetFilters(
  rawFilters: Partial<RecommendationFilters> | RecommendationSettings
): FilterSummaryEntry[] {
  const filters = extractPresetFilters(rawFilters);
  const defaults = createDefaultFilters();
  const entries: FilterSummaryEntry[] = [];

  appendModAndStatusSummaries(entries, filters, defaults);

  if (filters.min_date !== null || filters.max_date !== null) {
    entries.push({ label: "Date", value: formatDateRangeSummary(filters.min_date, filters.max_date) });
  }
  for (const [key, label] of RANGE_FILTER_FIELDS) {
    const minVal = filters[`min_${key}`];
    const maxVal = filters[`max_${key}`];
    if (minVal !== null || maxVal !== null) {
      entries.push({ label, value: formatRangeValue(minVal, maxVal) });
    }
  }
  for (const { key: nestedKey, summaryLabel } of NESTED_DIFFICULTY_GROUPS) {
    const changed = DIFFICULTY_FEATURE_FIELDS.filter(
      ({ key }) => filters[nestedKey][key] !== defaults[nestedKey][key]
    ).map(({ key, shortLabel }) => `${shortLabel}: ${filters[nestedKey][key]}`);
    if (changed.length > 0) entries.push({ label: summaryLabel, value: changed.join(", ") });
  }
  for (const [key, label] of SCORING_FIELDS) {
    if (filters[key] !== defaults[key]) entries.push({ label, value: String(filters[key]) });
  }

  return entries;
}
