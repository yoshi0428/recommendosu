import type {
  BeatmapStatus,
  CandidateRangeKey,
  DifficultyFeatureKey,
  DifficultyFeatureMap,
  EntityId,
  ExclusionFilterKey,
  ModName,
  NestedDifficultySettingKey,
  Recommendation,
  RecommendationSettings,
  ScoringFieldKey,
} from "../types/recommendation";

const DEFAULT_DIFFICULTY_STD_FLOORS: DifficultyFeatureMap = {
  star_rating: 0.35,
  ar: 0.5,
  od: 0.5,
  bpm: 15.0,
};

const DEFAULT_DIFFICULTY_FEATURE_WEIGHTS: DifficultyFeatureMap = {
  star_rating: 4.0,
  ar: 1.5,
  od: 1.0,
  bpm: 0.5,
};

/**
 * Individual mods in display order.
 * Keep in sync with `Mods.INDIVIDUAL_MODS` in `shared/.../Mods.java`
 * (verified by `SharedConstantsAndFrontendContractTest`).
 */
export const INDIVIDUAL_MODS: readonly ModName[] = [
  "NM",
  "HD",
  "HR",
  "DT",
  "EZ",
  "HT",
  "FL",
];

/**
 * Mod combinations with precomputed variants in the recommender catalog.
 * Keep in sync with `Mods.MOD_COMBINATIONS` in `shared/.../Mods.java`.
 */
export const MOD_COMBINATIONS: ReadonlyArray<readonly ModName[]> = [
  ["HD"], ["HR"], ["DT"], ["EZ"], ["HT"], ["FL"],
  ["HD", "HR"], ["HD", "DT"], ["HD", "HR", "DT"], ["HR", "DT"],
  ["EZ", "DT"], ["EZ", "HD"], ["EZ", "HT"], ["HD", "HT"], ["HR", "HT"],
  ["HD", "HR", "FL"], ["HD", "FL"], ["HR", "FL"], ["DT", "FL"],
];

/** Mirrors `Mods.DEFAULT_EXCLUDED_MODS` in the backend. */
export const DEFAULT_EXCLUDED_MODS: readonly ModName[] = ["EZ", "HT", "FL"];

/** Mirrors `Mods.BEATMAP_STATUSES` in the backend. */
export const BEATMAP_STATUSES: readonly BeatmapStatus[] = [
  "ranked",
  "loved",
  "qualified",
  "pending",
  "wip",
  "graveyard",
];

/** Mirrors `Mods.DEFAULT_BEATMAP_STATUSES` in the backend. */
export const DEFAULT_BEATMAP_STATUSES: readonly BeatmapStatus[] = [
  "ranked",
  "loved",
];

export const UNRANKED_BEATMAP_STATUSES: readonly BeatmapStatus[] = [
  "qualified",
  "pending",
  "wip",
  "graveyard",
];

export const BEATMAP_STATUS_OPTIONS: ReadonlyArray<
  readonly [BeatmapStatus, string]
> = [
  ["ranked", "Ranked"],
  ["loved", "Loved"],
  ["qualified", "Qualified"],
  ["pending", "Pending"],
  ["wip", "WIP"],
  ["graveyard", "Graveyard"],
];

export const BEATMAP_STATUS_LABELS: Record<BeatmapStatus, string> =
  Object.fromEntries(BEATMAP_STATUS_OPTIONS) as Record<BeatmapStatus, string>;

export interface ExclusionFilterField {
  readonly id: string;
  readonly key: ExclusionFilterKey;
  readonly label: string;
  readonly defaultValue: boolean;
}

export const EXCLUSION_FILTER_FIELDS: readonly ExclusionFilterField[] = [
  { id: "exclude-already-played", key: "exclude_already_played", label: "Already Played", defaultValue: true },
  { id: "exclude-dismissed", key: "exclude_dismissed", label: "Dismissed Maps", defaultValue: true },
  { id: "exclude-recent-plays", key: "exclude_recent_plays", label: "Recent Plays", defaultValue: false },
];

export interface DifficultyFeatureField {
  readonly key: DifficultyFeatureKey;
  readonly label: string;
  readonly shortLabel: string;
}

