# Recommender Evaluation Reference

This document specifies the offline and online evaluation methodology used to validate `recommendosu`'s ranking engine, justify default weight and filter changes, and guard against regressions.

- Offline evaluator: [`RecommenderEvaluator.java`](../backend/src/main/java/com/recommendosu/backend/recommend/RecommenderEvaluator.java) (unit tests in [`RecommenderEvaluatorTest.java`](../backend/src/test/java/com/recommendosu/backend/RecommenderEvaluatorTest.java))
- Runtime DB sanitizer: [`censor_app_db.py`](../catalog/censor_app_db.py)
- Analysis notebook & saved baseline report: [`recommender_evaluation.ipynb`](../catalog/recommender_evaluation.ipynb) and [`recommender_eval_results.json`](../catalog/recommender_eval_results.json)
- Scoring formulas being evaluated: [SCORING_MATH.md](SCORING_MATH.md)

Evaluation combines two complementary perspectives:
1. Offline temporal holdout and component ablation executed directly through the production Java scoring classes (`ContentSimilarity`, `ModPreferences`, `ClassifierInfluence`, `VariantRanking`) on historical player top plays, eliminating exposure bias and keeping offline metrics bit-for-bit aligned with live serving.
2. Online behavioral telemetry analysis over sanitized production `feedback_events` (`app.public.db`), testing whether higher `final_score` predicts verified 7-day osu! plays after controlling for list position and within-player clustering.

---

## Running `RecommenderEvaluator`

In IntelliJ IDEA, use the `RecommenderEvaluator` run configuration (`.idea/runConfigurations/RecommenderEvaluator.xml`). From the command line:

```bash
# 1. Sanitize a production app.db snapshot first (strips auth/PII/presets and pseudonymizes IDs)
python -m catalog.censor_app_db --input catalog/app.vps.db --output catalog/app.public.db

# 2. Build the backend JAR and run the offline temporal-holdout evaluator
mvn -B package
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -XX:+UseCompactObjectHeaders -Xmx2g \
  -Dloader.main=com.recommendosu.backend.recommend.RecommenderEvaluator \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher
```

### CLI Flags (`RecommenderEvaluator.parseArgs`)

| Flag | Default | Description |
| --- | --- | --- |
| `--db <path>` | `catalog/recommender.db` | Read-only catalog SQLite DB (uses `.jcache` sidecar when enabled) |
| `--app-db <path>` | `catalog/app.public.db` (fallback `catalog/app.db`) | Runtime/sanitized SQLite DB supplying timestamped `scores` |
| `--out <path>` | `catalog/recommender_eval_results.json` | Destination JSON report consumed by `recommender_evaluation.ipynb` |
| `--min-scores <int>` | `30` | Minimum number of timestamped `top` scores required to include a player |
| `--train-frac <double>` | `0.80` | Chronological fraction of each player's `top` plays assigned to training |
| `--no-cache` | off (cache enabled) | Forces direct SQLite catalog load instead of reading `.jcache` |

---

## 1. Offline Temporal Holdout Split

**Source:** `RecommenderEvaluator.buildTemporalSplits`, `RecommenderEvaluator.splitPlayer`

To evaluate generalization to future plays without data leakage, each player is split chronologically rather than randomly:

1. Query `scores` for rows with `source LIKE '%top%'`, non-null `created_at`, and non-null `pp`. Canonicalize mods via `Mods.canonicalizeMods` (mapping `NC` to `DT`, empty to `NM`).
2. Keep players with $n \ge n_{\min}$ scores (default $n_{\min} = 30$) and sort each player's scores ascending by `created_at`: $s_1, s_2, \dots, s_n$.
3. Split at index $k = \lfloor \rho \cdot n \rfloor$ (default $\rho = 0.80$):
   - Training history $T = \{s_1, \dots, s_k\}$ with beatmap set $B_{\text{train}}$.
   - Unseen future ground-truth targets from $\{s_{k+1}, \dots, s_n\}$ strictly excluding any beatmap already present in $B_{\text{train}}$:
     - Beatmap targets $B_{\text{test}} = \{b_s : s \in \{s_{k+1}, \dots, s_n\},\; b_s \notin B_{\text{train}}\}$.
     - Exact `(beatmap, mod)` targets $E_{\text{test}} = \{(b_s, m_s) : s \in \{s_{k+1}, \dots, s_n\},\; b_s \notin B_{\text{train}}\}$.
   - Players with $B_{\text{test}} = \emptyset$ are dropped.
