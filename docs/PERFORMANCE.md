# Performance

`BenchmarkRunner` (`backend/src/main/java/com/recommendosu/backend/BenchmarkRunner.java`) runs the recommender offline using scores already stored in `app.db` (no osu! API requests).
It measures cold SQLite load, search index build, reference scaling, binary `.jcache` save, warm mmap `.jcache` load, typical and worst-case queries, and fuzzy search against the full 3.10M-variant catalog.

```bash
# Build the Spring Boot executable JAR (ZIP layout with PropertiesLauncher)
mvn -B package

# Run the offline 3.10M-variant benchmark against recommender.db + app.db
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.BenchmarkRunner \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  catalog/recommender.db \
  catalog/app.db

# Pre-build the binary sidecar cache (<db>.jcache) offline after swapping recommender.db
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.catalog.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

---

### Current Measured Performance (3.10M Variants)

Measured on the development machine (AMD Ryzen 7 5700X, OpenJDK 25, ZGC, Spring Boot 4.2.0, specs in [README](../README.md)) against the full 3,103,360-variant catalog (`155,168` beatmaps, `56,515` search tokens) and benchmark player `10961031` (`2,628` stored scores, `364` NM seeds).

The Python 3.15 + FastAPI reference numbers below come from commit [`95cfdb4`](https://github.com/yoshi0428/recommendosu/commit/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5), the last commit where the Python + FastAPI backend was benchmarked. See [`PERFORMANCE.md` at `95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md) for the full stage-by-stage breakdown and Docker/Python matrix.

#### Startup & Cache

| Metric | Python 3.15 + FastAPI ([`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md)) | Java 25 + Spring Boot 4.2 |
|---|---:|---:|
| **Cached `VariantTable` + `BeatmapSearchIndex` load** | **0.20s** (`0.11s` search + `0.09s` columns) | **0.24s** cold JVM / **0.093s** warm (`0.01s` CSR search) |
| **Sidecar cache size on disk** | 459 MB (`<db>.cache/` `.npy` + `.pkl`) | **258 MB** (`<db>.jcache` native-endian binary) |
| **Full backend boot (with cache)** | **0.68s** (uvicorn + FastAPI) | **~1.5s** (`Spring Boot 4.2` + Tomcat 11 + 3.10M catalog) |
| **Cold cache build (after swapping `recommender.db`)** | **~14.4s** (`12.7s` SQLite + `1.4s` index + `0.25s` write) | **9.05s** (`8.25s` SQLite + `0.45s` index + `0.11s` scaling + `0.24s` write) |

#### Request Latency

| Stage / Benchmark | Python 3.15 + FastAPI ([`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md), `OPENBLAS_NUM_THREADS=1`) | Java 25 + Spring Boot 4.2 (ZGC) |
|---|---:|---:|
| **Seed content similarity** (`364` seeds × `150,592` maps) | ~262–270 ms | **29.8–32.0 ms** (~8.5× faster) |
| **Typical `rankVariants`** (default filters, `95,999` results) | ~76 ms | **5.9–10.3 ms** (~8–13× faster) |
| **Worst-case `rankVariants`** (`min_stars=0`, `3,011,840` results) | ~687 ms | **146.8–150.8 ms** (~4.6× faster) |
| **Total typical request** (default filters) | **~420 ms** | **56.7 ms** (~7.4× faster) |
| **Total worst-case request** (`3.01M` variants) | **~1,000 ms** | **198.4 ms** (~5× faster) |
| **Fuzzy search** (`"freedm"` over `95,999` rows, `126` hits) | ~20 ms | **13.1 ms** |

*(Request times exclude osu! API score refreshes, which are cached for 2 minutes in `ScoreCollector`.)*

---

### Backend Architecture Behind Current Performance

| Area | Key Files | Technique | Impact |
|---|---|---|---|
| **Catalog layout** | `catalog/VariantTable.java` | Structure-of-Arrays (`float[]`, `int[]`, `short[]`, `byte[]`) + cached `float32` NM feature matrix (~6.2 MB) | ~50% smaller RAM & disk footprint vs `float64`/`int64` |
| **Startup cache** | `catalog/VariantTableCache.java` | Native-endian mmap binary cache (`<db>.jcache`, 258 MB) with parallel `MemorySegment.copy` | `0.093s` warm load vs `9.05s` SQLite cold build |
| **Fuzzy search** | `catalog/BeatmapSearchIndex.java` | Flat CSR postings + 64-bit char masks + scratch-buffer prefix Damerau-Levenshtein | `0.01s` cache load, `13.1 ms` fuzzy search |
| **Scoring & ranking** | `recommend/ContentSimilarity.java`, `VariantRanking.java` | Chunked L1-friendly `float32` similarity over 155k beatmaps + parallel zero-boxing `long[]` sort | `56.7 ms` typical / `198.4 ms` worst-case (3.01M rows) |
| **Caching & paging** | `recommend/ResultCache.java`, `RecommendController.java` | 24-byte/row `VariantRows` (`int[]` + 5× `float[]`), lock-free slice materialization, `@JsonInclude(NON_NULL)`, gzip | −45% cache heap; fast 250-row web / 50-row bot pages |
| **Storage & runtime** | `persistence/SqliteStore.java`, `application.yml`, `backend/Dockerfile` | Read-only `recommender.db` + WAL `app.db`; Java 25 Virtual Threads + ZGC | Sub-ms GC pauses, non-blocking HTTP concurrency |

