# Performance

This document is the technical reference for benchmark numbers, memory layouts, binary serialization, search and scoring algorithms, concurrency, frontend virtualization, and offline pipeline throughput across `recommendosu`. For high-level technology and product trade-offs, see [DESIGN.md](DESIGN.md).

`BenchmarkRunner` (`backend/src/main/java/com/recommendosu/backend/BenchmarkRunner.java`, also available via the IntelliJ `BenchmarkRunner` run configuration) runs the recommender offline using scores already stored in `app.db` (no osu! API requests). It prompts interactively for DB paths, catalog scale factor (`1` for the real DB or `N` for synthetic load testing), concurrency, and `.jcache` v6 round-trip testing, reporting load/cache timings, typical/worst-case queries, fuzzy search, concurrent bursts, heap usage, and OS RSS in one go.

```bash
# Build the Spring Boot executable JAR (ZIP layout with PropertiesLauncher)
mvn -B package

# Run the unified interactive benchmark (add taskset -c 0-3 -Xmx6g -XX:ActiveProcessorCount=4 to simulate VPS limits)
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -XX:+UseCompactObjectHeaders -Xms512m -Xmx6g \
  -Dloader.main=com.recommendosu.backend.BenchmarkRunner \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher

# Pre-build the binary sidecar cache (<db>.jcache) offline after swapping recommender.db
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -XX:+UseCompactObjectHeaders -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.catalog.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

---

## Measured Backend Performance

### 1. Current Ranked/Loved Catalog (`3.10M` Variants / `155k` Beatmaps)

Measured on the development machine (AMD Ryzen 7 5700X, Java 25, ZGC + `-XX:+UseCompactObjectHeaders`, `-Xmx2g`, Spring Boot 4.2) against `3,103,360` variants (`155,168` beatmaps, `56,515` search tokens) and player `10961031` (`2,628` stored scores, `364` NM seeds), alongside the legacy Python + FastAPI baseline ([`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md)):

| Metric | Python + FastAPI (legacy) | Java `.jcache` v4 | Java `.jcache` v6 (current) |
|---|---:|---:|---:|
| Sidecar cache size on disk | 459 MB (`.cache/`) | - | 107 MB (`0.13s` save, 4.3× smaller) |
| Warm cache load (`VariantTable` + search) | - | ~0.09s-0.24s | 0.046s-0.05s (`0.01s` CSR search) |
| Cold SQLite load + `.jcache` build | - | ~9s | ~8.8s (`8.17s` SQLite + `0.51s` search + `0.13s` save) |
| Container boot (warm cache) | ~0.68s | - | ~1.54s |
| Typical Ranked request (`92,264` rows) | ~420 ms | - | 62.5 ms (`2.0 MB` cached) |
| Typical ALL request (`95,999` rows) | ~420 ms | ~55-60 ms | 45.1 ms (`2.0 MB` cached, ~9× faster) |
| Worst-case request (`min_stars=0`, `3.01M` variants) | ~1,000 ms | ~195 ms (`72.3 MB` cached) | 162.1 ms (`13.7 MB` cached, ~6× faster) |
| Fuzzy search (`"freedm"` over `95,999` rows, `126` hits) | - | ~13 ms | 5.3 ms |
| 4× Concurrent Typical-ALL burst | - | - | 100.8 ms wall (`7 MB` cached) |

### 2. Simulated Full Unified Catalog (`31.0M` Variants / `1.55M` Beatmaps, 4 vCPU / 8 GB VPS)

Measured against a 10× catalog (`31,033,600` variants, `1,551,680` beatmaps, `576,874` real search tokens from `ingest_state.db`) pinned to 4 vCPUs (`taskset -c 0-3 -XX:ActiveProcessorCount=4`) with ZGC + `-XX:+UseCompactObjectHeaders` at `-Xmx6g`:

