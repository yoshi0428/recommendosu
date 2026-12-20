export type ModName = "NM" | "HD" | "HR" | "DT" | "EZ" | "HT" | "FL";

export type BeatmapStatus = "all" | "ranked" | "loved";

export type DifficultyFeatureKey = "star_rating" | "ar" | "od" | "bpm";

export type DifficultyFeatureMap = Record<DifficultyFeatureKey, number>;

export type NestedDifficultySettingKey =
  | "difficulty_std_floors"
  | "difficulty_feature_weights";

export type UpdateSettingFn = <K extends keyof RecommendationSettings>(
  key: K,
  value: RecommendationSettings[K]
) => void;

export type UpdateNestedSettingFn = (
  key: NestedDifficultySettingKey,
  name: DifficultyFeatureKey,
  value: number
) => void;

export interface RecommendationFilters {
  beatmap_status: BeatmapStatus;
  mods: ModName[];
  excluded_mods: ModName[];
  exclude_already_played: boolean;
  exclude_recent_plays: boolean;
  exact_mods: boolean;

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
  min_year: number | null;
  max_year: number | null;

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

export interface RecommendationSettings {
  player_id: number | null;
  beatmap_status: BeatmapStatus;
  mods: ModName[];
  excluded_mods: ModName[];
  exclude_already_played?: boolean;
  exclude_recent_plays?: boolean;
  exact_mods?: boolean;

  min_stars: number | null;
  max_stars: number | null;
  min_bpm: number | null;
  max_bpm: number | null;
  min_pp: number | null;
  max_pp: number | null;
  min_cs?: number | null;
  max_cs?: number | null;
  min_ar: number | null;
  max_ar: number | null;
  min_od: number | null;
  max_od: number | null;
  min_length?: number | null;
  max_length?: number | null;
  min_combo?: number | null;
  max_combo?: number | null;
  min_year?: number | null;
  max_year?: number | null;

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

export interface FilterPreset {
  id: string;
  name: string;
  createdAt: string;
  filters: RecommendationFilters;
}

export interface FilterSummaryEntry {
  label: string;
  value: string;
}

export interface User {
  player_id: number;
  username?: string;
  avatar_url?: string;
}

export interface ChangelogEntry {
  date: string;
  title: string;
  changes: string[];
}

export interface Recommendation {
  variant_id?: string | number;
  beatmap_id: number;
  beatmapset_id?: number | null;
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

  matched_beatmap_id?: number | null;
  matched_score_id?: string | number | null;
  matched_beatmap_title?: string | null;
  matched_beatmap_artist?: string | null;
  matched_difficulty_name?: string | null;
  matched_mods?: string | null;
  matched_source?: "TOP_PLAY" | "RECENT_PLAY" | string | null;
}

export interface RecommendationPageResponse {
  recommendation_id?: string;
  player_id?: number | null;
  recommendations: Recommendation[];
  total_count: number;
  positions?: number[];
}

export type FeedbackEventType =
  | "preview"
  | "details"
  | "open"
  | "dismiss"
  | "undo_dismiss"
  | "like"
  | "unlike";

export type VariantKey = string | number;

export interface FeedbackEvent {
  event_type: FeedbackEventType;
  recommendation_id: string | null;
  variant_id?: VariantKey;
  position?: number;
  for_player_id?: number | null;
  final_score?: number;
  player_id?: number | null;
  beatmap_id?: number;
  mods?: string;
}