#### 1. Catalog Layout & Mmap Sidecar Cache

- **Structure-of-Arrays (`VariantTable.java`):** All ~3.10M `beatmap_variants`, beatmap metadata, and NM1–NM5 classifier predictions live in primitive Java arrays (`float[]`, `int[]`, `short[]`, `byte[]`, `long[]`) with O(1) lookup dictionaries (`beatmapCodeById`, `nmRowByBeatmapCode`) and a lazily cached `float[]` matrix of pre-standardized NM features (`standardizedNmFeatures()`, ~6.2 MB for 155k beatmaps).
- **Binary mmap cache (`VariantTableCache.java`):** `VariantTable`, `ReferenceScaling`, and `BeatmapSearchIndex` persist atomically to `<db_path>.jcache` (~258 MB), fingerprinted by `(CACHE_MAGIC, CACHE_VERSION, db_size, db_mtime_ns, db_inode)`. Startup maps the file via Java 25 `FileChannel.map(..., Arena.ofShared())`, copies primitive column batches in parallel with `MemorySegment.copy(...)` while deserializing dictionaries and the search index concurrently, and unmaps deterministically on `Arena.close()`. Rebuilds automatically when `recommender.db` changes (or pre-build offline with `VariantTable.main`; disable via `VARIANT_TABLE_CACHE=0` or `false`).

#### 2. Search, Similarity & Zero-Boxing Ranking

- **CSR search index (`BeatmapSearchIndex.java`):** Postings are stored in flat `postingOffsets` + `allPostings` arrays with precomputed 64-bit character masks and an allocation-free prefix Damerau-Levenshtein matcher (`damerauWithin` with a reusable scratch buffer), eliminating 56.5k `HashMap` entries and per-word temporary allocations.
- **L1-friendly similarity & parallel ranking (`ContentSimilarity.java`, `VariantRanking.java`):**
  - `ContentSimilarity` scans only `nmRowByBeatmapCode` (~155k beatmaps instead of 3.10M variants) over cached `float32` standardized features in chunked parallel passes so seed vectors stay L1-resident, using a per-seed primitive max-heap when `neighbors_k` is bounded.
  - `VariantRanking` parallelizes filtering, `float32` difficulty scoring, classifier lookup, and composite scoring across up to 32 chunks, then sorts matched indices with zero-boxing `long[]` packed keys via `Arrays.parallelSort` plus a secondary tie-break pass.

#### 3. Lazy Paging, Split Storage & JVM Runtime

- **Compact result caching & paging (`VariantTable.VariantRows`, `ResultCache.java`):** Ranked runs store only `int[] rows` and five `float[]` score arrays (24 bytes/row, −45% heap vs `double[]`). `Recommendation` DTOs are materialized outside the cache monitor only for the requested slice (`250` rows with bidirectional prefetch for the website, `50` for Discord) and serialized with `@JsonInclude(NON_NULL)` and gzip compression.
- **Split SQLite databases (`persistence/SqliteStore.java` & `*Repository.java`):** `recommender.db` (`DB_PATH`) holds only immutable catalog data and opens read-only (`?mode=ro`). Mutable state (`scores`, `played_beatmaps`, `played_beatmaps_sync`, `sessions`, `oauth_tokens`, `oauth_states`, `feedback_events`, `dismissed_beatmaps`, `discord_links`, `discord_presets`, `player_presets`) lives in `app.db` (`APP_DB_PATH`, WAL mode) with `WITHOUT ROWID` composite primary keys on lookup tables.
- **Virtual Threads + ZGC (`application.yml`, `backend/Dockerfile`):** Spring Boot handles HTTP traffic on Java 25 virtual threads (`spring.threads.virtual.enabled=true`) with bounded recommendation concurrency (`RECOMMENDATION_CONCURRENCY = 4`), while ZGC keeps pauses sub-millisecond under multi-megabyte ranking allocations (`JAVA_OPTS="--enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx1536m"`).

---

### Frontend Virtualized Scrolling (100k–3M+ Rows)

A recommendation query can return hundreds of thousands of variants (up to ~3.10M rows, or `~200M px` of virtual height). Standard virtualizers feel smooth near the top of a list, then degrade sharply once you scroll deep into it.