| Metric (10× Full Pool, 4 vCPU) | `.jcache` v4 (prev) | `.jcache` v6 (current) |
|---|---:|---:|
| Sidecar `.jcache` size on disk | 1,341 MB | 1,068 MB (-20.4%) |
| `.jcache` save / warm mmap load | 2.30s / 1.33s | 0.59s / 0.25s (3.9× / 5.3× faster) |
| Search index build (`576,874` words) | 8.72s | 6.43s |
| Typical Ranked/Loved query (`127,944` rows) | 148.6 ms | 84.0 ms (-43%) |
| Typical ALL statuses query (`1,012,442` rows) | 364.8 ms (`24.3 MB` cached) | 273.0 ms (`19.6 MB` cached) |
| Fuzzy search (`"freedm"` on All, `2,058` hits) | 73.4 ms | 28.0 ms (2.6× faster) |
| Worst-case ALL `min_stars=0` (`10M` rows) | 2,786.2 ms (`240 MB` cached) | 2,080.7 ms (`55.6 MB` cached) |
| 4× Concurrent Typical-ALL burst | 1,112.5 ms wall (`92 MB` cached) | 963.6 ms wall (`74 MB` cached) |
| Post-benchmark live heap | ~2.9 GB | ~1.7-2.5 GB (ZGC uncollected headroom) |

*(Request times exclude osu! API score refreshes, which are cached for 2 minutes in `ScoreCollector` and run outside the compute semaphore.)*

---

## Backend Hot-Path Engineering

| Area | Key Files | Core Technique |
|---|---|---|
| Catalog layout | `catalog/VariantTable.java`, `IntIntMap.java` | Compact SoA (~25.4 B/variant): uniform-stride `beatmapCodes` elimination, sparse `FlashlightPp`, dictionary `StringColumn`, open-addressed `IntIntMap`, on-demand mod scaling |
| Startup cache | `catalog/VariantTableCache.java`, `CatalogBinaryIO.java` | Native-endian `.jcache` v6: `FileChannel.map` primitive batches + 64 KB streaming `ChannelWriter` + parallel `MemorySegment.copy` reads under `Arena.ofShared()` |
| Request flow | `recommend/RecommenderService.java`, `player/ScoreCollector.java` | Virtual Threads + osu! API refresh outside compute semaphore + `clamp(CPUs/2, 1, 2)` semaphore + cooperative cancellation |
| Similarity | `recommend/ContentSimilarity.java` | Beatmap-first filter pre-masking + L1d-resident `SeedSoA` (`float[10][S]`) + 4,096-beatmap parallel AVX2 chunks + zero-array `SingleVariantScorer` |
| Ranking | `recommend/VariantRanking.java`, `ClassifierInfluence.java` | Beatmap-first slicing + inline `PreparedPreferences` + 8 B/row IEEE-754 bit-packed `long[]` `parallelSort` + parallel scratch-buffered tie-breaking |
| Fuzzy search | `catalog/BeatmapSearchIndex.java` | Flat CSR postings + length-sorted vocabulary (`lenOffsets`) + 64-bit char bitmask pruning + flat UTF-8 `textSlab` + zero-alloc rolling-row Damerau-Levenshtein |
| Caching & paging | `recommend/ResultCache.java`, `VariantTable.VariantRows` | 512 MB global LRU + eager (24 B/row) vs. lazy (4 B/row + `RowScorer`) crossover + 4 B/row cached search positions + lock-free 250-row slicing |
| Storage & JVM | `persistence/SqliteStore.java`, `application.yml`, `backend/Dockerfile` | Read-only `recommender.db` + WAL `app.db` (`WITHOUT ROWID` PKs) + Java 25 Virtual Threads + ZGC + `-XX:+UseCompactObjectHeaders` |

---

### 1. End-to-End Request Hot Path & Concurrency Flow

![Backend recommendation request hot path](./res/request_hot_path.svg)

*(Source: [request_hot_path.d2](diagrams/request_hot_path.d2); regenerate all SVGs via `./docs/diagrams/render.sh`.)*

