# Performance

Two scripts in `/beatmap_recommender/benchmarks/` run the recommender offline.
They use the scores that the database already has for a player. They do not send osu! API requests.
By default, both scripts open `beatmap_recommender/recommender.local.db` read-only.
Use `--db` for the catalog database, `--app-db` for a separate app database holding `scores` (defaults to `--db`), and `--player-id` for a different player.

```bash
# per-stage timings of the worst case (no star bounds, every mod combination: ~3 million variants)
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py

# against split local databases (catalog + app.db)
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py \
  --db beatmap_recommender/recommender.local.db \
  --app-db beatmap_recommender/app.local.db

# the same request under cProfile, or a typical request (the default settings) instead
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py --cprofile
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py --typical

# check that a change leaves every recommendation the same
git stash
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py save before.pkl
git stash pop
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py save after.pkl
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py compare before.pkl after.pkl
```

cProfile makes code with millions of small calls slower.
Use cProfile to find where the time goes. Use the plain timings to measure the time.

The snapshot script freezes the clock.
This is necessary because the weight of a score decreases with its age.
Without this, two runs some minutes apart give slightly different scores.

---

### Where the time goes

The table shows the worst-case request (~3.01 million variants, all mods, no star bounds) on my PC (specifications in the [README](README.md)).
The measurement is the time of `recommend_player_sync` on Python 3.13:

- *Original*: before optimization.
- *Numpy scoring*: vectorized scoring over Python row dicts.
- *Columns*: in-memory columnar `VariantTable` (`core_modules/variant_table.py`).
- *Cached data*: static NM candidates and classifier predictions preloaded at startup.
- *Current*: split immutable catalog / `app.db`, in-memory player variant lookups, and mmap'd sidecar cache.

| Stage | Original | Numpy scoring | Columns | Cached data | Current |
|---|---|---|---|---|---|
| Content similarity (outside `rank_variants`) | | | ~0.9s | 0.27s | ~0.40–0.50s |
| Load and filter candidates | 8.5s | 8.5s | 0.05s | 0.05s | 0.024s |
| Classifier predictions | 0.5s | 0.5s | 0.3s | 0.02s | 0.015s |
| Difficulty scores | 1.7s | 1.7s | 0.24s | 0.24–0.5s | 0.075s |
| Score variants | 7.5s | 0.9s | 0.3s | 0.06s | 0.05s |
| Sort and truncate | 14.0s | 8.5s | 1.1s | 0.58s | 0.50s |
| **Total** | **~37s** | **~21.5s** | **~2.8s** | **~1.5s** | **~1.19s** |

*(Content similarity grew slightly alongside the beatmap pool and player score history; `rank_variants` itself takes ~0.67s worst-case and ~0.08s typical.)*

A typical request (default settings, ~212,000 variants for the benchmark player) runs in **~0.55–0.63s** in the container (down from ~3.2s originally).

### Architecture and optimizations

- **Vectorized scoring:** Scoring runs on numpy arrays. Beatmap-level and mod-level values (content similarity, classifier score, mod preference) are computed once per distinct beatmap or mod combination and indexed onto variants.
- **Columnar `VariantTable` (`core_modules/variant_table.py`):**
  - All ~3.1M `beatmap_variants` rows, beatmap metadata, and NM1–NM5 predictions are stored as compact numpy columns and category codes rather than Python dicts.
  - Candidate filters are boolean numpy masks instead of SQL `WHERE` clauses. `tests/test_variant_ranking.py` verifies parity with SQLite semantics.
  - `VariantTable` also keeps O(1) lookup indexes (`beatmap_codes`, `nm_row_by_beatmap_code`) so candidate filtering and player profile lookups avoid rebuilding dictionaries or running chunked SQL queries.
- **Lazy row materialization (`VariantRows`):**
  - `rank_variants` returns a `VariantRows` view holding ranked row indices and score arrays.
  - Dicts are built only for the requested page slice (~2 ms per 1,000 rows). A cached worst-case result takes ~0.12 GB instead of ~6 GB for 3 million dicts.
- **Split immutable catalog vs. mutable `app.db` (`database.py`):**
  - `recommender.db` (`DB_PATH`) contains only the immutable beatmap catalog (`beatmaps`, `beatmap_variants`, `variant_predictions`) and is opened strictly read-only (`mode=ro`) by the live backend.
  - All mutable runtime state (`sessions`, `oauth_tokens`, `oauth_states`, `feedback_events`, `scores`, `played_beatmaps`, `played_beatmaps_sync`) lives in a single small WAL-mode database (`APP_DB_PATH`, default `beatmap_recommender/app.db`).
  - Player seed maps, played variants, and category preferences query `scores` from `app.db` and resolve beatmap/variant stats and predictions directly from `VariantTable` in memory, eliminating cross-table SQLite JOINs and chunked `IN (...)` queries.
  - Swapping in a recomputed `recommender.db` no longer touches or overwrites user scores or play history.