| Symptom | Root Cause | Fix |
|---|---|---|
| Judder in both directions deep in long lists; bottom unreachable past ~250k–500k rows | Browser GPU `float32` scroll precision drops to `1–2 px` above `8.4M–16.7M px`; heights clamp at `17.9M px` (Firefox) / `33.5M px` (Chrome) | Cap DOM scroll height at `500,000 px` with virtual scroll compression (`virtualScroll.ts`) |
| Stutter / cancelled wheel momentum when scrolling past wrapped titles | `measureElement` copies the full `count`-length `items` array (`5–13 ms`/row) and writes `scrollTop += delta` above the fold | Fixed `67 px` desktop rows with 2-line title clamp; skip `ResizeObserver` on `>= 900 px` |
| Table reflow lag on every row boundary | Mutating a multi-million-pixel spacer `<td>` inside `<tbody>` forces full table layout | Separate sticky header `<table>` + GPU `translate3d` body `<table>` + `overflow-anchor: none` |
| Main-thread stalls during fast scroll; "Top" button stops partway up | Default `useFlushSync: true` blocks scroll handlers; `behavior: "smooth"` is cancelled mid-flight by scroll adjustments | `useFlushSync: false`; instant jump to offset `0` (`scrollShift = 0`) |
| Frame drops on scroll start/stop or every 250-row page fetch; `Loading...` flashes when scrolling up | Passing `isScrolling` or `useMutation()` object into rows breaks `React.memo`; forward-only prefetch misses upward scrolling | Remove `deferCover`, destructure stable `mutate` callbacks, and prefetch `150` rows in both directions |

#### 1. Virtual Scroll Compression (`virtualScroll.ts`, `RecommendationBody.tsx`)

Browser compositors store scroll offsets and `translate3d` transforms as 32-bit floats (24-bit mantissa = `16,777,216`):

- **Near the top (`< 1M px`):** sub-pixel precision (`< 0.06 px`) — smooth.
- **Deep in the list (`8.4M–33.5M px`):** precision drops to `1–2 CSS px` (`2–4` physical pixels on HiDPI screens), causing visible frame-by-frame judder in both scroll directions.
- **Beyond browser limits (`~17.9M px` Firefox, `~33.5M px` Chrome):** element heights and `scrollTop` hard-clamp.

To avoid this, `virtualScroll.ts` caps the DOM track at `MAX_DOM_SCROLL_HEIGHT = 500,000 px` (`0.03 px` precision everywhere) via custom `observeElementOffset` and `scrollToFn` hooks:

- **Wheel, trackpad, touch, and keyboard input** scroll `domScrollTop` 1:1 with native browser inertia. If you scroll continuously toward a track edge (~3,000+ rows), `domScrollTop` and `scrollShift` re-center together in the same frame with a synchronous `transform` update so there is no visual jump.
- **Scrollbar thumb drags and track clicks** map `domScrollTop` proportionally across 0–100% of the full virtual height so every row stays reachable.

#### 2. Fixed Desktop Row Heights (`RecommendationBody.tsx`, `RecommendationRow.css`)

In `@tanstack/virtual-core`, any row where `measureElement` reports `delta !== 0` triggers two expensive paths:

1. `getMeasurements()` copies the entire `count`-element `items` array (`items.slice()`) and recomputes `Float64Array` offsets (~`5–13 ms` per wrapped row at 300k–1M rows, vs `0.003 ms` with uniform rows).
2. For unmeasured rows above the viewport (`itemStart < scrollOffset`), the virtualizer writes `scrollTop += delta`, which immediately cancels native browser smooth wheel/trackpad scrolling.

On desktop (`>= 900 px`), rows use a fixed `67 px` height (`58 px` cover + `8 px` `table-sm` padding + `1 px` border) with a 2-line CSS clamp on titles (`line-height: 1.25` fits two title lines plus the matched-play subtitle inside the `58 px` cover), so `ResizeObserver` is disabled entirely. Compact/mobile viewports (`< 900 px`) keep `measureElement` active because mobile stat lines wrap underneath the title.

#### 3. Composited Table Layout, Batching, and Memoization

- **Split header + `translate3d` body (`RecommendationBody.tsx`, `RecommendationRow.css`):** The sticky `<thead>` lives in its own `<table>` with identical `<colgroup>` widths (`table-layout: fixed`), allowing the ~30-row body `<table>` to move via `transform: translate3d(0, topOffset, 0)` with `contain: layout style` instead of resizing a multi-million-pixel spacer `<td>`. `.recommendation-scroll` sets `overflow-anchor: none` so browser scroll anchoring never fights the virtualizer.
- **Non-blocking updates & Back-to-Top (`RecommendationBody.tsx`):** `useVirtualizer` runs with `useFlushSync: false` so scroll renders batch with paint frames. The **Top** button jumps directly to offset `0` (`scrollShift = 0`) instead of `behavior: "smooth"`, which gets aborted mid-scroll on dynamic or compressed lists.
- **Stable row props & bidirectional prefetch (`useRecommendationResults.ts`):** `MemoizedRecommendationRow` avoids per-scroll props like `rowVirtualizer.isScrolling`, `useMutation()` returns destructured stable `mutate` callbacks, `resolveOriginalPosition` depends only on stable `rows`/`positions` arrays, and `loadRange` prefetches `PAGE_PREFETCH_MARGIN = 150` rows both ahead and behind the viewport (`overscan: 10`).