1. Non-blocking HTTP entry: Spring Boot handles each request on a Java 25 virtual thread (`spring.threads.virtual.enabled=true`).
2. Score refresh outside the compute semaphore (`ScoreCollector`): If the player's stored scores are older than 2 minutes (`SCORE_REFRESH_INTERVAL`), `ScoreCollector` fetches 2 pages of top plays + 2 pages of recent plays concurrently across 4 virtual threads (~0.6s instead of ~4.5s sequentially) while respecting `RateLimiter.SHARED`. Because this runs before acquiring the compute semaphore, network I/O never stalls CPU-bound recommendations for other users.
3. Bounded compute semaphore (`RecommenderService`): Heavy scoring acquires a permit from `Semaphore(RECOMMENDATION_CONCURRENCY)`, defaulting to `clamp(CPUs / 2, 1, 2)`. Bounding active compute runs caps peak parallel-sort scratch allocation (such as `long[]` sort buffers) so burst traffic cannot trigger GC thrashing or OOM on an 8 GB VPS.
4. Cooperative cancellation: Every run registers an `AtomicBoolean` token keyed by `recommendation_id`. Hot loops poll it periodically (`BM_CANCEL_CHECK_MASK` / per chunk) so cancelled or superseded runs exit immediately and release their permit.
5. Lock-free response materialization: Ranked `VariantRows` are stored in `ResultCache`, the first slice (`250` rows for web, `50` for Discord) is materialized into `Recommendation` DTOs outside the cache lock, and serialized with `@JsonInclude(NON_NULL)` and gzip compression.

---

### 2. Per-Variant & Per-Beatmap Memory Budget (`VariantTable`, `IntIntMap`)

At 31.0M variants (1.55M beatmaps), naive object-per-row Java storage (`Recommendation` or `Map` rows) would consume >15 GB of heap. `VariantTable` instead uses a flat primitive Structure-of-Arrays layout split strictly along what varies per mod vs. per beatmap.

#### Per-Variant Columns (`rowCount` rows)

| Column / Technique | Bytes / Row | Why |
|---|---:|---|
| `int[] variantIds` | `4.0 B` | Unsigned 32-bit catalog row ID (handles up to 4.29B rows) |
| `byte[] modCodes` | `1.0 B` | Dictionary index into `modNames` (20 canonical mod combos) |
| `float[] starRating`, `pp`, `ppAim`, `ppSpeed`, `ppAcc` | `20.0 B` | The 5 truly mod-dependent difficulty/PP outputs (5 × 4 B) |
| `FlashlightPp` (sparse FL storage) | `~0.4 B` | Stores `flPpByBmSlot[beatmapCount * flModCount]` only for FL-bearing mods; non-FL mods hit `modSlot[modCode] < 0` and return `modDefault[modCode]` at 0 B/row (vs. `4.0 B/row` dense, saving ~112 MB at 10× scale) |
| `uniformStride` row layout (`beatmapCodes` / `bmRowOffsets`) | `0.0 B` | When every beatmap has the exact same number of contiguous mod rows (e.g., `uniformStride = 20`), `int[] beatmapCodes` (`4 B/row`, 124 MB saved at 10×) and `int[] bmRowOffsets` are dropped completely (`beatmapCode(r) = r / uniformStride`, `bmRowStart(b) = b * uniformStride`). Irregular catalogs fall back transparently to explicit arrays (`uniformStride = 0`). |
| Total per-variant | ~25.4 B | ~788 MB for 31.0M variants (~79 MB for 3.10M) |

#### Per-Beatmap Columns, Dictionaries & On-Demand Mod Scaling (`beatmapCount` beatmaps)

- Fixed primitive columns (`89 B/beatmap` in `.jcache`): `beatmapIdInts` (4 B), `beatmapsetCodes` (4 B), `statusCodes` (1 B), `year` (2 B), `lastUpdatedDate` (4 B packed `YYYYMMDD`), `maxCombo` (4 B), `objectCount` (4 B), 6 base NM stats (`baseHpDrain`, `baseCircleSize`, `baseOd`, `baseAr`, `baseBpm`, `baseLengthSeconds` = 24 B), flat row-major `nmPredictions` (5 × 4 B = 20 B), `hasNmPrediction` (1 B), `hasCompleteNmPrediction` (1 B), `nmRowByBeatmapCode` (4 B), and 4 dictionary code arrays (`titles`, `artists`, `creators`, `versions` = 16 B), totaling ~138 MB at 1.55M beatmaps.
- On-demand exact osu! mod scaling: Mod-adjusted `CS`, `HP`, `AR`, `OD`, `BPM`, and `lengthSeconds` are never duplicated across 20 mod rows. Instead, `VariantTable` precomputes per-mod `modFlags` (`HR`/`EZ`/`DT`/`HT` bitmask) and `modClockRate` (`1.5f`/`0.75f`/`1.0f`) and computes exact osu! mod values inline from the base NM beatmap column (saving `24 B/row`, or ~744 MB at 10× scale).
- Dictionary-encoded strings (`StringColumn`): `titles`, `artists`, `creators`, and `versions` store each unique `String` once in `String[] dict` and index it by `int[] codes` per beatmap, collapsing repeated difficulty names (`"Insane"`, `"Extra"`), mappers, artists, and song titles across multi-difficulty beatmapsets.
- Primitive ID lookup (`IntIntMap`): Numeric beatmap IDs map to `beatmapCode` via a custom open-addressed linear-probing `long[]` table packing `(key << 32) | (value & 0xFFFFFFFFL)` (8 B/slot, `0.75` max load factor, ~10.7-16 B/entry with zero GC references vs. ~80-100 B/entry for `HashMap<String, Integer>`), hashed with Fibonacci mixing (`(k * 0x9E3779B9) ^ (h >>> 16)`).