4. Timestamp shift (recency invariance): the production engine evaluates 30-day recency decay relative to `Instant.now()` (see [SCORING_MATH.md](SCORING_MATH.md#1-score-weighting--recency-decay)). Letting $t_{\text{cut}} = t(s_k)$ be the newest training timestamp, every training score timestamp is shifted forward by $\Delta = t_{\text{now}} - t_{\text{cut}}$:

$$
t'(s_i) = t(s_i) + (t_{\text{now}} - t_{\text{cut}}), \qquad i = 1, \dots, k
$$

so $t_{\text{now}} - t'(s_i) = t_{\text{cut}} - t(s_i)$ matches exact live inference age at the split boundary.
5. Candidate filtering mirrors live defaults: `excludeAlreadyPlayed = true` (masking out $B_{\text{train}}$), `excludeDismissed = false`, `excludedMods = [EZ, HT, FL]`, and `limit = RecommendationSettings.MAX_LIMIT`.

---

## 2. Evaluation Protocols & Ablation Suite

**Source:** `RecommenderEvaluator.evaluate`, `RecommenderEvaluator.buildAllSpecs`, `RecommenderEvaluator.preparePlayer`

Each player's `modPrefs`, `diffProfile`, `categoryPrefs`, and `ContentSimilarity` vector are computed once per `(player, srMult)` batch and reused across weight configurations.

### Protocols

| Suite | Star-Rating Filter | Purpose |
| --- | --- | --- |
| Protocol A (`protocol_a`) | Automatic window $\mu_{\text{SR}} \pm \alpha \sigma_{\text{SR}}$ with $\alpha = 1.00$ (`ScoringDefaults.DIFFICULTY_STAR_STD_MULTIPLIER`) | Matches default production serving conditions; emits per-player `NDCG@100` and `ExNDCG@100` arrays for statistical analysis |
| Protocol B (`protocol_b`) | Unbounded (`minStars = 0.0`, `maxStars = 20.0`) | Removes the automatic SR pre-filter (~10.8x larger candidate pool) to test scale invariance and pure scoring precision |
| SR Window Sweep (`sr_window_sweep`) | `Default` weights across $\alpha \in \{1.00, 1.25, 1.50, 1.75, 2.00, 2.50, \text{Unbounded}\}$ | Quantifies the reachability vs. ranking-precision vs. compute-latency (`avg_ms`, `p95_ms`) trade-off |

### Ablation Configurations (`buildAllSpecs`)

| Model / Ablation | $w_c$ (content) | $w_d$ (difficulty) | $w_m$ (mod) | $w_{\text{cl}}$ (classifier) | Sort Keys | Protocol B |
| --- | ---: | ---: | ---: | ---: | --- | :---: |
| `Random (same pool)` | - | - | - | - | Deterministic shuffle | Yes |
| `Mod-Only (pure)` | 0.00 | 0.00 | 1.00 | 0.00 | `final_score` | No |
| `Classifier-Only` | 0.00 | 0.00 | 0.00 | 1.00 | `final_score` | No |
| `Difficulty-Only` | 0.00 | 1.00 | 0.00 | 0.00 | `final_score` | Yes |
| `Content-Only` | 1.00 | 0.00 | 0.00 | 0.00 | `final_score` | Yes |
| `Content + Difficulty` | 0.67 | 0.33 | 0.00 | 0.00 | Production `SORT_KEYS` | No |
| `Prod w/o Classifier` | 0.625 | 0.3125 | 0.0625 | 0.00 | Production `SORT_KEYS` | Yes |
| `Baseline (50/25/05/20)` | 0.50 | 0.25 | 0.05 | 0.20 | Production `SORT_KEYS` | Yes |
| `Default (50/20/10/20)` | 0.50 | 0.20 | 0.10 | 0.20 | Production `SORT_KEYS` | Yes |
| `Mod 0.15 (45/20/15/20)` | 0.45 | 0.20 | 0.15 | 0.20 | Production `SORT_KEYS` | Yes |

Notice that `Prod w/o Classifier` (`0.625 / 0.3125 / 0.0625 / 0`) rescales `Baseline (50/25/05/20)` by $1 / 0.80$ so the relative ratios among `content`, `difficulty`, and `mod_preference` remain identical when isolating the classifier's marginal lift.

The `Random (same pool)` baseline shuffles the exact same filtered candidate array returned by `VariantRanking.rankVariants` using a deterministic SplitMix64 Fisher-Yates shuffle seeded by `31 * playerId + 7` (`shuffleDeterministic`), ensuring identical candidate pools and reproducible metrics across runs.

---

## 3. Offline Ranking Metrics

**Source:** `RecommenderEvaluator.scoreRanking`, `RecommenderEvaluator.RankAccumulator`

Let the ranked output rows for player $u$ be $r_1, r_2, \dots, r_N$ (1-indexed), where $N$ is the eligible variant pool size. Because multiple mod variants of the same beatmap can appear in the list, each target beatmap $b \in B_{\text{test}}$ is credited **at most once** at its first occurrence rank $\text{rank}(b)$ (`seenBm`), and each exact `(beatmap, mod)` pair $e \in E_{\text{test}}$ is credited **at most once** at its first occurrence rank $\text{rank}(e)$ (`seenEx`).

For cutoff $K$:

- Hit Rate at $K$ (`hr20`, `hr50`, `hr100`; exact-mod `ex_hr20`, `ex_hr50`, `ex_hr100`): indicator that at least one unseen target appears in the top $K$:

$$
\text{HR}@K(u) = \mathbb{I}\left[\exists\, t \in B_{\text{test}} : \text{rank}(t) \le K\right]
$$

- Recall at $K$ (`rec50`, `rec100`, `rec500`; exact-mod `ex_rec100`): fraction of unseen targets recovered in the top $K$:

$$
\text{Rec}@K(u) = \frac{1}{|B_{\text{test}}|} \sum_{t \in B_{\text{test}}} \mathbb{I}[\text{rank}(t) \le K]
$$

- Normalized Discounted Cumulative Gain at 100 (`ndcg100`, exact-mod `ex_ndcg100`): position-weighted binary relevance normalized by the best achievable top-100 ranking:

$$
\text{DCG}@100(u) = \sum_{\substack{t \in B_{\text{test}} \\ \text{rank}(t) \le 100}} \frac{1}{\log_2(\text{rank}(t) + 1)}, \qquad
\text{IDCG}@100(u) = \sum_{i=1}^{\min(|B_{\text{test}}|, 100)} \frac{1}{\log_2(i + 1)}, \qquad
\text{NDCG}@100(u) = \frac{\text{DCG}@100(u)}{\text{IDCG}@100(u)}
$$

- Mean Reciprocal Rank (`mrr`, exact-mod `ex_mrr`): reciprocal of the first hit's 1-based rank across the entire list (or $0$ if no target is reachable):

$$
\text{MRR}(u) = \frac{1}{\min_{t \in B_{\text{test}}} \text{rank}(t)}
$$

- Median Rank Percentile (`med_rank_pct`): median of $\text{rank}(t) / N$ over all reachable test beatmaps for player $u$ (or $1.0$ if none are reachable).
- Reachability (`reachability`, `exact_reachability`): fraction of unseen test beatmaps (or exact `(beatmap, mod)` pairs) surviving candidate pre-filtering anywhere in the $N$ ranked rows (`seenBm.size() / |B_test|`).

Macro-averages across all evaluated players are reported for every metric, alongside `avg_pool` (mean $N$), `avg_ms`, and `p95_ms` (wall time for `eligibleMask` + `ContentSimilarity` + `VariantRanking`).

---

## 4. Paired Hypothesis Tests

**Source:** `RecommenderEvaluator.buildPairedTests`, `RecommenderEvaluator.twoSidedSignPValue`

Per-player `NDCG@100` differences are zero-inflated and non-normal, so comparisons between two models $A$ and $B$ across all $n$ players use an exact two-sided paired binomial sign test.

For each player $i \in \{1, \dots, n\}$, let $\Delta_i = M_A(i) - M_B(i)$. Exact ties ($|\Delta_i| \le 10^{-12}$) are dropped, leaving $W$ wins ($\Delta_i > 10^{-12}$) and $L$ losses ($\Delta_i < -10^{-12}$), with $m = W + L$. Under the null hypothesis that neither model tends to beat the other on a given player:

$$
H_0: P(\Delta_i > 0 \mid \Delta_i \neq 0) = 0.5 \quad \text{vs.} \quad H_1: P(\Delta_i > 0 \mid \Delta_i \neq 0) \neq 0.5, \qquad W \sim \text{Binomial}(m, 0.5)
$$

With $k = \min(W, L)$, the exact two-sided p-value is evaluated in log-factorial space (`logFactorial`) to avoid integer overflow:

$$
p = \min\left(1,\; 2 \sum_{i=0}^{k} \exp\left(\ln(m!) - \ln(i!) - \ln((m - i)!) - m \ln 2\right)\right)
$$

`RecommenderEvaluator` runs 9 paired tests on both `NDCG@100` and `ExNDCG@100`:
- Protocol A: `Default` vs `Baseline`, `Default` vs `Prod w/o Classifier`, `Baseline` vs `Prod w/o Classifier`, `Default` vs `Difficulty-Only`, `Default` vs `Content-Only`.
- Protocol B: `Default` vs `Baseline`, `Default` vs `Prod w/o Classifier`.
- SR Sweep: `1.50 * std` vs `1.00 * std`, `Unbounded` vs `1.00 * std`.

---

## 5. Online Behavioral Telemetry

**Source:** [`catalog/recommender_evaluation.ipynb`](../catalog/recommender_evaluation.ipynb) (Sections 2-4)

The web backend logs four interaction event types in `feedback_events`: `open` (beatmap page / `.osz` download click), `details` (score breakdown modal), `preview` (audio preview play), and `dismiss` ("Not interested"). A scheduled task checks each player's recent osu! scores ~20-24 hours later (`checked_at`) and attributes a follow-through play only when a score on that beatmap occurs strictly after the event (`score.created_at > event.created_at`) within 7 days.

To prevent repeated clicks from inflating conversion counts, the notebook restricts to checked self-recommendations (`player_id == for_player_id` and `checked_at IS NOT NULL`) and deduplicates by `(player_id, beatmap_id)` using the earliest timestamp and minimum 0-based rank `position`.

Because raw click counts reflect exposure bias (top rows are seen first), score calibration is evaluated conditionally on opened maps, $Y_{ij} = \mathbb{I}[\text{played within 7d} \mid \text{open}]$, using:

1. Exact Mann-Whitney AUROC of `final_score` for separating played vs. non-played opens:

$$
\text{AUROC} = P(S^+ > S^-) + \frac{1}{2} P(S^+ = S^-)
$$

2. Logistic regression on the log-odds of playing an opened map, both unadjusted (Model 1) and adjusted for list position (Model 2):

$$
\text{Model 1:} \quad \log\left(\frac{P(Y_{ij} = 1)}{1 - P(Y_{ij} = 1)}\right) = \beta_0 + \beta_1 (10 \cdot \text{score}_{ij})
$$

$$
\text{Model 2:} \quad \log\left(\frac{P(Y_{ij} = 1)}{1 - P(Y_{ij} = 1)}\right) = \beta_0 + \beta_1 (10 \cdot \text{score}_{ij}) + \beta_2 \log(1 + \text{pos}_{ij})
$$

Scaling `final_score` by 10 makes $\exp(\beta_1)$ the odds ratio per `+0.10` increase in `final_score`. Because repeated opens from the same player $i$ are correlated, inference uses Liang-Zeger player-clustered sandwich standard errors grouped by `player_id` alongside naive Fisher-information standard errors.

---

## 6. Reference Baseline Findings & Limitations

Measured on the 155,168-beatmap Ranked/Loved catalog (`3,103,360` variants) and sanitized VPS snapshot (`app.public.db`, 35-day telemetry window, 107 offline holdout players with 15,039 train to 3,554 unseen test beatmaps):

| Evaluation Angle | Key Result | Decision Supported |
| --- | --- | --- |
| Online `play \| open` (39 users, 679 opens) | 50.5% played within 7d (median 2.9 min, 84.0% exact mod, 75.2% pass rate); Model 2 `OR = 1.92` per `+0.10` score (cluster-robust $p = 7.2 \times 10^{-5}$) | Higher `final_score` predicts play conversion even after controlling for list position |
| Offline hybrid vs. chance (Protocol A) | `Default (50/20/10/20)` reaches `NDCG@100 = 0.0572` (~52x `Random = 0.0011`), `ExNDCG@100 = 0.0487`, `HR@20 = 36.4%`, `MRR = 0.1803` | Confirms strong ranking signal across unseen future top plays |
| NM1-NM5 classifier ablation | Controlled `Baseline` vs. `Prod w/o Classifier`: `+0.0110` `NDCG@100` (`47W/23L`, $p = 0.0056$) and `+0.0086` `ExNDCG@100` (`42W/21L`, $p = 0.0111$) | Retains the 20% classifier weight |
| Mod preference bump (`0.05` to `0.10`) | `Default` vs. `Baseline`: `+0.0031` `NDCG@100` (`38W/19L`, $p = 0.0164$) and `+0.0038` `ExNDCG@100` (`37W/14L`, $p = 0.0018$); significant in Protocol B too ($p = 7.3 \times 10^{-5}$ exact mod) | Justifies bumping default `mod_preference` from `0.05` to `0.10` (`difficulty` `0.25` to `0.20`) |
| Auto SR window sweep | Widening `1.00 * std` to `1.50 * std` or `Unbounded` increases reachability (76.2% to 87.1%) but loses on per-player `NDCG@100` (`10W/30L`, $p = 0.0022$) while expanding pools 1.5x to 10.8x | Keeps `DIFFICULTY_STAR_STD_MULTIPLIER = 1.00` as default |

### Methodological Limitations

- Conditional online conversion: the web app logs user actions (`open`, `details`, `preview`, `dismiss`) rather than raw list impressions, so online conversion measures $P(\text{play} \mid \text{open})$ rather than impression-level click-through rate.
- Modest online sample size: online logistic regression rests on 36 players with checked opens (679 unique pairs). Player-clustered standard errors account for repeated observations per user, though a larger user base would tighten confidence intervals.
- Offline ground-truth skew: the temporal holdout evaluates against official `top` plays (which skew toward ranked PP maps rather than casual or loved plays) on a self-selected cohort of site users.
