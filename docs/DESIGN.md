# System Design & Trade-Offs

This document explains the major architectural, technology, and data-modeling choices across the repository, and why each alternative was rejected. For benchmarks, memory layouts, `.jcache` v6 internals, and hot-path optimization details, see [PERFORMANCE.md](PERFORMANCE.md). For scoring equations and offline/online evaluation methodology, see [SCORING_MATH.md](SCORING_MATH.md) and [EVALUATION.md](EVALUATION.md). For pipeline schemas and CLI workflows, see [OFFLINE_PIPELINES.md](OFFLINE_PIPELINES.md).

---

## Live Backend & Discord Bot: Java 25 + Spring Boot 4

FastAPI worked well for early prototyping alongside the Python classifier and catalog scripts, but once the recommender matured, further optimization became a fight against Python's runtime rather than algorithm work. Moving the live backend and Discord bot to Java 25 + Spring Boot 4 paid off in latency, memory footprint, concurrency, and maintainability.

### Why Java 25 over Python + FastAPI

In Python, vectorized NumPy expressions allocate temporary arrays across the Python/C boundary, sorting stays single-threaded, and multi-threaded OpenBLAS actually degraded latency on small similarity matrices (requiring `OPENBLAS_NUM_THREADS=1` and `MALLOC_ARENA_MAX=1` to curb GIL and glibc arena contention). In Java 25, fused primitive loops JIT-compile to native code with zero intermediate allocations, HTTP traffic runs on Virtual Threads, hot loops parallelize cleanly, and ZGC + compact object headers keep pauses sub-millisecond (6-9× faster requests and 4.3× smaller catalog cache on disk; see [PERFORMANCE.md](PERFORMANCE.md)).

### Shared compile-time contracts & feature-based layout

Using a Maven multi-module build (`shared/`, `backend/`, `bot/`), the Spring Boot API and JDA 6 Discord bot compile against the exact same DTO records, `Mods`, and `ScoringDefaults`, eliminating payload drift between services. Inside `backend/`, packages are grouped by domain feature (`catalog/`, `recommend/`, `player/`, `auth/`, `feedback/`, `preset/`, `bot/`, `system/`, `osu/`) with thin infrastructure (`config/`, `persistence/`, `web/`) at the edges, while `frontend/` and `bot/` act purely as views.

### Read-only catalog vs. mutable runtime state

Splitting SQLite into two databases keeps deployments safe and simple:

- `recommender.db` holds immutable catalog data and opens strictly read-only (`?mode=ro`). Rebuilding and swapping the catalog offline never risks player data.
- `app.db` holds mutable runtime state (scores, play history, OAuth sessions/tokens, feedback events, dismissals, presets, Discord links) in WAL mode.

### Why Python stays offline & JVM trade-offs

The NM1-NM5 classifier (`classifier/`, XGBoost + PyTorch/NumPy) and catalog ingestion (`catalog/`, Python 3.14 + `rosu-pp-py`) stay in Python where the ML and osu! libraries live, and none of it runs on the production VPS. The JVM trade-offs are a slightly slower cold container start and a larger reserved heap ceiling (`-Xmx5g` for the full unified catalog, or `-Xmx1536m` for Ranked/Loved only), both minor on a long-running 8 GB VPS.

---

## Frontend: React, Strict TypeScript, Bootstrap 5, and TanStack

The web UI stays intentionally minimal so frontend maintenance never slows down recommender or classifier work:

- Strict TypeScript (`strict: true`): Once the frontend grew past ~4,800 lines with nested filter/preset schemas, sparse paginated results, optimistic dismiss/undo mutations, and an audio preview state machine, JSDoc comments were verbose without compiler guarantees. TypeScript gives the web client the same contract safety `shared/` provides on the JVM.
- Single-source filter schema (`utils/filters.ts`): Defaults, clamping/sanitization, URL encoding/parsing, equality checks, preset serialization, and active-filter summaries all derive from one declarative schema so adding a filter cannot drift across code paths.
- React + Bootstrap 5: Standard accessible primitives (modals, grids, forms, built-in dark theme with a small `theme.css` contrast override) with minimal custom CSS.
- Focused TanStack tools + custom O(1) virtualizer: `@tanstack/react-query` handles auth, changelog, and bidirectional 250-row paging without manual `useEffect`/`AbortController` wiring. `@tanstack/markdown` renders static pages (`about`, `privacy`, `terms`) through `ContentPage` as well as dynamic Markdown changelog entries from `catalog/changelog.md` (with collapsible `### Technical notes` on the web and concise `<!-- discord ... -->` summaries or auto-shortened text on Discord). A purpose-built O(1) fixed-height virtualizer + custom scrollbar handles up to 10M rows where off-the-shelf DOM virtualizers hit browser height and precision limits (see [PERFORMANCE.md](PERFORMANCE.md#frontend-virtualized-scrolling-100k-10m-rows)).

---

## Offline Catalog Ingestion (`catalog/ingest/`)

Scaling from ~155k Ranked/Loved maps to every osu!standard `graveyard`, `wip`, `pending`, and `qualified` map (~1M beatmapsets, ~2-2.5M diffs) broke the original `<Status>/<Year>/` folder scripts. Each stage was designed around real osu! API, mirror, and filesystem constraints.

### Unified SQLite control plane (`ingest_state.db`) & date semantics

Unranked beatmaps change status continuously (`wip -> pending -> qualified -> ranked`, `pending -> graveyard`, or deletion), so encoding status or year in folder paths is unmaintainable. Tracking every beatmap's authoritative `status`, `year`, `api_md5`, `stored_md5`, `computed_md5`, and quarantine state in `ingest_state.db` unifies all 6 statuses under one state machine, and immediately caught stale local MD5s, year mismatches, and deleted maps during migration from legacy packs.

Dates and years always derive from `beatmapset.last_updated` (never `beatmap.last_updated`, which reflects server-side DB migrations such as `2014` timestamps on `2007` graveyard sets). Storing packed `YYYYMMDD` in `beatmaps.last_updated_date` keeps date semantics consistent across all statuses without bloating `beatmap_variants`.

### Why `nsfw=true` is enabled by default

By default, osu! API v2 `GET /api/v2/beatmapsets/search` hides NSFW-flagged beatmapsets for client-credentials tokens. Test crawls without `nsfw=true` silently dropped ~16k beatmapsets (~29k diffs), including well-known ranked, loved, and unranked maps that appear in players' top plays and tournament pools. Enabling `nsfw=true` preserves parity with osu!'s full catalog rather than creating unexplained blind spots, and explicit/NSFW inclusion is disclosed in both the website and Discord bot Terms of Service.

### 16 compressed SQLite shards over `.osz` archives or loose files

Keeping ~1M `.osz` archives requires ~6.5 TB even without video, while millions of loose `.osu` files bog down filesystem scans and backups. Storing raw `.osu` bytes compressed with plain RFC 8878 `zstd` (level 6) across 16 `ROWID` SQLite shards (`beatmap_id % 16`, 4 KiB pages) cuts the full 2.5M-map footprint to ~21 GB while keeping exact raw bytes so MD5 verification always matches osu! API v2. Plain `zstd` level 6 was chosen over a trained dictionary because dictionary training saved negligible space while slowing compression and adding dictionary-versioning complexity (benchmarks in [PERFORMANCE.md](PERFORMANCE.md#offline-pipeline-performance-catalogingest)).

### Direct 2-host `.osu` streaming & 4-pass monthly sync

Pulling ~1M no-video `.osz` archives would overwhelm volunteer mirrors, and live probes showed tight hourly `.osz` budgets on `osu.direct` and unpredictable `4xx`/`429`/`5xx` limits across third-party mirrors (`catboy.best`, `beatconnect.io`, `nerinyan.moe`, `sayobot.cn`). Fetching raw `.osu` files directly over persistent keep-alive connections across `osu.ppy.sh` and `osu.direct` cuts total transfer volume by >300×, verifies every file's MD5 against osu! API v2, and fails over cleanly between hosts on `404`/empty DMCA/`4xx`/`5xx` responses (with `--no-official` and `--official-daily-cap` controls).

For ongoing updates, polling 2.5M beatmaps individually would take ~29 days/month. Stage 1's 4-pass sync combines Elasticsearch `updated_desc` deltas (`50 sets/req`), batched 50-ID checks for volatile statuses (`qualified`, `pending`, `wip`), recent `ranked`/`loved` sweeps, and a rolling 1/12th monthly graveyard liveness check, keeping monthly maintenance to ~1-2 hours.

### `rosu-pp-py`, fast `status_dirty` updates, quarantine & hybrid progress

- `rosu-pp-py` (`lazer=True`) over `osu-tools-py`: Drops the `.NET 8` runtime dependency, parses `.osu` bytes directly in memory, flags malformed Aspire/2B maps via `bm.is_suspicious()`, matches 2026 rework max-combo parity (`0/5020` mismatches on Ranked canary checks), and cuts 20-mod calculation time by >150×.
- Fast `status_dirty` path: Status or date changes without an MD5 edit update `beatmaps` in milliseconds via SQL without redoing difficulty or classifier computation.
- Full-beatmap quarantine: Any parse, timeout (`TimedDifficultyPool`), `is_suspicious()`, invalid-stat, DB, or NM1-NM5 classifier error excludes the entire beatmap from `recommender.db` with a structured `quarantine_reason`/`quarantine_detail` while keeping its raw `.osu` bytes in the shard for inspection or `--requeue`.
- Hybrid progress tracking (`progress.py`): Interactive terminals get a live `tqdm` bar (routing warnings via `tqdm.write`), while rotating structured logs (`10 MiB × 5`) always record heartbeats, backoffs, and quarantines for unattended runs.
