# Scoring & Classifier Math Reference

This document specifies the mathematical formulas implemented by the recommendation engine (`backend/src/main/java/com/recommendosu/backend/recommend/`) and offline beatmap classifier (`classifier/core/`).

All equations are written symbolically and mapped to field names in [`RecommendationSettings.java`](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationSettings.java) and default constants in [`ScoringDefaults.java`](../shared/src/main/java/com/recommendosu/shared/ScoringDefaults.java), rather than duplicating raw numeric defaults that may be tuned over time. For how these scoring components and weights are evaluated offline and online, see [EVALUATION.md](EVALUATION.md).

![Scoring pipeline](./res/scoring_pipeline.svg)

*(Source: [scoring_pipeline.d2](diagrams/scoring_pipeline.d2); regenerate SVGs via `./docs/diagrams/render.sh`.)*

Failed plays (`rank == "F"`) are excluded from all preference, similarity, and difficulty calculations, though they still count as played when `exclude_already_played` is enabled.

---

## Symbol Legend

| Symbol | Code Setting / Constant |
| --- | --- |
| $H$ | `recency_half_life_days` |
| $w_{\text{top}}, w_{\text{rec}}, w_{\text{pp}}$ | `top_weight`, `recent_weight`, `pp_weight` |
| $w_{\text{ab,top}}, w_{\text{ab,rec}}, w_{\text{ab,pp}}$ | `ability_top_weight`, `ability_recent_weight`, `ability_pp_weight` |
| $w_f^{\text{sim}}$ | `similarity_feature_weights[f]` |
| $w_f^{\text{diff}}, \sigma_{f,\text{floor}}$ | `difficulty_feature_weights[f]`, `difficulty_std_floors[f]` |
| $\alpha$ | `difficulty_star_std_multiplier` |
| $\lambda$ | `mlp_weight` (offline classifier blend in `classifier/core/model.py`) |
| $w_c, w_m, w_d, w_{\text{cl}}$ | `recommendation_config.weights` (`content`, `mod_preference`, `difficulty`, `classifier`) |

---

## 1. Score Weighting & Recency Decay

**Source:** [`AbilityMath.java`](../backend/src/main/java/com/recommendosu/backend/recommend/AbilityMath.java)

### Sublinear PP Factor (`AbilityMath.ppWeightFactor`)

Given a score's awarded performance points $p$ and scaling weight $w$:

$$
f_{\text{pp}}(p, w) =
\begin{cases}
1 + w \cdot \frac{\sqrt{p}}{10} & \text{if } p \text{ is finite and } p > 0 \\
1 & \text{otherwise}
\end{cases}
$$

Using $\sqrt{p}$ prevents high-pp outlier scores from drowning out the rest of a player's profile.

### Exponential Recency Decay (`AbilityMath.getRecencyWeight`)

For a play recorded $\Delta t \ge 0$ days ago with half-life $H$ (`recency_half_life_days`):

$$
r(\Delta t) = 2^{-\Delta t / H}
$$

Missing or unparseable timestamps default to $r = 1$.

### Ability Score Weight (`AbilityMath.getAbilityScoreWeight`)

Used by both difficulty profiling and NM1–NM5 category preference estimation:

$$
w_{\text{ab}}(s) = r(\Delta t_s) \cdot w_{\text{src}}(s) \cdot f_{\text{pp}}(p_s, w_{\text{ab,pp}})
$$

where

$$
w_{\text{src}}(s) =
\begin{cases}
w_{\text{ab,top}} & \text{if source is top or top,recent} \\
w_{\text{ab,rec}} & \text{if source is recent} \\
1 & \text{otherwise}
\end{cases}
$$

### Weighted Mean & Population Standard Deviation (`AbilityMath.weightedMeanAndStd`)

For observations $x_1, \dots, x_n$ with weights $w_1, \dots, w_n$ (falling back to uniform $w_i = 1$ if $\sum_i w_i \le 0$):

$$
W = \sum_{i=1}^{n} w_i, \qquad
\mu = \frac{1}{W} \sum_{i=1}^{n} w_i x_i, \qquad
\sigma = \sqrt{\max\left(0, \frac{1}{W} \sum_{i=1}^{n} w_i (x_i - \mu)^2\right)}
$$

