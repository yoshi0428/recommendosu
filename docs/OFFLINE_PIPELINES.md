# Offline Python Pipelines

These pipelines run locally on a development machine rather than on the production VPS. You only need them if you want to retrain the NM1-NM5 beatmap classifier or rebuild `catalog/recommender.db` from `.osu` files. The [Google Drive folder](../README.md#data) already includes prebuilt databases.

For a file-by-file map of `classifier/` and `catalog/`, see [READING_ORDER.md](READING_ORDER.md#part-ii-offline-python-pipelines).

---

## Beatmap Classifier

Run commands below from the repository root (paths in the notes are relative to `classifier/`):

- **Data collection:** `dot_osu_extract/osucollector_scraper.py` writes slot ID lists to `dot_osu_extract/expanded_collection/<SLOT>.txt` and caches raw JSON under `dot_osu_extract/outputs/expanded_collection_cache/`. Run `dot_osu_extract/downloader_backoff.py expanded_collection`, place `.osu` files under `data/expanded/` (and curated maps in `data/curated/`), then run `python -m classifier.db_setup.populate`.
- **Database build:** `db_setup/populate.py` deduplicates identical `.osu` files across folders, runs `clean_multicategory_maps.sql` on `curated_collection.db`, and keeps multi-slot maps in `expanded_collection.db` (override with `--keep-curated-multicategory` / `--clean-expanded-multicategory`, or inspect with `view_multicategory_maps.sql`).
- **Training (`python -m classifier.train_classifier`):** Reads `expanded_collection.db` + any NM1–NM5 maps unique to `curated_collection.db` (customizable via `--db`, `--osu-dir`, `--extra-db`, `--no-extra-db`, `--out`, `--mlp-weight`, `--device`). Each of the 5 `GroupKFold` folds (grouped by beatmapset) trains one joint `XGBClassifier` (`multi_strategy="multi_output_tree"`) and one 2-layer MLP (`297→256→128→5`, `LayerNorm + SiLU + EMA`, exported to portable `.npz` weights).

### Classifier pipeline

```mermaid
flowchart TD
    osu[".osu file"] --> of["extract_osu_features()<br/>rhythm snaps, run lengths, slider/SV, angles, windowed peaks"]
    variants["beatmap_variants rows<br/>NM / HD / HR / DT"] --> vf["extract_variant_features()<br/>core NM stats, skill ratios, cross-mod sensitivity"]
    of --> cat["Concatenate → 297 tabular features"]
    vf --> cat
    cat --> xgb["5-fold XGBoost<br/>multi_strategy = multi_output_tree"]
    cat --> mlp["5-fold SmallMLP (pure-NumPy inference)<br/>StandardScaler → 256 → 128 → 5 (LayerNorm + SiLU)"]
    xgb --> blend["50/50 blend & average per-slot probabilities (NM1-NM5)"]
    mlp --> blend
    blend --> norm["Scaled to sum to 1<br/>→ variant_predictions"]
```

Training and inference call the exact same `extract_features()` function with no dataset-wide normalization constants, so there is no training/serving skew. `classifier/tests/test_classifier_features.py` checks that features match identically between the classifier database and the recommender database.

---

## Rebuilding the Recommender Database

The setup scripts read `.osu` files from `catalog/data/<Ranked|Loved>/<year>/*.osu` and infer each map's status and year from those folder names. The backend won't use a newly built database until you copy or rename it to `catalog/recommender.local.db` (local) or `catalog/recommender.db` (production). Since all player data lives in `app.db`, swapping the catalog file never touches user scores or play history, and `<db>.jcache` rebuilds automatically on the next boot.

Run these two steps in order from the repo root:

1. Run `catalog/db_setup/populate.py` to create the catalog tables in `--db`, initialize `--app-db`, and compute star ratings and pp for all 20 mod variants per map with `VersionAwareOsuCalculator` (takes around 7 hours 30 minutes).

   ```bash
   # Check ID resolution first without writing to any database
   python -m catalog.db_setup.populate --resolve-only --seed-db catalog/dummy.db

   # Populate a fresh catalog database and initialize app.db alongside it
   python -m catalog.db_setup.populate --db catalog/fresh.db --app-db catalog/app.db --seed-db catalog/dummy.db

   # Rebuild only the catalog database without touching app.db
   python -m catalog.db_setup.populate --db catalog/fresh.db --no-app-db --seed-db catalog/dummy.db
   ```

   Without `--seed-db`, ID resolution makes ~22,000 osu! API requests at ~1 req/s (~6 extra hours, requiring `OSU_CLIENT_ID` and `OSU_CLIENT_SECRET` in `.env`). Responses are cached in `catalog/db_setup/populate_logs/api_lookup_cache.json`, so an interrupted run picks up where it left off. You can also run `--resolve-only` first and inspect the log before starting the full build.

   ID resolution is needed because `BeatmapID` inside `.osu` files isn't always reliable. Files before v10 don't include it, some guest diffs have `0` or `-1`, and some diffs copy another difficulty's ID. Since `beatmap_id` is the primary key, inserting raw IDs would silently overwrite maps. For any ambiguous file (or files missing `ApproachRate` or `BeatmapSetID`), the script checks three sources in order:
   1. `catalog/db_setup/fixed_beatmap_rows.csv`: Manual overrides for maps the API can't match by checksum.
   2. `--seed-db`: Previously resolved IDs for the same file contents (opened read-only).
   3. The osu! API (`/beatmaps/lookup?checksum=<md5>`), cached in `catalog/db_setup/populate_logs/api_lookup_cache.json`.

   Unresolvable files are skipped. If AR is missing everywhere, it falls back to OD just like osu! does. Every file is inserted inside its own savepoint so one broken `.osu` file never rolls back a batch, and `catalog/db_setup/populate_logs/populate_<timestamp>.csv` logs every resolved, skipped, or failed file.

2. Run `catalog/db_setup/precompute_nm1-5.py` to fill in the NM1–NM5 probabilities (scaled to sum to 1) for every NM variant.
   - Point `DB_PATH` at the top of the file to the database from step 1.
   - It loads the trained model from `classifier/models/classifier/` and reads each map's NM/HD/HR/DT `beatmap_variants` rows.
   - `SELECTION_MODE` controls what gets classified: `"pending"` (unclassified only), `"failed"` (pending plus previous failures), or `"all"` (reclassify everything after retraining).

---

## Database Schemas

The schema diagrams below were generated with [SQLite to ER Diagram](https://sqltoerdiagram.com/sqlite/).

Recommender immutable catalog schema (`recommender.db`):

![Schema](./res/immutable-states.png)

Recommender mutable runtime schema (`app.db`):

![Schema](./res/mutable-states.png)

Classifier database schema:

![Schema](./res/classifier_schema.png)