---

### 3. `.jcache` v6 Binary Layout & Zero-Copy Mmap Pipeline (`VariantTableCache`, `CatalogBinaryIO`)

Cold-loading 31M rows from SQLite takes tens of seconds. `.jcache` v6 persists `VariantTable`, `ReferenceScaling`, and `BeatmapSearchIndex` into a single native-endian sidecar file (`<db_path>.jcache`) that warm-loads in 0.05s (1×) or 0.25s (10×):

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ 64 B Header (native-endian)                                                │
│   magic ("ROSU" = endian check) · version (6) · db_size · mtime_ns · inode │
│   rowCount · beatmapCount · uniformStride · flModCount · metadataBytes     │
├────────────────────────────────────────────────────────────────────────────┤
│ Batch 1 (fixed per-variant)                                                │
│   variantIds · [beatmapCodes if stride==0] · modCodes · starRating         │
├────────────────────────────────────────────────────────────────────────────┤
│ Batch 2 (fixed per-variant + sparse FL)                                    │
│   pp · ppAim · ppSpeed · ppAcc · flPpByBmSlot                              │
├────────────────────────────────────────────────────────────────────────────┤
│ Batch 3 (fixed per-beatmap, 89 B/beatmap)                                  │
│   [bmRowOffsets if stride==0] · IDs/dates/combos · 6 base stats ·          │
│   NM1-NM5 preds · flags · nmRowByBeatmapCode · 4 StringColumn int[] codes  │
├────────────────────────────────────────────────────────────────────────────┤
│ Streamed Metadata & CSR Search Index (variable-length)                     │
│   FL slot/default tables · beatmapsetIdInts · mod/status/string dicts ·    │
│   ReferenceScaling (means/stds) · BeatmapSearchIndex (CSR + textSlab)      │
└────────────────────────────────────────────────────────────────────────────┘
```

- Zero transient buffer spikes on write: `writeFixedBatches(...)` writes Batches 1-3 directly into a `FileChannel.map(READ_WRITE)` segment under `Arena.ofConfined()`. Variable-length dictionaries and `BeatmapSearchIndex` then stream straight to the `FileChannel` through `CatalogBinaryIO.ChannelWriter` using a reusable 64 KB native-order `ByteBuffer` (`MemorySegment.ofBuffer`), eliminating the multi-hundred-megabyte intermediate `byte[]` copies that older versions built on heap. Finally, the finalized 64-byte header (with exact `metadataBytes`) is written at offset 0 and the temp file (`<name>.jcache.tmp.<pid>.<tid>`) is swapped into place via atomic rename (`ATOMIC_MOVE`, `REPLACE_EXISTING`).
- 4-way parallel reads & deterministic unmapping on load: `tryLoad(...)` validates the `(magic, version, dbSize, dbMtimeNs, dbInode)` fingerprint and total file length against the mapped `MemorySegment` under `Arena.ofShared()`. Three `CompletableFuture` tasks copy Batches 1, 2, and 3 in parallel using bulk `MemorySegment.copy(...)` directly into Java primitive arrays while the calling thread simultaneously streams metadata and `BeatmapSearchIndex` via `CatalogBinaryIO.SegmentReader`. Closing `Arena` unmaps the file deterministically (avoiding GC-dependent `MappedByteBuffer` lingering mappings). Disable via `VARIANT_TABLE_CACHE=0` or `false`.

---

### 4. AVX2 Auto-Vectorization & L1d Blocking (`ContentSimilarity`)

Scoring ~400 player seed plays against 1.55M candidate beatmaps requires ~620M 10-dimensional distance evaluations (~6.2B flops). Four techniques keep this to tens of milliseconds:

1. Early beatmap-first pre-masking (`VariantRanking.computeEligibleBeatmapMask`): Before similarity runs, a fast parallel beatmap-first pass evaluates all status, date, combo, mod, and float-range filters to produce a `boolean[beatmapCount]` eligibility mask. `ContentSimilarity` skips every beatmap with zero eligible variants while producing mathematically identical scores because `ReferenceScaling` (`[0.1, 99.9]` winsorized mean/std) is precomputed once globally over the full catalog.
2. Cached `float32` standardized NM features: `VariantTable.standardizedNmFeatures()` computes the 10-feature standardized NM matrix once in `float32` (`40 B/beatmap`, lazily cached) so request-time similarity performs zero division or `ReferenceScaling` lookups.
3. L1d-resident `SeedSoA` + AVX2 SuperWord inner loop: Candidate-major loops against an Array-of-Structures seed array thrash cache and block vectorization. Instead, `buildSeedSoA(...)` transposes the player's weighted seed vectors into 10 contiguous `float[seedCount]` columns (`f0..f9`, ~16 KB for 400 seeds, fitting entirely inside a 32 KB L1d cache). Eligible candidates are split into parallel `CHUNK_SIZE = 4096` beatmap chunks. For each candidate, `computeSeedDistancesVectorized(...)` executes a unit-stride, branchless loop across `s = 0..seedCount-1` writing squared distances into a thread-local `float[seedCount]` scratch array so HotSpot C2's SuperWord vectorizer emits packed AVX2 SIMD instructions, followed by a tight `argMin` scan.
4. Zero-array single-seed path (`SingleVariantScorer`): For `/similar` queries comparing against one specific seed variant (such as a DT variant's mod-adjusted stats), `SingleVariantScorer` pre-multiplies `k_f = weight[f] / std[f]` and holds the 10 seed scalars in plain fields. Matching variants are scored inline during `VariantRanking` with zero similarity array allocation and a 0-byte-array `SeedAttribution.singleSeed(...)`.

---

### 5. Beatmap-First Filtering, Bit-Packed `long[]` Sorting & Zero-Boxing Tie-Breaking (`VariantRanking`)

1. Beatmap-first slicing & hoisted predicates: Rather than iterating over 31M variant rows flat, `scoreBeatmapChunk(...)` iterates over beatmap chunks and slices `[bmRowStart(bm), bmRowEnd(bm))`. Beatmap-level predicates (status mask, packed `YYYYMMDD` date range, `maxCombo`, exclusion/NaN similarity check) and the 5-class NM1-NM5 alignment dot product (`ClassifierInfluence.PreparedPreferences.scoreBeatmap`) execute once per beatmap instead of 20× per beatmap, rejecting ineligible beatmaps before touching any variant columns.
2. 8 B/row IEEE-754 bit-packed `long[]` sort: Matching variants are appended into per-chunk primitive `LongBuffer`s, each entry packing the primary sort key and row index into a single 64-bit `long`:
   - `descendingFloatBits(float v)` transforms IEEE-754 float bits into an order-preserving unsigned 32-bit descending key (bit-flipping negative floats, flipping only the sign bit for non-negative floats, and mapping `NaN` to `0xFFFFFFFF` so `NaN` always sorts last).
   - Packing `((long) descendingFloatBits(key) << 32) | (row & 0xFFFFFFFFL)` turns a multi-million-row sort into a single primitive `Arrays.parallelSort(long[])` call at 8 bytes per matched row, with zero object allocation and deterministic ascending-row tie order for equal keys.
3. Parallel zero-boxing secondary tie-breaking (`resolveSecondaryTies`): When secondary sort keys exist, `computeTieChunkBounds(...)` partitions `[0, outLen)` across parallel worker chunks while nudging chunk boundaries past any active equal-primary-key run so tied runs are never split across threads. Each worker reuses a single `TieScratch` (`int[] rows`, `float[] secValues`, `int[] order`), sorting runs of length `<= 32` (the overwhelming majority) with an in-place zero-allocation insertion sort and falling back to boxed `Arrays.sort` only for rare runs `> 32`.

---

### 6. CSR Fuzzy Search Index (`BeatmapSearchIndex`)

Filtering up to 1.55M beatmaps (576k+ unique metadata tokens) on every search keystroke finishes in 5.3 ms (1×) or 28.0 ms (10×) via four layered filters:

1. Flat CSR postings + length-sorted vocabulary (`lenOffsets`): All unique normalized tokens are sorted by length and stored alongside flat Compressed Sparse Row posting arrays (`postingOffsets` + `allPostings`) instead of `HashMap<String, List<Integer>>`. For any query token of length `qLen` with edit budget `maxDist` (prefix-only for `qLen <= 2`, exact for `qLen == 3`, `1` edit for `4-6`, `2` edits for `>= 7`), `lenOffsets` restricts candidate vocabulary scans strictly to tokens of length `>= max(1, qLen - maxDist)`.
2. 64-bit character bitmask pruning: Every vocabulary token stores a precomputed `long` bitmask (`bits 0..25` = `'a'..'z'`, `26..35` = `'0'..'9'`, `36..63` = 28 hashed buckets for non-ASCII letters). A candidate token whose mask misses more than `maxDist` characters of the query (`Long.bitCount(qMask & ~wMask) > maxDist`) is rejected in a single CPU instruction without touching edit distance.
3. Zero-allocation rolling-row prefix Damerau-Levenshtein: Surviving tokens are scored with reusable 3-row `int[]` rolling buffers (`prevPrev`, `prev`, `curr`) supporting transpositions, prefix matching, and immediate row-minimum early exit as soon as `rowMin > maxDist`.
4. Flat UTF-8 `textSlab` fallback: Normalized concatenated metadata for every beatmap lives in one contiguous `byte[] textSlab` indexed by `int[] textOffsets` (avoiding 1.55M individual `String` headers). When token intersection misses multi-word/punctuation or merged-word queries, raw substring (`len >= 3`) and spaceless (`len >= 5`) fallback scans stream directly over `textSlab`.

---

### 7. Memory-Bounded `ResultCache` & Eager vs. Lazy `VariantRows`

Caching ranked results for interactive pagination and search without blowing up heap relies on adaptive row storage:

- Eager vs. Lazy `VariantRows` crossover (`VariantRanking.materializeTopRows`):
  - Small/typical runs (`outLen * 20 <= scoring.estimatedBytes()`): Stores eager `int[] rows` + 5 `float[]` score arrays (24 B/row, e.g. `2.0 MB` for 96k rows) so page slices do zero recomputation.
  - Large runs (`outLen * 20 > scoring.estimatedBytes()`, such as worst-case `10M` rows): Stores only `int[] rows` (4 B/row) plus the immutable `RowScorer` (`ScoringInputs`, holding similarity array + mod/difficulty/classifier params) and recomputes the 5 scores only for the 250 rows requested by a page slice. On a 10M-row worst-case query, this drops cached memory from 240 MB to 55.6 MB (4.3× reduction).
- 4 B/row cached search hits (`CachedSearch`): Repeated pagination within a fuzzy search query caches only `int[] positions` (0-based indices into `entry.rows`, `4 B/hit`) rather than copying `Recommendation` objects.
- Compact `SeedAttribution`: Uses `null` index array (`0 B`) in single-seed `/similar` mode, or `short[beatmapCount]` (`2 B/beatmap`) in multi-seed mode.
- Global byte-budget LRU (`ResultCache`): An access-order `LinkedHashMap` enforces a 512 MB global heap budget (`DEFAULT_MAX_BYTES`), at most 1 cached run per owner, and a 30-minute sliding idle TTL. `getPage(...)` reads the metadata under the `synchronized` lock and immediately releases the lock before slicing and materializing `Recommendation` DTOs so concurrent users never block each other during serialization.

---

### 8. SQLite & JVM Runtime Tuning

- Split SQLite databases (`SqliteStore.java` & `*Repository.java`): `recommender.db` (`DB_PATH`) contains strictly immutable catalog data and opens read-only (`?mode=ro`), eliminating write locks and allowing safe offline swaps. Mutable state (`scores`, `played_beatmaps`, `played_beatmaps_sync`, `sessions`, `oauth_tokens`, `oauth_states`, `feedback_events`, `dismissed_beatmaps`, `discord_links`, `discord_presets`, `player_presets`) lives in `app.db` (`APP_DB_PATH`) in WAL mode with `WITHOUT ROWID` composite primary keys on lookup tables.
- ZGC (`-XX:+UseZGC`): Keeps GC pauses sub-millisecond even when multi-million-row `long[]` sort buffers and large `VariantRows` entries allocate and churn against a 1.7-2.5 GB live catalog heap.
- Compact Object Headers (`-XX:+UseCompactObjectHeaders`): Shrinks per-object headers from 12-16 bytes to 8 bytes across the millions of dictionary `String` objects, search vocabulary entries, and `Recommendation` DTOs.
- Virtual Threads + bounded compute semaphore (`application.yml`, `RecommenderService`): Virtual threads handle concurrent HTTP, osu! API, and SQLite I/O with negligible per-request stack memory, while the compute semaphore keeps CPU-heavy parallel streams within physical core count (`4 vCPU` VPS) without oversubscribing `ForkJoinPool.commonPool()`.

---

## Frontend Virtualized Scrolling (100k-10M Rows)

A recommendation query can return up to `10,000,000` variants (`RecommendationSettings.MAX_LIMIT`, `~670M-1.22B px` of virtual height), where standard DOM virtualizers lose scroll precision, clamp height, or allocate `O(N)` layout arrays.

| Issue | Cause | Solution |
|---|---|---|
| Judder deep in long lists; bottom unreachable past ~250k-500k rows | Browser GPU `float32` scroll precision drops to `1-2 px` above `8.4M-16.7M px`; heights clamp at `17.9M px` (Firefox) / `33.5M px` (Chrome) | Cap DOM scroll track at `500,000 px` with virtual scroll compression (`virtualScroll.ts`) |
| `O(N)` memory & mobile stalls at `10M` rows (`~1 GB` heap, `183 ms` frames) | Per-row `ResizeObserver` measurement and `O(N)` virtualizer layout arrays + `new Array(totalCount)` sparse arrays rebuild on render/dismiss | Pure O(1) fixed-height virtualizer (`67 px` desktop / `108 px` tablet / `122 px` phone) + LRU-bounded `Map<number, Recommendation>` row store (`MAX_CACHED_PAGES = 36` in `useRecommendationResults.ts`, rendered by `RecommendationBody.tsx`) |
| Tiny ungrabbable native thumb & imprecise scrubbing at `1M-10M` rows | `500k px` native track shrinks thumb to minimum size and gives no row-position feedback | Custom `VirtualScrollbar` rail (`VirtualScrollbar.tsx`) with `44 px` minimum thumb, 0-100% direct scrubbing, and a live `#row / total` pill while dragging |
| Table reflow lag on row boundaries | Mutating a multi-million-pixel spacer `<td>` forces full table layout | Separate sticky header `<table>` + GPU `translate3d` body `<table>` + `overflow-anchor: none` |
| Frame drops on page fetches or upward scrolling | Unstable callbacks break `React.memo`; forward-only prefetch misses upward scroll | Destructure stable `mutate` callbacks and prefetch `150` rows in both directions (`useRecommendationResults.ts`) |