---

## 2. Content Similarity

**Source:** [`ContentSimilarity.java`](../backend/src/main/java/com/recommendosu/backend/recommend/ContentSimilarity.java)

Content similarity compares each candidate beatmap's NoMod (NM) attributes against the NM attributes of the player's distinct non-failed seed beatmaps $S$, over the 10 features in `ContentSimilarity.SIMILARITY_FEATURES`:

> `star_rating`, `bpm`, `length_seconds`, `object_count`, `ar`, `od`, `circle_size`, `pp_aim`, `pp_speed`, `pp_acc`

Non-finite or missing feature values are replaced with $0$ before scaling.

### Winsorized Reference Scaling (`ContentSimilarity.robustFeatureScaling`)

Across all NM rows in the catalog, each feature column $f$ is clamped to its linearly interpolated 0.1% and 99.9% quantiles ($q_{0.1,f}$ and $q_{99.9,f}$) before computing population mean $\mu_f$ and standard deviation $\sigma_f$ (replacing $\sigma_f = 0$ with $1$):

$$
\tilde{x}_{b,f} = \mathrm{clamp}(x_{b,f}, q_{0.1,f}, q_{99.9,f}), \qquad
z_{b,f} = \frac{x_{b,f} - \mu_f}{\sigma_f}
$$

Clamping before computing $(\mu_f, \sigma_f)$ prevents extreme loved/gimmick outliers (e.g., 10,000 BPM maps) from compressing normal beatmaps together, while keeping each beatmap's own z-score $z_{b,f}$ unclipped.

### Distance-to-Similarity (`ContentSimilarity.buildSeedSimilarity`)

With per-feature weights $w_f^{\text{sim}}$ from `similarity_feature_weights` (defaulting to $1.0$ if omitted), the weighted Euclidean distance between candidate $c$ and seed $s \in S$ is:

$$
D(c, s) = \sqrt{\sum_{f=1}^{10} \left(w_f^{\text{sim}} (z_{c,f} - z_{s,f})\right)^2}, \qquad
\mathrm{sim}(c, s) = \frac{1}{1 + D(c, s)} \in (0, 1]
$$

Each candidate keeps only its highest similarity to any seed play:

$$
\mathrm{sim}(c) = \max_{s \in S} \mathrm{sim}(c, s) = \frac{1}{1 + \min_{s \in S} D(c, s)}
$$

### Early Filter Pre-Masking (`VariantRanking.computeEligibleBeatmapMask`)

Before invoking `ContentSimilarity`, `RecommenderService` runs a fast parallel pre-pass over `VariantTable` producing a boolean `eligibleMask[b]` that marks only beatmaps with at least one variant satisfying all active status, date, combo, mod, star-window, and numeric range filters. `ContentSimilarity` skips beatmaps where `eligibleMask[b]` is `false`. Because the winsorized reference scaling $(\mu_f, \sigma_f)$ is precomputed once across the entire catalog and $\max_{s \in S} \mathrm{sim}(c, s)$ depends only on candidate $c$ and seed set $S$, skipping filter-ineligible beatmaps produces mathematically identical similarities and rankings while avoiding distance computations on discarded candidates.

In single-map similarity mode (`seed_beatmap_id` set), `ContentSimilarity.SingleVariantScorer` replaces the NM-only seed set with a single mod-adjusted seed variant and evaluates $\mathrm{sim}(v, v_{\text{seed}})$ directly per candidate variant row using the same global standard deviations $\sigma_f$ and weights $w_f^{\text{sim}}$.

---

## 3. Mod Affinity

**Source:** [`ModPreferences.java`](../backend/src/main/java/com/recommendosu/backend/recommend/ModPreferences.java)

Each non-failed score's mod combination is canonicalized via `Mods.canonicalizeMods` (mapping `NC` to `DT` and ordering acronyms by `Mods.MOD_ORDER`) and weighted by:

$$
w_{\text{mod}}(s) =
\begin{cases}
w_{\text{top}} \cdot f_{\text{pp}}(p_s, w_{\text{pp}}) & \text{if isTopSource}(s) \\
w_{\text{rec}} \cdot f_{\text{pp}}(p_s, w_{\text{pp}}) & \text{otherwise}
\end{cases}
$$

Summing weights per canonical mod combination $k$ yields $R_k = \sum_{s} w_{\text{mod}}(s)$ over scores played with mod $k$. Raw totals are log-compressed and max-normalized (`ModPreferences.normalizeModPreferences`):

$$
m(k) = \frac{\ln(1 + R_k)}{\max_j \ln(1 + R_j)} \in [0, 1]
$$

Log compression ensures the player's primary mod receives $1.0$ while secondary mods (e.g., occasional `HR` or `HD` plays) still contribute meaningfully instead of collapsing near zero. Unplayed mod combinations receive $0$.

---

## 4. Difficulty Profile & Gaussian Match

**Source:** [`VariantRanking.java`](../backend/src/main/java/com/recommendosu/backend/recommend/VariantRanking.java)

### Player Difficulty Profile (`VariantRanking.getPlayerDifficultyProfiles`)

Each non-failed score is joined to its exact mod-adjusted catalog variant (`getPlayerPlayedVariants`; when `exclude_recent_plays` is true, recent-only plays are omitted). Weighted $(\mu_f, \sigma_f)$ are computed for five features:

| Feature $f$ | Eligible scores | Weight per score $s$ |
| --- | --- | --- |
| `ar`, `od`, `bpm` | All matched plays | $w_{\text{ab}}(s)$ |
| `star_rating` | Matched plays with finite $p_s$ (when $p_{\max} \gt 0$) | $w_{\text{ab}}(s) \cdot \sqrt{p_s / p_{\max}}$, where $p_{\max}$ is the player's highest top-play pp |
| `pp` | Top plays sorted descending by pp (0-based rank $i$) | $0.80^i$ (`PP_RANK_DECAY`) |

Scaling `star_rating` weights by $\sqrt{p_s / p_{\max}}$ prevents low-pp passes or warm-up maps from dragging down a player's estimated star-rating ability.

### Automatic Star-Rating Window (`VariantRanking.resolveStarWindow`)

When the player has a valid $(\mu_{\text{SR}}, \sigma_{\text{SR}})$ and the user did not supply explicit `min_stars` or `max_stars`, candidate variants are pre-filtered to:

$$
s_{\min} = \mu_{\text{SR}} - \alpha \sigma_{\text{SR}}, \qquad
s_{\max} =
\begin{cases}
+\infty & \text{if min pp filter is set} \\
\mu_{\text{SR}} + \alpha \sigma_{\text{SR}} & \text{otherwise}
\end{cases}
$$

where $\alpha$ is `difficulty_star_std_multiplier`. Explicit user bounds always take precedence (defaulting an omitted bound to $0$ or $+\infty$).

### Gaussian Difficulty Score (`VariantRanking.computeDifficultyScore`)

For a candidate variant $v$ with mod-adjusted values $x_{v,f}$ across the active difficulty features $F_v$ (`star_rating`, `ar`, `od`, `bpm`) where both the player profile and $x_{v,f}$ are finite:

$$
z_f(v) = \frac{x_{v,f} - \mu_f}{\max(\sigma_f, \sigma_{f,\text{floor}})}, \qquad
d(v) = \exp\left(-\frac{1}{2} \cdot \frac{\sum_{f \in F_v} w_f^{\text{diff}} z_f(v)^2}{\sum_{f \in F_v} w_f^{\text{diff}}}\right) \in (0, 1]
$$

Standard-deviation floors (`difficulty_std_floors`) prevent hyper-specialized players (e.g., constant AR 9.0) from zeroing out nearby maps. If no profile feature is active ($F_v = \emptyset$), $d(v) = 0.5$ (`NEUTRAL_DIFF_SCORE`).

---

## 5. Tournament Classifier Influence

**Sources:** [`ClassifierInfluence.java`](../backend/src/main/java/com/recommendosu/backend/recommend/ClassifierInfluence.java), [`classifier/core/model.py`](../classifier/core/model.py), [`classifier/core/features.py`](../classifier/core/features.py)