export const DIFFICULTY_FEATURE_FIELDS: readonly DifficultyFeatureField[] = [
  { key: "star_rating", label: "Star Rating", shortLabel: "Stars" },
  { key: "ar", label: "AR", shortLabel: "AR" },
  { key: "od", label: "OD", shortLabel: "OD" },
  { key: "bpm", label: "BPM", shortLabel: "BPM" },
];

export interface NestedDifficultyGroup {
  readonly key: NestedDifficultySettingKey;
  readonly title: string;
  readonly summaryLabel: string;
}

export const NESTED_DIFFICULTY_GROUPS: readonly NestedDifficultyGroup[] = [
  { key: "difficulty_std_floors", title: "Difficulty Standard Deviation Floors", summaryLabel: "Difficulty Std Floors" },
  { key: "difficulty_feature_weights", title: "Difficulty Feature Weights", summaryLabel: "Difficulty Weights" },
];

export const RANGE_FILTER_FIELDS: ReadonlyArray<
  readonly [CandidateRangeKey, string]
> = [
  ["stars", "Stars"],
  ["bpm", "BPM"],
  ["pp", "PP"],
  ["cs", "CS"],
  ["ar", "AR"],
  ["od", "OD"],
  ["length", "Length"],
  ["combo", "Combo"],
];

/** Earliest beatmap year/date supported by the catalog (mirrors `Mods.MIN_BEATMAP_YEAR`). */
export const MIN_BEATMAP_YEAR = 2007;
export const MIN_BEATMAP_DATE = `${MIN_BEATMAP_YEAR}-01-01`;

export const getMaxBeatmapYear = (): number =>
  Math.max(2026, new Date().getUTCFullYear());

export const getMaxBeatmapDate = (): string => `${getMaxBeatmapYear()}-12-31`;

const ISO_DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;

/** Validates a strict `YYYY-MM-DD` beatmap date within catalog bounds, returning normalized ISO or `null`. */
export function sanitizeBeatmapDate(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  const match = ISO_DATE_RE.exec(trimmed);
  if (!match) return null;
  const [year, month, day] = [
    Number.parseInt(match[1], 10),
    Number.parseInt(match[2], 10),
    Number.parseInt(match[3], 10),
  ];
  if (year < MIN_BEATMAP_YEAR || year > getMaxBeatmapYear()) return null;
  const dt = new Date(Date.UTC(year, month - 1, day));
  if (
    dt.getUTCFullYear() !== year ||
    dt.getUTCMonth() !== month - 1 ||
    dt.getUTCDate() !== day
  ) {
    return null;
  }
  return trimmed;
}

/** Converts a legacy integer year (`min_year`/`max_year`) to its inclusive start or end ISO date. */
export function legacyYearToDate(
  value: unknown,
  bound: "start" | "end"
): string | null {
  if (
    typeof value !== "number" ||
    !Number.isInteger(value) ||
    value < MIN_BEATMAP_YEAR ||
    value > getMaxBeatmapYear()
  ) {
    return null;
  }
  return bound === "start" ? `${value}-01-01` : `${value}-12-31`;
}

/** Computes a UTC `YYYY-MM-DD` cutoff date relative to `now`. */
export function computeRelativeDateCutoff(
  unit: "days" | "months" | "years",
  amount: number,
  now: Date = new Date()
): string {
  const dt = new Date(
    Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate())
  );
  if (unit === "days") dt.setUTCDate(dt.getUTCDate() - amount);
  else if (unit === "months") dt.setUTCMonth(dt.getUTCMonth() - amount);
  else dt.setUTCFullYear(dt.getUTCFullYear() - amount);
  const iso = dt.toISOString().slice(0, 10);
  return iso < MIN_BEATMAP_DATE ? MIN_BEATMAP_DATE : iso;
}

export const SCORING_SECTIONS: ReadonlyArray<
  readonly [string, ReadonlyArray<readonly [ScoringFieldKey, string]>]
> = [
  [
    "Mod Interaction Weights",
    [
      ["top_weight", "Top Play Weight"],
      ["recent_weight", "Recent Play Weight"],
      ["pp_weight", "PP Weight"],
    ],
  ],
  [
    "Ability Profile",
    [
      ["ability_top_weight", "Top Play Ability Weight"],
      ["ability_recent_weight", "Recent Play Ability Weight"],
      ["ability_pp_weight", "PP Ability Weight"],
      ["recency_half_life_days", "Recency Half-Life (days)"],
    ],
  ],
];

