# Performance

Two scripts in `beatmap_recommender/benchmarks/` run the recommender offline using scores already stored in the database (no osu! API requests).
Use `--db` for the catalog database, `--app-db` for the separate `app.db` holding `scores` (defaults to `--db`), and `--player-id` for a different player.

```bash
# Per-stage timings of the worst case (no star bounds, every mod: ~3.01M variants)
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py \
  --db beatmap_recommender/recommender.vps.db \
  --app-db beatmap_recommender/app.db

# Typical request (default settings) or cProfile breakdown
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py \
  --db beatmap_recommender/recommender.vps.db \
  --app-db beatmap_recommender/app.db --typical
PYTHONPATH=. python beatmap_recommender/benchmarks/profile_recommender.py \
  --db beatmap_recommender/recommender.vps.db \
  --app-db beatmap_recommender/app.db --cprofile

# Verify that a change leaves every recommendation identical (freezes the clock)
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py save before.pkl
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py save after.pkl
PYTHONPATH=. python beatmap_recommender/benchmarks/snapshot_recommender.py compare before.pkl after.pkl
```

Use `--cprofile` to find hotspots and plain runs for timings (cProfile adds overhead to tight Python loops). Always measure production latency inside Docker through `asyncio.to_thread`, matching how FastAPI executes requests.

---

### Current In-Container Performance

Measured inside the backend container (`python:3.15-slim`, `numpy 2.5.5`, `MALLOC_ARENA_MAX=1`, `OPENBLAS_NUM_THREADS=1`) on the development machine (Ryzen 7 5700X, specs in [README](README.md)) against the full 3.10M-variant catalog (`155,168` beatmaps) and benchmark player `10961031` (`2,628` stored scores, `364` seed maps):

#### Startup & Memory

| Metric | Current |
|---|---|
| Cached `load_variant_table()` + `BeatmapSearchIndex` | **0.20s** (`0.11s` search index + `0.09s` columns) |
| Full container boot (`import main` + table + search index) | **0.68s** |
| Cold cache build (after swapping in a new `recommender.db`) | **~14.4s** (`12.7s` SQLite load + `1.4s` search index + `0.25s` cache write) |
| Startup memory (`VmRSS`) | **170 MB** (`147 MB` anonymous + `23 MB` file-backed) |
| Peak memory after worst-case request (`VmHWM`) | **838 MB** |
| Docker image size (`python:3.15-slim`) | **344 MB** |

#### Request Latency (`asyncio.to_thread`)

| Stage | Typical (212k variants) | Worst Case (3.01M variants) |
|---|---:|---:|
| Seed maps + NM candidate pool (`150,592` maps) | 0.032s | 0.029s |
| Content similarity (`364` seeds × `150,592` maps) | 0.262s | 0.270s |
| Player profiles & preferences | ~0.04s | ~0.04s |
| Candidate filters | 0.022s | 0.027s |
| Classifier predictions | 0.009s | 0.039s |
| Difficulty scores | 0.006s | 0.070s |
| Score variants | 0.016s | 0.050s |
| Sort and truncate | 0.022s | 0.501s |
| **`rank_variants` subtotal** | **0.076s** | **0.687s** |
| **Total `recommend_player_sync`** | **~0.42s** (`0.40s`–`0.44s`) | **~1.00s** (`0.99s`–`1.02s`) |

*(Request times exclude osu! API score refreshes, which are cached for 2 minutes.)*

---

### Architecture Behind Current Performance

- **Columnar `VariantTable` (`beatmap_recommender/core/variant_table.py`):** All ~3.10M `beatmap_variants` rows, beatmap metadata, and NM1–NM5 classifier predictions are stored as compact numpy arrays and integer category codes with O(1) lookup indexes (`beatmap_codes`, `nm_row_by_beatmap_code`). Filtering uses boolean numpy masks rather than SQL `WHERE` clauses.
- **Lazy row materialization (`VariantRows`):** `rank_variants` returns a lightweight view holding ranked row indices and score arrays; response dicts are materialized only for the requested page slice (~2 ms per 1,000 rows).
- **Split immutable catalog vs. mutable `app.db` (`database.py`):** `recommender.db` (`DB_PATH`) holds only immutable catalog tables and is opened read-only (`mode=ro`). Mutable runtime state (`scores`, `played_beatmaps`, `sessions`, `oauth_tokens`, `feedback_events`, `discord_links`) lives in `app.db` (`APP_DB_PATH`). Player lookups fetch `scores` once per request and resolve variant stats/predictions from `VariantTable` in RAM.
- **On-disk mmap'd startup cache (`<db_path>.cache/`):** `VariantTable` and `BeatmapSearchIndex` persist atomically to a sidecar directory (~459 MB) fingerprinted by `(CACHE_VERSION, size, mtime_ns, inode)` and load via `np.load(..., mmap_mode="r")`. Rebuilds automatically on catalog replacement (or pre-build offline with `PYTHONPATH=. python -m beatmap_recommender.core.variant_table --db beatmap_recommender/recommender.db`). Set `VARIANT_TABLE_CACHE=0` to disable.
- **Vectorized math & partial tie-break sort:** Beatmap- and mod-level terms are computed once per distinct beatmap/mod and indexed onto variants; difficulty scoring accumulates weighted squared z-scores in-place in `float32`; `_descending_order` sorts on `final_score` and runs `np.lexsort` only on tied runs.