- **On-disk columnar startup cache (`<db_path>.cache/`):**
  - Reading 3.1M rows from SQLite into numpy columns and building `BeatmapSearchIndex` took **~14s locally** and **30–40s on the VPS**, causing noticeable downtime on every code deploy even when `recommender.db` had not changed.
  - Because `recommender.db` is immutable at runtime, `VariantTable` and `BeatmapSearchIndex` are persisted atomically to a sidecar directory (`<db_path>.cache/`, ~459 MB) fingerprinted by `(CACHE_VERSION, size, mtime_ns, inode)`.
  - Numeric/code columns and CSR search postings are loaded with `np.load(..., mmap_mode="r")`.
  - **Cached startup (`load_variant_table` + `BeatmapSearchIndex`) takes ~0.21s** (full container boot including `import main`: **~0.85s**), and startup `VmRSS` dropped from **~610 MB** to **~173 MB** (151 MB anonymous + 23 MB file-backed).
  - On a cache miss (first boot after swapping in a new `recommender.db`), the server rebuilds the cache automatically and calls `malloc_trim(0)` to release temporary Python objects. You can also pre-build the cache offline before restarting:
    ```bash
    PYTHONPATH=. python -m beatmap_recommender.content_similarity.core_modules.variant_table \
      --db beatmap_recommender/recommender.db
    ```
  - Set `VARIANT_TABLE_CACHE=0` to disable disk caching.
- **Partial tie-break sorting:** `_descending_order` sorts on `final_score` alone and runs `np.lexsort` only on tied runs, rather than running a full multi-key `np.lexsort` over millions of rows.
- **Content similarity:** Takes a single square root per candidate from the minimum squared distance, rather than per seed × candidate pair.

---

### Python version and Docker image

The backend uses the official **`python:3.13-slim`** image (357 MB, matching `bot/Dockerfile`).

Earlier benchmarks compared official and `uv` (`python-build-standalone`) builds of Python 3.13 and 3.15 (with and without `PYTHON_JIT=1`), all on numpy 2.5.4:

| | 3.13 official | 3.13 uv | 3.15 official | 3.15 uv | 3.15 uv, JIT on |
|---|---|---|---|---|---|
| Worst case, each result freed | 3.07s | 3.11s | 3.09s | 2.93s | 2.97s |
| Worst case, earlier results kept alive | 3.12s | 2.91s | 3.10s | 2.99s | 3.21s |
| Typical request (default settings) | 1.35s | 1.27s | 1.34s | 1.29s | 1.26s |
| Building the variant table from SQLite | 13.0s | 13.0s | 13.0s | 13.4s | 11.3s |

*(Measured before the cached-data and disk-cache rounds, so request times are higher than current numbers.)*

- Request latency is unaffected by Python version or JIT because the remaining work runs in compiled numpy/BLAS code.
- The 3.15 JIT only shaved ~13% off the one-time SQLite table build at startup. With the on-disk columnar cache reducing startup to ~0.21s, the custom `debian:trixie-slim` + `uv` + Python 3.15 JIT Dockerfile was no longer worth maintaining.

---

### Memory allocator (`MALLOC_ARENA_MAX=1`)

The server runs each recommendation in an `asyncio.to_thread` worker thread, whereas the benchmark scripts run on the main thread.
Without tuning, glibc gives each worker thread its own malloc arena, which returns the recommender's large numpy temporaries (e.g. 64 MB seed × candidate distance batches) to the OS after each use. Every request then page-faults that memory back in, making production 2–3× slower than the benchmarks.

`Dockerfile` sets `MALLOC_ARENA_MAX=1` so all threads share the main arena. Earlier in-container measurements through `asyncio.to_thread`:

| | Default | `MALLOC_ARENA_MAX=1` |
|---|---|---|
| Content similarity | 1.4–2.1s | 0.23s |
| Typical request | ~1.17s | ~0.48s |
| Worst case | ~2.5s | ~1.33s |

Current in-container measurements on `python:3.13-slim` with `MALLOC_ARENA_MAX=1`, split DBs (`recommender.local.db` + `app.local.db`), and the mmap'd cache (`asyncio.to_thread`):

| Metric | Result |
|---|---|
| `load_variant_table()` + search index | **0.21s** |
| Full app boot (`import main` + table + search index) | **0.85s** |
| Startup memory (`VmRSS`) | **173 MB** (151 MB anon + 23 MB file-backed) |
| Typical request (212k variants, mean of 5) | **0.63s** (`0.58s`–`0.70s`) |
| Worst-case request (3.01M variants, mean of 3) | **1.38s** (`1.37s`–`1.40s`) |

Sharing one arena lock is not a bottleneck here because `RECOMMENDATION_CONCURRENCY` caps concurrent requests and threads spend almost all of their time inside numpy rather than `malloc`.

On the host (outside Docker), the multi-arena slowdown is smaller. Always measure server latency inside the container.
