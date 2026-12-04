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
  -Dloader.main=com.recommendosu.backend.core.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

---

### Current Measured Performance (3.10M Variants)

Measured on the development machine (AMD Ryzen 7 5700X, OpenJDK 25.0.4.1, ZGC, Spring Boot 3.5.7, specs in [README](../README.md)) against the full 3,103,360-variant catalog (`155,168` beatmaps, `56,515` search tokens) and benchmark player `10961031` (`2,628` stored scores, `364` NM seeds).

The Python 3.15 + FastAPI reference numbers below come from commit [`95cfdb4`](https://github.com/yoshi0428/recommendosu/commit/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5), the last commit where the Python + FastAPI backend was benchmarked — see [`PERFORMANCE.md` at `95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md) for the full stage-by-stage breakdown and Docker/Python matrix.

#### Startup & Cache

| Metric | Python 3.15 + FastAPI ([`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md)) | Java 25 + Spring Boot 3.5 |
|---|---:|---:|
| **Cached `VariantTable` + `BeatmapSearchIndex` load** | **0.20s** (`0.11s` search + `0.09s` columns) | **0.25s** cold JVM / **0.084s** warm (`0.01s` CSR search) |
| **Sidecar cache size on disk** | 459 MB (`<db>.cache/` `.npy` + `.pkl`) | **258 MB** (`<db>.jcache` native-endian binary) |
| **Full backend boot (with cache)** | **0.68s** (uvicorn + FastAPI) | **1.54s** (`Spring Boot 3.5.7` + Tomcat + 3.10M catalog) |
| **Cold cache build (after swapping `recommender.db`)** | **~14.4s** (`12.7s` SQLite + `1.4s` index + `0.25s` write) | **9.03s** (`8.22s` SQLite + `0.46s` index + `0.11s` scaling + `0.24s` write) |

#### Request Latency

| Stage / Benchmark | Python 3.15 + FastAPI ([`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md), `OPENBLAS_NUM_THREADS=1`) | Java 25 + Spring Boot 3.5 (ZGC) |
|---|---:|---:|
| **Seed content similarity** (`364` seeds × `150,592` maps) | ~262–270 ms | **27.6–32.4 ms** (~9× faster) |
| **Typical `rankVariants`** (default filters, `95,999` results) | ~76 ms | **6.1–9.2 ms** (~9–12× faster) |
| **Worst-case `rankVariants`** (`min_stars=0`, `3,011,840` results) | ~687 ms | **148.7–156.5 ms** (~4.5× faster) |
| **Total typical request** (default filters) | **~420 ms** | **60.5 ms** (~7× faster) |
| **Total worst-case request** (`3.01M` variants) | **~1,000 ms** | **195.1 ms** (~5× faster) |
| **Fuzzy search** (`"freedm"` over `95,999` rows, `126` hits) | ~20 ms | **12.7 ms** |

*(Request times exclude osu! API score refreshes, which are cached for 2 minutes in `ScoreCollector`.)*

---

### Architecture Behind Current Performance

- **Structure-of-Arrays `VariantTable` (`backend/src/main/java/com/recommendosu/backend/core/VariantTable.java`):** All ~3.10M `beatmap_variants` rows, beatmap metadata, and NM1–NM5 classifier predictions are stored as compact primitive Java arrays (`float[]`, `int[]`, `short[]`, `byte[]`, `long[]`) with O(1) lookup dictionaries (`beatmapCodeById`, `nmRowByBeatmapCode`), plus a lazily cached `float[]` matrix of pre-standardized NM similarity features (`standardizedNmFeatures()`, ~6.2 MB for 155k beatmaps). Compact `float`/`int`/`byte` columns cut both RAM and disk cache footprint roughly in half compared to `float64`/`int64` NumPy columns.
- **Mmap parallel sidecar cache (`<db_path>.jcache`, `VariantTableCache.java`):** `VariantTable`, `ContentSimilarity.ReferenceScaling`, and `BeatmapSearchIndex` persist atomically to a single native-endian binary file (~258 MB) fingerprinted by `(CACHE_MAGIC, CACHE_VERSION, db_size, db_mtime_ns, db_inode)`. Startup maps the file with Java 25 `FileChannel.map(..., Arena.ofShared())`, copies independent primitive column batches in parallel via `MemorySegment.copy(...)` while deserializing dictionaries and the CSR search index concurrently, and deterministically unmaps on `Arena.close()`. Rebuilds automatically on catalog replacement (or pre-build offline with `VariantTable.main`). Set `VARIANT_TABLE_CACHE=0` (or `false`) to disable.
- **CSR `BeatmapSearchIndex` (`BeatmapSearchIndex.java`):** Postings live in flat `postingOffsets` + `allPostings` arrays with precomputed 64-bit character masks and an allocation-free prefix Damerau-Levenshtein matcher (`damerauWithin` with a reusable flat scratch buffer), eliminating 56.5k `HashMap` entries, per-word `int[]` allocations, and temporary `substring` objects during cache load (`0.01s`) and fuzzy search (`12.7 ms`).
- **Cached `float32` content similarity & parallel zero-boxing ranking (`ContentSimilarity.java`, `VariantRanking.java`):** `ContentSimilarity` scans only `nmRowByBeatmapCode` (~155k beatmaps instead of 3.10M variants) over cached `float32` standardized features in chunked parallel passes so all seed vectors fit in L1 cache, and uses a parallel per-seed primitive max-heap when `neighbors_k` is bounded. `VariantRanking` parallelizes Pass 1 (candidate filtering, `float32` difficulty scoring, classifier lookup, and composite scoring) across up to 32 chunks, then sorts matched indices with zero-boxing `long[]` packed keys via `Arrays.parallelSort` plus a secondary tie-break pass.
- **Compact lazy row materialization (`VariantTable.VariantRows`):** `rankVariants` stores only `int[] rows` and five `float[]` score arrays (24 bytes/row, −45% `ResultCache` heap vs `double[]`); `Recommendation` DTOs are materialized exclusively for the requested page slice (1,000 rows for the website, 50 for Discord).
- **Split immutable catalog vs. mutable `app.db` (`SqliteStore.java` & `backend/store/*Repository.java`):** `recommender.db` (`DB_PATH`) holds only immutable catalog tables and is opened read-only (`?mode=ro`). Mutable runtime state (`scores`, `played_beatmaps`, `sessions`, `oauth_tokens`, `feedback_events`, `discord_links`) lives in `app.db` (`APP_DB_PATH`, WAL mode) behind focused domain repositories.
- **Java 25 Virtual Threads + ZGC (`application.yml`, `backend/Dockerfile`):** Spring Boot serves HTTP requests on virtual threads (`spring.threads.virtual.enabled=true`) with bounded recommendation concurrency (`RECOMMENDATION_CONCURRENCY = 4`), while ZGC keeps GC pauses sub-millisecond under multi-megabyte ranking allocations (`JAVA_OPTS="--enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx1536m"`).