export const SCORING_FIELDS: ReadonlyArray<readonly [ScoringFieldKey, string]> =
  SCORING_SECTIONS.flatMap(([, fields]) => fields);

const SCORING_DEFAULTS: Record<ScoringFieldKey, number> = {
  top_weight: 3.0,
  recent_weight: 1.0,
  pp_weight: 0.25,
  ability_top_weight: 1.0,
  ability_recent_weight: 2.0,
  ability_pp_weight: 0.05,
  recency_half_life_days: 30.0,
};

/**
 * Builds a fresh copy of all UI-editable settings for `POST /recommend`.
 * Non-UI parameters remain omitted and fall back to backend defaults.
 */
export function createDefaultSettings(): RecommendationSettings {
  const ranges: Record<string, null> = {};
  for (const [name] of RANGE_FILTER_FIELDS) {
    ranges[`min_${name}`] = null;
    ranges[`max_${name}`] = null;
  }
  return {
    player_id: null,
    beatmap_statuses: [...DEFAULT_BEATMAP_STATUSES],
    mods: [],
    excluded_mods: [...DEFAULT_EXCLUDED_MODS],
    exact_mods: false,
    exclude_already_played: true,
    exclude_dismissed: true,
    exclude_recent_plays: false,
    ...(ranges as Record<
      `${"min" | "max"}_${CandidateRangeKey}`,
      number | null
    >),
    min_date: null,
    max_date: null,
    difficulty_std_floors: { ...DEFAULT_DIFFICULTY_STD_FLOORS },
    difficulty_feature_weights: { ...DEFAULT_DIFFICULTY_FEATURE_WEIGHTS },
    ...SCORING_DEFAULTS,
  };
}

/** Unique per-variant key (`variant_id` before `beatmap_id`). */
export const variantKeyOf = (
  recommendation:
    | Pick<Recommendation, "variant_id" | "beatmap_id">
    | null
    | undefined
): EntityId | undefined =>
  recommendation?.variant_id ?? recommendation?.beatmap_id;

/** Extracts a non-empty message from an unknown thrown value. */
export const getErrorMessage = (err: unknown, fallback: string): string =>
  err instanceof Error && err.message ? err.message : fallback;

/** Formats a mod string as `"NM"` or `"+HD"`, `"+HDDT"`, etc. */
export const formatModBadge = (mods?: string | null): string =>
  mods && mods !== "NM" ? `+${mods}` : "NM";

/** Formats a non-NM mod string as a `" +HD"` suffix, or `""` for NM/empty. */
export const formatModSuffix = (mods?: string | null): string =>
  mods && mods !== "NM" ? ` +${mods}` : "";

/** Formats a recommendation's human-readable title with fallback to `Beatmap <id>`. */
export const formatBeatmapTitle = (
  recommendation:
    | Pick<Recommendation, "artist" | "title" | "version" | "beatmap_id">
    | null
    | undefined,
  includeVersion = false
): string => {
  if (!recommendation?.title) {
    return `Beatmap ${recommendation?.beatmap_id ?? ""}`.trim();
  }
  const base = `${recommendation.artist} - ${recommendation.title}`;
  return includeVersion ? `${base} [${recommendation.version}]` : base;
};

/** Formats matched beatmap metadata as `[Artist - ]Title[ [Difficulty]]`. */
export const formatMatchedBeatmapTitle = (
  rec: Pick<
    Recommendation,
    "matched_beatmap_artist" | "matched_beatmap_title" | "matched_difficulty_name"
  >
): string => {
  const artist = rec.matched_beatmap_artist
    ? `${rec.matched_beatmap_artist} - `
    : "";
  const diff = rec.matched_difficulty_name
    ? ` [${rec.matched_difficulty_name}]`
    : "";
  return `${artist}${rec.matched_beatmap_title ?? ""}${diff}`;
};

/** Formats an ISO timestamp or `YYYY-MM-DD` string in UTC (e.g. `Dec 27, 2026` or `November 1, 2026`). */
export function formatUtcDate(
  value?: string | null,
  month: "short" | "long" = "short"
): string | null {
  if (!value) return null;
  const iso = ISO_DATE_RE.test(value) ? `${value}T00:00:00Z` : value;
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return null;
  return parsed.toLocaleDateString("en-US", {
    year: "numeric",
    month,
    day: "numeric",
    timeZone: "UTC",
  });
}
