# Tech Stack Rationale

This document explains the main tech choices behind the live application: why the backend and Discord bot moved from Python + FastAPI to Java 25 + Spring Boot 4, and why the frontend uses React, TypeScript, Bootstrap, and TanStack.

## Backend: Java + Spring Boot over Python + FastAPI

FastAPI got this project up and running pretty fast, and for a while it made total sense since the classifier and database scripts were already in Python. Eventually though, I hit the point where most of my optimization work in the backend was just fighting Python's runtime instead of actually improving the recommender. I was already familiar with Java and Spring Boot from before. Even though it's been a while since I last worked with Spring Boot, picking Java itself back up was fine since it was the first programming language I learned. Here's why I moved the live backend (and the Discord bot) to Java 25 + Spring Boot 4.

### Hitting the speed ceiling in Python

With the Python + FastAPI backend, I had already squeezed about as much as I reasonably could out of NumPy, BLAS, and `asyncio.to_thread`. On my 5700X, a typical request was down to ~420 ms and the worst case (~3.01M variants) was ~1.0s (see [PERFORMANCE.md](PERFORMANCE.md) and the last Python benchmark at commit [`95cfdb4`](https://github.com/yoshi0428/recommendosu/blob/95cfdb4cce8c9d44b20ea4b41739d1055871e1d5/PERFORMANCE.md)).

What stood out to me is how big the performance gap still was even though FastAPI already dispatches most of its heavy lifting to C and Rust in the background (Pydantic v2 / `pydantic-core` in Rust, NumPy, OpenBLAS, and SQLite in C). Every vectorized NumPy expression still allocates temporary arrays and passes data back and forth across the Python boundary, `np.argsort` and `np.lexsort` stay single-threaded, and the fuzzy search still pays Python loop overhead. Most of the request time went to the content similarity pass (~262–270 ms) and sorting/ranking all candidate variants (~501 ms in the worst case). I even had to pin `OPENBLAS_NUM_THREADS=1` because multi-threaded OpenBLAS spent ~170 ms waking and syncing worker threads on the small similarity matrices, making requests slower instead of faster. To close that gap in Python, I would have had to write my own custom C, Cython, or Rust extensions anyway.

In Java 25, plain fused loops over primitive arrays (`float[]`, `int[]`, `short[]`, `byte[]`) get JIT-compiled into fast native code directly without crossing any language boundary or allocating intermediate buffers per step. Content similarity dropped from ~262–270 ms to ~28–32 ms (~9x faster), typical requests dropped from ~420 ms to ~60 ms (~7x faster), and the 3.01M-variant worst case dropped from ~1.0s to ~195 ms (~5x faster).

### Real multithreading without the GIL

Recommendation requests are CPU-bound, so in FastAPI they had to be pushed off the event loop via `asyncio.to_thread`. Even then, concurrent requests still ran into the GIL and glibc malloc arena contention (I had to set `MALLOC_ARENA_MAX=1` just to keep peak memory from bloating under concurrent worker threads).

On Java 25, Spring Boot handles HTTP traffic on Virtual Threads while the hot scoring loops in `ContentSimilarity` and `VariantRanking` split work across CPU cores using primitive arrays and `Arrays.parallelSort`. ZGC keeps GC pauses sub-millisecond even when a worst-case query allocates several megabytes of temporary ranking arrays.

### Smaller cache and cleaner data layout

In Python, keeping the 3.10M variants in NumPy arrays and pickles meant the sidecar cache (`<db>.cache/`) took 459 MB on disk. Moving to a structure-of-arrays `VariantTable` with explicit `float[]`, `int[]`, `short[]`, and `byte[]` columns brought the binary sidecar cache (`<db>.jcache`) down to 258 MB. Loading it via Java 25 `FileChannel.map` and `MemorySegment` parallel copies takes ~0.08–0.25s, and rebuilding the cache from scratch after swapping `recommender.db` dropped from ~14.4s to ~9.0s.

### Sharing types between the backend and Discord bot

Before the rewrite, the FastAPI backend and the Python Discord bot duplicated mod constants, scoring defaults, and API payload fields, so mismatches only showed up at runtime or through contract tests.

With the Maven multi-module layout (`shared/`, `backend/`, `bot/`), the Spring Boot backend and the JDA 6 Discord bot both compile against the exact same DTOs, `Mods`, and `ScoringDefaults` in `shared/`. If I rename a field or change a default, the compiler catches it immediately across both services.

### Structure as the backend grew

FastAPI is great when an app is small, and Pydantic is convenient early on. Once the backend grew to include osu! OAuth sessions, a rate-limited osu! API client, background full-play-history syncing, implicit click/preview feedback tracking, result caching with paging and cancellation, and Discord bot endpoints, Spring Boot felt a lot cleaner to maintain. Dependency injection, explicit SQLite repositories for `app.db`, and compile-time type checking make refactoring way less stressful than tracking dynamic dicts through Python.

### Layered package layout

The backend follows a standard Spring Boot layered REST architecture rather than classic server-side MVC. There are no server-rendered views because `frontend/` and `bot/` act as the views, exchanging JSON DTOs from `shared/dto`:

- **`controller/`:** HTTP endpoints (`/health`, `/api/v1/*`), session/player argument resolution, and HTTP error mapping. Delegates all work downward and holds no scoring math or SQL.
- **`core/`:** The recommendation engine itself: the immutable `VariantTable` catalog, CSR search index, scoring math, and core orchestration services (`RecommenderService`, `FeedbackService`, `ScoreCollector`). Kept as `core/` rather than `service/` because most of it is compute-heavy domain logic rather than thin CRUD services.
- **`repository/`:** Mutable SQLite persistence (`SqliteStore` and focused `@Repository` classes for `app.db`), isolated at the bottom of the dependency chain.
- **`config/`:** Spring Boot wiring-typed YAML properties, bean factories, CORS/WebMvc setup, and OpenAPI metadata.
- **`auth/`, `cache/`, `changelog/`, `osu/`:** Kept flat as focused supporting packages instead of bundling unrelated concerns (OAuth, in-memory paging cache, changelog loader, and the rate-limited osu! API v2 client) into a vague `infra/` or `common/` folder.

Each package also includes a short `package-info.java` describing its layer role and dependency direction so the layout stays self-explanatory when coming back to the codebase later.

### Why Python is still in the repo

I didn't rewrite everything in Java just for the sake of it. The offline NM1-5 classifier (`classifier/`, XGBoost + PyTorch/NumPy) and the offline catalog database scripts (`catalog/db_setup/`, `osu-tools-py` + pandas) stay in Python, because that's where the ML and osu! tooling lives and none of it runs on the live VPS.

### Trade-offs

It's not strictly better in every single metric. Full container boot with the cache takes ~1.54s in Spring Boot compared to ~0.68s with uvicorn, and the JVM runs with a larger heap ceiling (`-Xms512m -Xmx1536m` with ZGC) than Python's idle RSS. On a long-running VPS with 8 GB of RAM, an extra second on restart and ~1.5 GB of reserved heap are easy trade-offs for 5x–7x faster requests, smaller disk cache, and cleaner concurrency.

---

## Frontend: React, TypeScript, Bootstrap, and TanStack

The frontend is intentionally simple. Most of the interesting engineering in this project is in the classifier and the recommender, so I wanted UI tools that stay out of the way and let me ship changes without fighting CSS or state boilerplate.

### Why TypeScript

The frontend originally started in plain JavaScript + JSX, which was quick when it was just a form and a table. Once it grew to ~4,800 lines of source code (plus ~1,800 lines of tests) with nested filter/settings objects (`RecommendationSettings`, `FilterPreset`), a ~25-field `Recommendation` DTO, sparse paginated arrays, optimistic dismiss/undo mutations, and a multi-phase audio preview state machine, plain JS started to show friction. I was already writing verbose JSDoc `@param` / `@returns` comments across components just to remember prop shapes-paying most of the annotation cost without compiler verification.

Migrating to strict TypeScript (`tsc --noEmit` with `strict: true`) replaced those unchecked JSDoc blocks with shared domain interfaces in `frontend/src/types/recommendation.ts`, catches prop/API mismatches immediately when refactoring or adding features, and pairs naturally with the already-typed libraries in the stack (React 19, Vite, Vitest, TanStack Query/Virtual, and React-Bootstrap). The backend and bot already benefited from compile-time contracts in `shared/`, and moving the frontend to TypeScript brings that same safety to the UI layer.

### React + Bootstrap

I picked React with Bootstrap (`react-bootstrap` and `react-bootstrap-icons`) mainly out of familiarity. I was already comfortable with both, so I didn't have to burn time picking up a new UI framework or building modals, responsive grids, dropdowns, forms, and spinners from scratch. Bootstrap 5 also gave me dark mode right out of the box with just a small `theme.css` on top for contrast tweaks, which kept the styling minimal and easy to maintain.

### Why TanStack

As the frontend picked up more features (virtualized recommendation lists, paged fetching, cancellation, auth state, changelog loading, and static info pages), hand-rolled React state started getting noisy. Bringing in three focused TanStack libraries simplified a lot of that code without forcing a big framework migration:

- **`@tanstack/react-virtual`:** A recommendation query can return tens of thousands of rows (or up to ~3 million variants in the worst case) which would instantly freeze the browser if rendered directly in the DOM. `useVirtualizer` in `RecommendationBody.tsx` only mounts the rows currently on screen, paired with virtual scroll compression (`virtualScroll.ts`) to stay below browser `float32` / max-height limits (see [PERFORMANCE.md](PERFORMANCE.md#frontend-virtualized-scrolling-100k3m-rows)).
- **`@tanstack/react-query`:** Replaced manual `useEffect`, loading/error state, and `AbortController` plumbing across `useAuth.ts`, `Changelog.tsx`, and `useRecommendationResults.ts`. It handles caching, request deduplication, cancellation, and lazy 250-row page fetches with lookahead prefetching as you scroll cleanly in one place.
- **`@tanstack/markdown`:** Before this, `About.tsx`, `Privacy.tsx`, and `Terms.tsx` were hundreds of lines of repetitive JSX just to render static text and headings. Moving those pages into plain Markdown files under `frontend/src/content/` and rendering them through a single `ContentPage` component cut out a big chunk of boilerplate and made text edits much easier.