---

### Docker & Python Configuration

All configurations below were benchmarked inside Docker on the same 3.10M-variant catalog and mmap'd cache (`asyncio.to_thread`, mean of 5 typical / 3 worst-case runs after warmup):

| Configuration | Python | Image | Boot | Startup RSS | Peak HWM | Typical | Worst Case |
|---|---|---:|---:|---:|---:|---:|---:|
| **`python:3.15-slim` + `ARENA=1` + `OPENBLAS=1` (active)** | 3.15.0 | 344 MB | **0.68s** | **170 MB** | **838 MB** | **0.41–0.43s** | **0.99–1.02s** |
| `python:3.14-slim` + `ARENA=1` + `OPENBLAS=1` | 3.14.10 | 341 MB | 0.65s | 168 MB | 853 MB | 0.42s | 1.01–1.02s |
| `python:3.13-slim` + `ARENA=1` + `OPENBLAS=1` | 3.13.16 | 337 MB | 0.61s | 178 MB | 865 MB | 0.43s | 1.03s |
| `python:3.14-slim` + `ARENA=1` + `OPENBLAS=2` | 3.14.10 | 341 MB | 0.65s | 167 MB | 852 MB | 0.43s | 1.00s |
| `python:3.15-slim` + `ARENA=1` (default OpenBLAS) | 3.15.0 | 344 MB | 0.71s | 171 MB | 839 MB | 0.57s | 1.17s |
| `python:3.15-slim` + `ARENA=1` + `PYTHON_JIT=1` | 3.15.0 | 344 MB | 0.67s | 170 MB | 841 MB | 0.59s | 1.21s |
| `python:3.14-slim` + `ARENA=1` (default OpenBLAS) | 3.14.10 | 341 MB | 0.66s | 166 MB | 854 MB | 0.58s | 1.22s |
| `python:3.13-slim` + `ARENA=1` (default OpenBLAS) | 3.13.16 | 337 MB | 0.70s | 178 MB | 864 MB | 0.59s | 1.28s |
| `python:3.13-slim` (default glibc, no `ARENA_MAX`) | 3.13.16 | 337 MB | 0.69s | 178 MB | 955 MB | 0.56s | 1.20s |
| `python:3.13-slim` + `libjemalloc2` + `OPENBLAS=1` | 3.13.16 | 339 MB | 0.64s | 190 MB | 883 MB | 0.46s | 1.13s |
| `python:3.14-slim` + `libjemalloc2` (default OpenBLAS) | 3.14.10 | 342 MB | 0.66s | 177 MB | 870 MB | 0.60s | 1.25s |

Key takeaways reflected in [Dockerfile](Dockerfile):
- **`OPENBLAS_NUM_THREADS=1`** is the biggest win (**~30% faster typical requests**, **~20% faster worst-case**): default multi-threaded OpenBLAS spends ~170 ms waking/synchronizing worker threads on the small batched distance GEMMs in `content_similarity`, and also competes with concurrent `asyncio.to_thread` requests.
- **`MALLOC_ARENA_MAX=1`** keeps peak memory ~35–90 MB lower (`838–853 MB` vs `887–955 MB` with default glibc arenas) and prevents per-thread arena fragmentation across `asyncio.to_thread` workers; `libjemalloc2` was slower and used more RSS.
- **`python:3.15-slim`** slightly edges out `3.14-slim` and `3.13-slim` on both latency and memory while keeping a clean official slim image with prebuilt wheels (`PYTHON_JIT=1` has no benefit since runtime is dominated by compiled numpy/BLAS).