### Player Skill Preferences (`ClassifierInfluence.getPlayerCategoryPreferences`)

Every catalog beatmap $b$ with complete offline predictions carries a 5-slot probability vector $p_b = (p_{b,1}, \dots, p_{b,5})$ over `NM1`–`NM5` (Aim, Streams, Alt, Tech, Speed) summing to $1$. For all non-failed plays on beatmaps with complete predictions:

$$
T_k = \sum_s w_{\text{ab}}(s) \cdot p_{b_s, k}, \qquad
\pi_k = \frac{T_k}{\sum_{j=1}^{5} T_j}
$$

### Per-Beatmap Classifier Score (`ClassifierInfluence.PreparedPreferences.scoreBeatmap`)

Each beatmap $b$ with stored predictions is scored via the max-normalized dot product:

$$
c(b) = \mathrm{clamp}_{[0, 1]}\left(\frac{\sum_{k=1}^{5} p_{b,k} \pi_k}{\max_k \pi_k}\right)
$$

Dividing by $\max_k \pi_k$ ensures that a pure beatmap in the player's top skill slot reaches $1.0$ regardless of how spread out $\pi$ is. Unclassified beatmaps receive $0$.

### Offline Ensemble Formulation (`classifier/core/`)

Offline precomputation (`catalog/ingest/incremental_builder.py` via `cli.py build` / `cli.py reclassify`) extracts a 297-feature vector per beatmap (`extract_features_from_bytes`: `.osu` rhythm, geometry, slider, and windowed-density features plus NM/HD/HR/DT stats where skill pp components are normalized by $\text{SR}^3$ because osu! pp scales approximately cubically with star rating). Five `GroupKFold` folds (grouped by `beatmapset_id`) each blend one multi-output XGBoost tree model and one 2-layer tabular MLP (`StandardScaler -> 256 -> 128 -> 5` with LayerNorm + SiLU):

$$
\hat{p}_{b,j} = \frac{1}{5} \sum_{k=1}^{5} \left((1 - \lambda) p^{(k)}_{\text{XGB},j}(b) + \lambda p^{(k)}_{\text{MLP},j}(b)\right), \qquad
p_{b,j} = \frac{\hat{p}_{b,j}}{\sum_{r=1}^{5} \hat{p}_{b,r}}
$$

with blend weight $\lambda$ (`mlp_weight`), falling back to uniform $1/5$ if the sum is $0$.

---

## 6. Composite Score & Multi-Key Ranking

**Source:** [`VariantRanking.java`](../backend/src/main/java/com/recommendosu/backend/recommend/VariantRanking.java)

Each variant $v$ belonging to beatmap $b_v$ with mod combination $k_v$ that passes all mod, multi-select status (`beatmap_statuses`), last-updated date (`min_date`/`max_date`, with legacy `min_year`/`max_year` fallback), star-window, and numeric range filters receives:

$$
S_{\text{final}}(v) = w_c \cdot \mathrm{sim}(b_v) + w_m \cdot m(k_v) + w_d \cdot d(v) + w_{\text{cl}} \cdot c(b_v)
$$

using `recommendation_config.weights`.

### Zero-Boxing Descending Sort (`VariantRanking.rankVariants` / `packRow` / `descendingFloatBits`)

To sort up to ~3 million matched variants in parallel without boxing `Integer` objects, each candidate's primary sort key (`float32`, computed inline via `computeSortKey`) is mapped to an order-preserving signed 32-bit integer whose ascending order equals the descending float order (with `-0.0f` normalized to `0` and `NaN` placed last at `Integer.MAX_VALUE`), then packed with its catalog variant row index `row` into a `long`:

$$
\mathrm{packed}[i] = \left(\mathrm{uint64}(\mathrm{descendingFloatBits}(\mathrm{key}_0(\mathrm{row}))) \ll 32\right) \lor \mathrm{row}
$$

`Arrays.parallelSort(packed)` sorts the entire matched pool in primitive memory; only contiguous runs sharing identical upper 32 bits are tie-broken by the remaining `recommendation_config.sort_keys` (`resolveSecondaryTies`).
