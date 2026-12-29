# Offline Python Pipelines

These pipelines run locally on a development machine rather than on the production VPS. You only need them if you want to retrain the NM1-NM5 beatmap classifier or rebuild `catalog/recommender.db` from `.osu` files. The [Google Drive folder](../README.md#data) already includes prebuilt databases.

For a file-by-file map of `classifier/` and `catalog/`, see [READING_ORDER.md](READING_ORDER.md#part-ii-offline-python-pipelines).

---

## Beatmap Classifier

Run commands below from the repository root (paths in the notes are relative to `classifier/`):

- Data collection: `python -m classifier.dot_osu_extract.osucollector_scraper` writes slot ID lists to `classifier/dot_osu_extract/expanded_collection/<SLOT>.txt` and caches raw JSON under `classifier/dot_osu_extract/outputs/expanded_collection_cache/`. Run `python -m classifier.dot_osu_extract.downloader_backoff classifier/dot_osu_extract/expanded_collection` and place `.osu` files under `data/expanded/<SLOT>/` (and optional curated maps under `data/curated/<SLOT>/`).
- Training (`python -m classifier.train_classifier`): Scans `data/expanded/<SLOT>/*.osu` directly (plus any NM1-NM5 maps unique to `data/curated/<SLOT>/`, customizable via `--osu-dir`, `--extra-osu-dir`, `--no-extra-osu-dir`, `--clean-primary-multicategory`, `--keep-extra-multicategory`, `--workers`, `--out`, `--mlp-weight`, `--device`), computing NM/HD/HR/DT stats on the fly with `rosu-pp-py` (`lazer=True`) alongside `.osu` feature extraction in one single pass, with no intermediate training SQLite databases needed. Each of the 5 `GroupKFold` folds (grouped by beatmapset) trains one joint `XGBClassifier` (`multi_strategy="multi_output_tree"`) and one 2-layer MLP (`297->256->128->5`, `LayerNorm + SiLU + EMA`, exported to portable `.npz` weights).

### Classifier pipeline

![Classifier pipeline](./res/classifier_pipeline.svg)

*(Source: [classifier_pipeline.d2](diagrams/classifier_pipeline.d2); regenerate all SVGs via `./docs/diagrams/render.sh`.)*

Training and inference call the exact same `extract_features()` and `build_variant_stats()` functions with no dataset-wide normalization constants, so there is no training/serving skew. `classifier/tests/test_classifier_features.py` checks that features match identically between training and the recommender catalog database.

---

## Unified Catalog Ingestion & Monthly Sync (`catalog/ingest/`)

The unified pipeline under `catalog/ingest/` replaces manual `.osz` pack downloads and folder-encoded statuses with a resumable, SQLite-backed workflow covering all osu!standard (`mode == 0`) beatmap statuses: `ranked` (`approved` normalized to `ranked`), `loved`, `qualified`, `pending`, `wip`, and `graveyard`.

Every beatmap tracks its own authoritative `status`, `api_md5`, `stored_md5`, `computed_md5`, and `year` (derived from `beatmapset.last_updated`, matching existing Ranked/Loved formatting). Raw `.osu` files are kept compressed in 16 SQLite shards (`catalog/store/shards/osu_shard_00..15.db`) instead of millions of loose files or `.osz` archives.

### Ingestion & sync pipeline

![Unified catalog ingestion and sync pipeline](./res/ingest_pipeline.svg)

*(Source: [ingest_pipeline.d2](diagrams/ingest_pipeline.d2); regenerate all SVGs via `./docs/diagrams/render.sh`.)*

### Storage layout & footprint

- Compressed `.osu` shards (`catalog/store/shards/osu_shard_00..15.db`): Sharded by `beatmap_id % 16` with standard `ROWID` (`beatmap_id INTEGER PRIMARY KEY`), `PRAGMA page_size = 4096`, and RFC 8878 `zstd` level 6 compression (Python 3.14 stdlib `compression.zstd`, with transparent `zstandard`/`zlib` fallback). Exact raw `.osu` bytes are preserved so local MD5 always matches osu!'s `checksum`.
  - Measured on 10,000 real `.osu` files (27.66 KiB raw mean): 8.16 KiB/file on disk (only 10.5% SQLite overhead), ~21 GB at 2.5M beatmaps (~33 GB at 4.0M), at >10,000 verified random reads/s and >27,000 sequential scans/s.
- Control plane (`catalog/store/ingest_state.db`): Tracks `crawl_checkpoints` (`cursor_string`, `watermark_ts`), `beatmapsets`, and `beatmaps` (`fetch_state`, `compute_state`, `quarantine_reason`, `quarantine_detail`, retry backoff).

### Fetching strategy & bandwidth

Stage 2 (`fetch`) runs a continuous multi-worker direct `.osu` streaming pool with persistent HTTPS keep-alive connections, transparent `gzip` wire decompression (~37-60% wire bandwidth reduction), per-host rate-limit header awareness (`Retry-After`, `(X-)Ratelimit-Remaining`, `(X-)Ratelimit-Reset`, `X-Download-Budget-Reset`), fast cross-mirror failover on `5xx`/`404`/`4xx`/MD5 mismatch (pausing on transient `408`/`424` and disabling third-party mirrors on other unexpected `4xx` responses), and strict MD5 verification against osu! API v2's `checksum`:

| Layer | Target | Workers & Pacing | Bandwidth |
|---|---|---|---|
| Primary (streaming) | `osu.ppy.sh/osu/{beatmap_id}` | 2 keep-alive workers @ `0.52s` (~1.92/s, safely under its `2.00/s` leaky-bucket drain rate, honest UA, auto-relaxes on `429`/`4xx`); DMCA/404/empty/4xx immediately relegated to `osu.direct` (disable via `--no-official`) | ~10 KB/diff (gzip) |
| Primary (streaming) | `osu.direct/api/osu/{beatmap_id}` | 1 keep-alive worker @ `5.5s` (~654 req/hr, matching its ~600-650/hr uncached download budget; pauses cleanly until top-of-hour reset) | ~25 KB/diff |

### Monthly sync passes (`sync --mode monthly`)

All `/beatmapsets/search` queries default to `nsfw=true` so explicit-flagged maps are tracked consistently alongside SFW maps:

1. `s=any&m=0&sort=updated_desc` back to `watermark_ts - 48h`: catches new uploads, edited `.osu` files (MD5 changes), and revived graveyard maps.
2. 50-ID batch check (`GET /api/v2/beatmaps?ids[]=...`) on all volatile statuses (`qualified`, `pending`, `wip`): catches silent auto-graveyard transitions (after 28 days of inactivity) and deletions that do not bump `last_updated`.
3. `s=ranked` and `s=loved` (`sort=ranked_desc`) back to `watermark_ts - 48h`: catches `graveyard -> loved` and ranking transitions.
4. Rolling graveyard liveness sweep (`1/12th` of graveyard beatmaps per month, oldest-checked first, with a second-pass confirmation before marking `deleted_at`): prunes deleted/DMCA'd maps without a monthly API spike.

### Incremental build, `rosu-pp-py`, and quarantine

Stage 3 (`build`) runs in-memory 20-mod calculations using `rosu-pp-py` (`lazer=True`, ~170+ beatmaps/s single-threaded, zero `.NET` runtime dependency) inside a hard-timeout `TimedDifficultyPool`, followed immediately by batched NM1-NM5 classifier inference:

- Status/year-only changes (`compute_state = 'status_dirty'`): Applied via direct SQL `UPDATE` on `beatmaps` in milliseconds with zero recomputation.
- Deleted maps: Removed from `recommender.db` (cascading to `beatmap_variants` and `variant_predictions`).
- Date & sync metadata: Stamps `beatmaps.last_updated_date` (packed `YYYYMMDD` UTC derived from `beatmapsets.last_updated`, enabling day-exact date range filtering without bloating `beatmap_variants`) and writes `catalog_metadata('status_synced_at')` at the end of every build so the live backend and Advanced Settings UI can display when map statuses were last synced.
- Full-beatmap quarantine: Any failure during parsing, `rosu-pp-py` calculation, timeout, invalid/non-finite stats, `bm.is_suspicious()`, DB insertion, or NM1-NM5 classification (`classifier_failed`) quarantines the entire beatmap out of `recommender.db` while keeping its raw `.osu` bytes in `osu_shard_*.db` for later inspection or `--requeue`.

| `quarantine_reason` | Trigger |
|---|---|
| `non_standard_mode` | `.osu` file declares `Mode != 0` despite API metadata |
| `empty_or_zero_objects` | `object_count == 0` or no valid hit objects |
| `suspicious_beatmap` | `rosu-pp-py` `bm.is_suspicious()` flagged Aspire/2B/malformed map |
| `parse_error` | Parser exception, missing `HP`/`CS`/`OD`, or corrupt shard payload |
| `calc_failed` / `calc_timeout` | Calculator failure or exceeded per-beatmap timeout (`--timeout 30`) |
| `invalid_stats` | `NaN`, `Inf`, negative SR/length, or non-positive BPM |
| `classifier_failed` | `UnclassifiableBeatmap`, feature extraction error, or non-finite NM1-NM5 output |
| `db_insert_error` | SQLite integrity error inside per-beatmap `SAVEPOINT` |

### CLI commands

Run from the repository root (requires `OSU_CLIENT_ID` and `OSU_CLIENT_SECRET` in `.env` for Stage 1). Every long-running subcommand uses hybrid progress tracking: interactive terminals show live `tqdm` bars (with warnings routed cleanly via `tqdm.write`), while rotating structured logs (`10 MiB × 5`) are always written to `catalog/store/logs/ingest_<command>.log` (and emitted to stderr automatically when redirected/non-TTY or when `--no-progress` is passed):

```bash
# Stage 1: Initial resumable crawl of all osu!standard beatmapsets, or monthly 4-pass sync
python -m catalog.ingest.cli sync --mode initial
python -m catalog.ingest.cli sync --mode monthly

# Stage 2: Fetch pending/stale .osu files concurrently across osu.ppy.sh + osu.direct (resumable)
python -m catalog.ingest.cli fetch

# osu.direct only (opt out of osu.ppy.sh/osu primary worker)
python -m catalog.ingest.cli fetch --no-official

# Unattended / background mode (no tqdm bar, periodic INFO heartbeats every 30s to stderr + log file)
python -m catalog.ingest.cli --no-progress --log-heartbeat 30 fetch

# Stage 3: Incrementally compute 20 mods (rosu-pp-py) + NM1-NM5 predictions into a catalog DB
python -m catalog.ingest.cli build --db catalog/recommender_next.db --workers 8

# Re-run only NM1-NM5 classifier predictions from shards after retraining (without redoing rosu-pp-py)
python -m catalog.ingest.cli reclassify --db catalog/recommender.db

# Inspect pipeline progress, shard storage, or quarantined beatmaps (and optionally requeue)
python -m catalog.ingest.cli status
python -m catalog.ingest.cli quarantine --limit 25
python -m catalog.ingest.cli quarantine --reason classifier_failed --requeue
```

---

## Analysis & Evaluation Notebooks

All four Polars notebooks run locally or directly in Google Colab via [catalog/colab_bootstrap.py](../catalog/colab_bootstrap.py) (which skips automatically on local runs and fetches only the required files from Google Drive via HTTP `Range` requests on Colab):

- [catalog/catalog_analysis.ipynb](../catalog/catalog_analysis.ipynb): full-catalog EDA on `recommender.db`.
- [catalog/recommender_evaluation.ipynb](../catalog/recommender_evaluation.ipynb): online click/play telemetry plus offline temporal holdout and component ablations, reading the committed [catalog/recommender_eval_results.json](../catalog/recommender_eval_results.json) (or re-running `RecommenderEvaluator` locally). Sanitize production `app.db` snapshots first with `python -m catalog.censor_app_db`.
- [classifier/dataset_analysis.ipynb](../classifier/dataset_analysis.ipynb) & [classifier/model_evaluation.ipynb](../classifier/model_evaluation.ipynb): tournament pool EDA and 5-fold OOF classifier evaluation computed directly from `.osu` slot folders with `rosu-pp-py`.

---

## Database Schemas

All three SQLite schemas below are maintained as [D2](https://d2lang.com/) `sql-table` diagrams under `docs/diagrams/` (regenerate all SVGs via `./docs/diagrams/render.sh`).

### Recommender immutable catalog schema (`recommender.db`)

Defined in [catalog/db_setup/db_table_creation.py](../catalog/db_setup/db_table_creation.py). Opened strictly read-only by the live backend.

![Recommender catalog schema](./res/schema_catalog.svg)

*(Source: [schema_catalog.d2](diagrams/schema_catalog.d2))*

### Recommender mutable runtime schema (`app.db`)

Defined in [SqliteStore.java](../backend/src/main/java/com/recommendosu/backend/persistence/SqliteStore.java) (WAL mode). Includes runtime sessions/OAuth tokens, player scores & play history, feedback & persistent dismissals (`dismissed_beatmaps`), synced filter presets (`player_presets`, `discord_presets`), and Discord links.

![Recommender app schema](./res/schema_app.svg)

*(Source: [schema_app.d2](diagrams/schema_app.d2))*

### Unified ingestion control plane & `.osu` shards (`ingest_state.db` + `osu_shard_00..15.db`)

Defined in [state_db.py](../catalog/ingest/state_db.py) and [shard_store.py](../catalog/ingest/shard_store.py).

![Ingest state and shard schema](./res/schema_ingest.svg)

*(Source: [schema_ingest.d2](diagrams/schema_ingest.d2))*