### Measured Playwright Scroll Performance (Chromium, up to `10M` Rows)

Measured with [`frontend/scripts/benchmark-scroll.ts`](../frontend/scripts/benchmark-scroll.ts) (also available via the IntelliJ `Playwright scroll benchmark` run configuration), intercepting `/api/v1/recommend` and `/page` to stress-test the production bundle without modifying the catalog:

| Viewport | Rows | Init | Wheel pacing (p50 / p95 / max) | Scrub 50% / 100% | Dismiss max frame | JS Heap (before -> after dismiss) |
|---|---:|---:|---|---|---:|---:|
| Desktop (`1440×900`) | `100k` | `112 ms` | `16.7 / 16.7 / 16.8 ms` (60 fps) | `#49,996` / `#100,000` | `16.8 ms` | `7.3 -> 8.8 MB` |
| Desktop (`1440×900`) | `1M` | `117 ms` | `16.7 / 16.7 / 16.8 ms` (60 fps) | `#499,996` / `#1,000,000` | `16.8 ms` | `7.3 -> 8.8 MB` |
| Desktop (`1440×900`) | `5M` | `84 ms` | `16.7 / 16.8 / 16.8 ms` (60 fps) | `#2,499,995` / `#5,000,000` | `16.8 ms` | `7.3 -> 8.8 MB` |
| Desktop (`1440×900`) | `10M` | `93 ms` | `16.7 / 16.8 / 16.8 ms` (60 fps) | `#4,999,995` / `#10,000,000` | `16.8 ms` | `7.3 -> 8.8 MB` |
| Mobile (`390×844`) | `1M` | `112 ms` | `16.7 / 16.7 / 16.8 ms` (60 fps) | `#499,998` / `#1,000,000` | `16.7 ms` | `9.8 -> 9.4 MB` |
| Mobile (`390×844`) | `10M` | `89 ms` | `16.7 / 16.7 / 16.8 ms` (60 fps) | `#499,998` / `#1,000,000` | `16.8 ms` | `10.0 -> 9.5 MB` |
| Narrow phone (`320×568`) | `10M` | `95 ms` | `16.7 / 16.7 / 16.8 ms` (60 fps) | `#4,999,999` / `#10,000,000` | `16.8 ms` | `9.7 -> 9.3 MB` |

