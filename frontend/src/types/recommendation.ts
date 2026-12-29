export type ModName = "NM" | "HD" | "HR" | "DT" | "EZ" | "HT" | "FL";

export type BeatmapStatus =
  | "ranked"
  | "loved"
  | "qualified"
  | "pending"
  | "wip"
  | "graveyard";

export type ExclusionFilterKey =
  | "exclude_already_played"
  | "exclude_dismissed"
  | "exclude_recent_plays";

export type DifficultyFeatureKey = "star_rating" | "ar" | "od" | "bpm";

export type DifficultyFeatureMap = Record<DifficultyFeatureKey, number>;

export type NestedDifficultySettingKey =
  | "difficulty_std_floors"
  | "difficulty_feature_weights";

export type CandidateRangeKey =
  | "stars"
  | "bpm"
  | "pp"
  | "cs"
  | "ar"
  | "od"
  | "length"
  | "combo";

export type ScoringFieldKey =
  | "top_weight"
  | "recent_weight"
  | "pp_weight"
  | "ability_top_weight"
  | "ability_recent_weight"
  | "ability_pp_weight"
  | "recency_half_life_days";

export type UpdateSettingFn = <K extends keyof RecommendationSettings>(
  key: K,
  value: RecommendationSettings[K]
) => void;

export interface RecommendationFilters {
  beatmap_statuses: BeatmapStatus[];
  mods: ModName[];
  excluded_mods: ModName[];
  exact_mods: boolean;

  exclude_already_played: boolean;
  exclude_dismissed: boolean;
  exclude_recent_plays: boolean;

  min_stars: number | null;
  max_stars: number | null;
  min_bpm: number | null;
  max_bpm: number | null;
  min_pp: number | null;
  max_pp: number | null;
  min_cs: number | null;
  max_cs: number | null;
  min_ar: number | null;
  max_ar: number | null;
  min_od: number | null;
  max_od: number | null;
  min_length: number | null;
  max_length: number | null;
  min_combo: number | null;
  max_combo: number | null;
  min_date: string | null;
  max_date: string | null;

  difficulty_std_floors: DifficultyFeatureMap;
  difficulty_feature_weights: DifficultyFeatureMap;

  top_weight: number;
  recent_weight: number;
  pp_weight: number;

  ability_top_weight: number;
  ability_recent_weight: number;
  ability_pp_weight: number;
  recency_half_life_days: number;
}

export type RecommendationSettings = RecommendationFilters & {
  player_id: number | null;
  seed_beatmap_id?: string | null;
  seed_mods?: string | null;
};

export interface FilterPreset {
  id: string;
  name: string;
  createdAt: string;
  filters: RecommendationFilters;
}

export interface RemotePresetResponse {
  name: string;
  settings: Partial<RecommendationSettings>;
  created_at: string;
  updated_at: string;
}

export interface FilterSummaryEntry {
  label: string;
  value: string;
}

export interface User {
  player_id: number;
  username?: string;
  avatar_url?: string;
  catalog_synced_at?: string | null;
}

export interface ChangelogEntry {
  date: string;
  title: string;
  body: string;
  summary?: string | null;
}

export type EntityId = string | number;

/**
 * Sparse recommendation row store keyed by 0-based row index
 * (O(loaded) memory for 1M–10M+ results).
 */
export type RecommendationRowList = ReadonlyMap<number, Recommendation>;

export interface Recommendation {
  variant_id?: EntityId;
  beatmap_id: EntityId;
  beatmapset_id?: EntityId | null;
  artist?: string;
  title?: string;
  version?: string;
  mods?: string;
  status?: string;
  star_rating?: number | null;
  bpm?: number | null;
  circle_size?: number | null;
  ar?: number | null;
  od?: number | null;
  length_seconds?: number | null;
  max_combo?: number | null;
  pp?: number | null;

  final_score?: number;
  content_similarity?: number;
  difficulty_score?: number;
  mod_preference?: number;
  classifier_score?: number;
  similarity_score?: number | null;

  matched_beatmap_id?: EntityId | null;
  matched_score_id?: EntityId | null;
  matched_beatmap_title?: string | null;
  matched_beatmap_artist?: string | null;
  matched_difficulty_name?: string | null;
  matched_mods?: string | null;
  matched_source?: "TOP_PLAY" | "RECENT_PLAY" | "SEED_MAP" | null;
}

export interface PlayerProfile {
  player_id: number;
  score_count: number;
  star_rating_mean?: number | null;
  star_rating_std?: number | null;
  ar_mean?: number | null;
  ar_std?: number | null;
  od_mean?: number | null;
  od_std?: number | null;
  bpm_mean?: number | null;
  bpm_std?: number | null;
  pp_mean?: number | null;
  pp_std?: number | null;
  mod_preferences?: Record<string, number>;
  skill_preferences?: Record<string, number>;
}

export interface RecommendationPageResponse {
  recommendation_id?: string;
  player_id?: number | null;
  recommendations: Recommendation[];
  total_count: number;
  positions?: number[];
  player_profile?: PlayerProfile | null;
}

export type FeedbackEventType =
  | "preview"
  | "details"
  | "open"
  | "dismiss"
  | "undo_dismiss";

export interface FeedbackEvent {
  event_type: FeedbackEventType;
  recommendation_id: string | null;
  variant_id?: EntityId;
  position?: number;
  for_player_id?: number | null;
  final_score?: number;
}