```bash
# One-time Chromium download (playwright itself is in frontend devDependencies and does not
# download browsers during npm ci)
npx --prefix frontend playwright install chromium

# Build and run the Playwright scroll benchmark (auto-uses http://localhost:8080 if running,
# or falls back to serving frontend/dist via vite preview)
npm --prefix frontend run build
npm --prefix frontend run bench:scroll

# Custom row counts or layout screenshots:
COUNTS=1000000,10000000 SCREENSHOT_DIR=/tmp/shots npm --prefix frontend run bench:scroll
```

---

## Offline Pipeline Performance (`catalog/ingest/`)

Every stage of the offline multi-status ingestion pipeline was benchmarked against live endpoints and real `.osu` payloads before finalizing its layout (see [OFFLINE_PIPELINES.md](OFFLINE_PIPELINES.md) for CLI commands and schemas):

| Stage / Subsystem | Configuration | Measured Throughput / Footprint | Baseline Replaced |
|---|---|---|---|
| `.osu` shard storage (`shard_store.py`) | 16 SQLite shards (`beatmap_id % 16`), `ROWID`, `page_size=4096`, `zstd` level 6 | 8.16 KiB/file on disk (`10.5%` SQLite overhead on 10k maps @ `27.66 KiB` raw mean, ~21 GB at 2.5M maps); >10k verified random reads/s, >27k sequential scans/s | `16384`/`32768` pages & `WITHOUT ROWID` (40-60% larger); ~6.5 TB no-video `.osz` packs |
| Direct `.osu` fetching (`fetcher.py`) | 2× `osu.ppy.sh` @ `0.52s` + 1× `osu.direct` @ `5.5s` (persistent HTTPS keep-alive + gzip) | ~2.1 diffs/s sustained; ~10-25 KB/diff (~15-20 GB total for 1.38M diffs) | Mirror `.osz` pulls (~6.5 TB, strict hourly caps) |
| Monthly catalog sync (`api_sync.py`) | 4-pass batched sync (delta cursor + 50-ID volatile batches + ranked/loved + 1/12th graveyard sweep) | ~1-2 hours/month | ~29 days/month polling 2.5M IDs individually |
| 20-mod PP calculation (`incremental_builder.py`) | Python 3.14 + `rosu-pp-py` (`lazer=True`) in-memory `TimedDifficultyPool` | ~173.8 maps/s single-threaded (~2-3 min for 155k maps; ~35 min for 2.5M maps on 8 cores); `0/5020` Ranked max-combo mismatches | `osu-tools-py` (`.NET 8`): ~7.5 hours for 155k maps |
| Status/date-only updates (`incremental_builder.py`) | `compute_state = 'status_dirty'` direct SQL `UPDATE` | Milliseconds (zero difficulty/classifier recomputation) | Full beatmap recalculation |
