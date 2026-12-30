# recommendosu

The live site is running at [recommendosu.com](https://recommendosu.com/) on a VPS.

- Add the Discord bot to your server using [this link](https://discord.com/oauth2/authorize?client_id=1561877569727369296).
- Join the project's Discord server using [this link](https://discord.gg/Dh4TzKGGB7).

## How it works

The recommender pulls your top plays and recent plays using your osu! API token, then compares every eligible osu!standard beatmap in the catalog (supporting Ranked, Loved, Qualified, Pending, WIP, and Graveyard statuses, defaulting to Ranked + Loved, with full `last_updated` date-range and relative time filters) against those plays. Each map keeps only its highest similarity to one of your plays.

The catalog database (`recommender.db`) stores each map as NM plus 19 mod combinations (~3.1 million variants total) and is opened strictly read-only at runtime. All mutable state (player scores, full play history, OAuth sessions and tokens, feedback events, and Discord `/link` records) lives in a separate small SQLite database (`app.db`, configured via `APP_DB_PATH`).

The live backend (`backend/`) is a Java 25 + Spring Boot 4.2 service with Virtual Threads, and the Discord bot (`bot/`) is a stateless Java 25 + JDA 6 client sharing DTOs and mod constants through `shared/`. Because the recommender applies your difficulty range and filters first, a typical request only scores around 96,000-210,000 variants.

At startup, the backend memory-maps the compact variant columns (~25.4 bytes/variant with uniform-stride beatmap indexing, sparse `pp_flashlight`, and on-demand osu! mod stat scaling) and CSR search index from a native-endian binary sidecar cache (`<db>.jcache` v6) using Java 25 `FileChannel.map` and `MemorySegment` parallel bulk copies, loading 3.10 million variants in ~0.05-0.09s (and rebuilding automatically whenever `recommender.db`'s size, mtime, or inode changes). On my PC, a typical request takes around 45-63 ms, and the worst-case request (`min_stars = 0`, all mod combinations, ~3.01 million variants) takes around 106-162 ms. Those times exclude osu! API calls (see [osu! API usage](#osu-api-usage)). The frontend loads the first 250 recommendations right away and prefetches subsequent pages as you scroll.

### Documentation

- [docs/READING_ORDER.md](docs/READING_ORDER.md) - bottom-up codebase map (source files and test suites across all 6 modules).
- [docs/SCORING_MATH.md](docs/SCORING_MATH.md) - exact symbolic scoring, similarity, difficulty-profile, and classifier equations.
- [docs/EVALUATION.md](docs/EVALUATION.md) - offline temporal-holdout evaluation (`RecommenderEvaluator`), ranking metrics, paired sign tests, and online telemetry regression methodology.
- [docs/PERFORMANCE.md](docs/PERFORMANCE.md) - comprehensive benchmarks, memory layouts, `.jcache` v6 internals, virtualized scrolling, and offline pipeline throughput.
- [docs/DESIGN.md](docs/DESIGN.md) - system design decisions and trade-offs across the backend, frontend, and unified `catalog/ingest/` pipeline.
- [docs/OFFLINE_PIPELINES.md](docs/OFFLINE_PIPELINES.md) - NM1–NM5 classifier training, unified multi-status `.osu` ingestion (`catalog/ingest/`), rebuilding `recommender.db`, and SQLite ER diagrams.
- [docs/DOCKER.md](docs/DOCKER.md) - local/production Docker Compose commands, dev Discord bot setup, logging, and OAuth tips.
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) and [docs/CONNECT.md](docs/CONNECT.md) - VPS setup, TLS, database sync, and SSH notes.

### Analysis & Evaluation Notebooks

All four Polars notebooks run locally or in Google Colab via [catalog/colab_bootstrap.py](catalog/colab_bootstrap.py), which fetches only the required files from Google Drive via HTTP `Range` requests:

- [catalog/catalog_analysis.ipynb](catalog/catalog_analysis.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/graveyard-cleaner/catalog/catalog_analysis.ipynb)) - full-catalog EDA covering status/era trends (2007-2026), 20-mod PP physics, NM1-NM5 skill landscape, and mapper fingerprints.
- [catalog/recommender_evaluation.ipynb](catalog/recommender_evaluation.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/graveyard-cleaner/catalog/recommender_evaluation.ipynb)) - online click/play telemetry plus offline 80/20 temporal-holdout ablation and paired sign tests.
- [classifier/dataset_analysis.ipynb](classifier/dataset_analysis.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/graveyard-cleaner/classifier/dataset_analysis.ipynb)) - tournament mappool EDA across `NM`/`HD`/`HR`/`DT` stats, slot fingerprints, and cross-slot versatility.
- [classifier/model_evaluation.ipynb](classifier/model_evaluation.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/graveyard-cleaner/classifier/model_evaluation.ipynb)) - 5-fold `GroupKFold` OOF classifier metrics, calibration, feature importance, and error analysis.

I went with content similarity instead of user-user or item-item collaborative filtering, since collaborative filtering needs play data from a huge number of users across every country and collecting all of that takes way too long.

[osu!Oracle](https://github.com/token03/osu_oracle) was the starting point for the beatmap classifier in this repo. Ideas for the recommender also came from [AlphaOSU](https://github.com/AlphaOSU/AlphaOSU), [pupsbot](https://github.com/Pupariaa/pupsbot), [osu-pps](https://osu-pps.com/#/osu/maps), and [Bryan Chan's recommender](https://bryanchan.org/blog/pp-recommender). Offline difficulty and PP calculations across all 20 mod combinations are powered by [rosu-pp-py](https://github.com/MaxOhn/rosu-pp-py). Direct `.osz` beatmap downloads on recommendation rows are powered by [osu.direct](https://osu.direct/), with [Beatconnect](https://beatconnect.io/) provided as a fallback mirror.

I developed everything on the PC below. The recommender doesn't need a GPU. The classifier sorts maps into the tournament slots NM1–NM5 using a single-pass 50/50 ensemble of multi-output XGBoost and a small 2-layer tabular MLP (a GPU helps speed up training, while inference runs on CPU in pure NumPy + XGBoost without PyTorch). I precomputed the classifier predictions for all ranked and loved maps from 2007 to 2026 before deployment, and stored them in `catalog/recommender.local.db` (same data as `catalog/recommender.db`).

```text
OS  - Linux Mint 27
IDE - IntelliJ IDEA, with OpenJDK 25 + miniconda (Python 3.14)
CPU - AMD Ryzen 7 5700X
GPU - ASUS Prime RTX 5060 Ti 16GB
RAM - Crucial (2 x 32GB) DDR4-3200MHz CL32
```

Downloaded IntelliJ IDEA plugins used: CSV Editor, Developer Tools, EnvFile, GitToolBox, Json Helper, Jupyter, Jupyter Notebook Colab, Notebook Files, Pylint, Python Community Edition, Python DAP Debugger, Rainbow Brackets, SonarQube for IDE, StringManipulation, Visual Studio Code Dark Plus Theme.

## Data

The classifier's training set comes from the tournament map [collections](https://osucollector.com/users/18473778/uploads/collections) on osu!collector (previously from [these collections](https://osucollector.com/users/14551370/uploads/collections)). Huge thanks to [Specter](https://osu.ppy.sh/users/14551370) and [Mai-Sakurajima](https://osu.ppy.sh/users/18473778) for making so many tournament pools public.

The recommender's dataset starts from all Ranked and Loved beatmaps (2007–2026, seeded from [osu!dl](https://osudl.org/) and the [2007-2023](https://osu.ppy.sh/community/forums/topics/330552?n=1) / [2024-2026](https://osu.ppy.sh/community/forums/topics/2045828?n=1) forum packs) and extends to Qualified, Pending, WIP, and Graveyard maps via the unified `catalog/ingest/` pipeline (see [docs/OFFLINE_PIPELINES.md](docs/OFFLINE_PIPELINES.md)).

You can download the `.osu` files, `recommender.db`, and sanitized `app.public.db` evaluation snapshots from [this Google Drive folder](https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0?usp=sharing) (or run the Polars notebooks directly in Google Colab; see [Analysis & Evaluation Notebooks](#analysis--evaluation-notebooks)).

## Requirements

- **Live Backend & Discord Bot:** JDK 25 (OpenJDK / Eclipse Temurin 25), Maven 3.9+, Spring Boot 4.2, sqlite-jdbc 3.55, JDA 6.8.
- **Frontend:** Node.js + npm (React 19, TypeScript, Vite, Bootstrap, TanStack Query).
- **Offline Classifier & Catalog DB Setup (Python 3.14+):** `numpy`, `scikit-learn`, `rosu-pp-py`, `pytest`, `pytest-cov`, `tqdm`, `xgboost`, stdlib `compression.zstd` (or `zstandard` on Python <3.14), plus `polars`/`torch` in `requirements-dev.txt` for notebook evaluation/EDA and training the `SmallMLP` branch in `train_classifier.py`.

## Architecture & Running Locally

The repository is split into six modules (see [docs/READING_ORDER.md](docs/READING_ORDER.md) for the full file-by-file map):

| Module | Stack | Role |
|---|---|---|
| `shared/` | Java 25 | Shared REST DTOs, Jackson 3 `JsonSupport`, `Mods`, and `ScoringDefaults` |
| `backend/` | Java 25 + Spring Boot 4.2 | REST API, mmap `.jcache` catalog, CSR search, similarity/ranking engine, OAuth, feedback |
| `bot/` | Java 25 + JDA 6 | Stateless Discord bot (`/rec`, `/similar`, `/profile`, `/preset`, `/link`, `/unlink`, `/classify`, `/changelog`, `/help`) |
| `frontend/` | React 19 + TypeScript | Web app with virtualized results, presets, audio previews, and search |
| `classifier/` | Python (XGBoost + PyTorch/NumPy) | Offline NM1–NM5 beatmap skill classifier training & inference |
| `catalog/` | Python 3.14 + SQLite (`rosu-pp-py`) | Offline unified `.osu` ingestion (`catalog/ingest/`, 16 zstd SQLite shards, monthly API sync), mod-variant calculation, and NM1–NM5 precomputation |

Backend packages are organized by feature (`auth/`, `bot/`, `catalog/`, `feedback/`, `osu/`, `player/`, `preset/`, `recommend/`, `system/`), backed by shared `persistence/`, `web/`, and `config/` infrastructure (`frontend/` and `bot/` act as the views, exchanging `shared/dto` JSON).

```bash
# Build shared, backend, and bot (and run all JUnit 6 tests)
mvn package

# Run the Spring Boot backend locally
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx1536m \
  -jar backend/target/backend.jar

# Pre-build the binary sidecar catalog cache (<db>.jcache) offline
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.catalog.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

To run the full local stack (nginx + frontend + backend + optional dev Discord bot) through Docker Compose, see [docs/DOCKER.md](docs/DOCKER.md). To retrain the classifier or rebuild `recommender.db` from `.osu` files, see [docs/OFFLINE_PIPELINES.md](docs/OFFLINE_PIPELINES.md).

## Testing

Every module keeps its own tests right next to its code (see [docs/READING_ORDER.md](docs/READING_ORDER.md) for the per-module test file list):

| Module | Test Directory | Framework |
|---|---|---|
| **Spring Boot backend** | `backend/src/test/java/` | JUnit 6 + `@SpringBootTest` |
| **JDA Discord bot** | `bot/src/test/java/` | JUnit 6 |
| **React frontend** | `frontend/tests/` | Vitest |
| **Python classifier & catalog** | `classifier/tests/`, `catalog/tests/` | pytest (`pytest.ini`) |

```bash
# Java backend + Discord bot tests, from the repo root
mvn test

# Offline Python classifier & DB setup tests, from the repo root (use requirements-dev.txt to also include Jupyter/PyTorch)
pip install -r requirements-test.txt
python -m pytest

# Include slower Python tests that read the real catalog/dummy.db
python -m pytest -m slow

# Frontend tests
cd frontend && npm install && npm test
```

Offline Python tests that depend on files outside git (`dummy.db` or local `.osu` collections) skip automatically when those aren't present.

### Code Coverage

Each module has coverage reporting configured (generated reports are gitignored), along with matching IntelliJ IDEA run configurations in `.idea/runConfigurations/` (`Java tests (coverage)`, `Frontend tests (coverage)`, and `Python tests (coverage)`):

| Module | Tool | HTML Report (open in browser) | Machine-Readable / Raw Data |
|---|---|---|---|
| **Java backend (`backend/`)** | JaCoCo (`jacoco-maven-plugin`) | `backend/target/site/jacoco/index.html` | `backend/target/site/jacoco/jacoco.xml`, `jacoco.csv`, `backend/target/jacoco.exec` |
| **Discord bot (`bot/`)** | JaCoCo (`jacoco-maven-plugin`) | `bot/target/site/jacoco/index.html` | `bot/target/site/jacoco/jacoco.xml`, `jacoco.csv`, `bot/target/jacoco.exec` |
| **Frontend (`frontend/`)** | Vitest + `@vitest/coverage-v8` | `frontend/coverage/index.html` (and `frontend/coverage/lcov-report/index.html`) | Terminal table, `frontend/coverage/lcov.info` |
| **Python (`classifier/`, `catalog/`)** | `pytest-cov` (`requirements-test.txt`) | `htmlcov/index.html` | Terminal missing-line table, `coverage.xml`, `.coverage` |

```bash
# Java backend + Discord bot (fast without instrumentation: `mvn test`; with JaCoCo coverage report: `-Pcoverage`)
mvn clean test -Pcoverage

# Frontend coverage
cd frontend && npm run test:coverage

# Python coverage (fast offline tests; pass `-o addopts=""` to also include slow tests)
python -m pytest --cov=classifier --cov=catalog --cov-report=term-missing --cov-report=html --cov-report=xml
```

## Runtime Internals

### osu! API usage

The osu! API asks apps to stay under [60 requests per minute](https://osu.ppy.sh/docs/) (with short bursts allowed). Because user tokens are tied to this application, the backend shares a single rate limit across all users:

- `RateLimiter.SHARED` (`backend/src/main/java/com/recommendosu/backend/osu/RateLimiter.java`) allows bursts of up to 4 concurrent requests (`REQUEST_BURST`), then spaces requests by ~1.07 seconds so a 60-second window never exceeds 60 requests (`REQUESTS_PER_MINUTE`). Low-priority background workers (`PlayedMapsSyncWorker`, `FeedbackService`) wait for a full bucket and 2 seconds of foreground idle time before taking a token.
- Each score refresh makes 4 API calls (2 pages of 100 top plays and 2 pages of 100 recent plays), fetched concurrently on Java 25 virtual threads (`ScoreCollector.fetchPlayerScores`). At ~300 ms per request, a refresh takes ~0.6s instead of ~4.5s sequentially.
- Fresh scores aren't re-fetched: if a player's scores were refreshed within the last 2 minutes (`SCORE_REFRESH_INTERVAL` in `ScoreCollector.java`), tweaking a setting and re-running reuses those stored scores right away. Any map played during those 2 minutes won't show up until the next refresh.

Both the rate limiter and refresh timestamps live in JVM memory, which works cleanly since production runs a single Spring Boot process. If you ever run multiple replicas, you'd need to move that shared state to something like Redis.

### Feedback

The website records implicit feedback when a logged-in user interacts with a recommendation (the Discord bot does not). Each interaction adds a row to `feedback_events` in `app.db` (`APP_DB_PATH`):

- `details`: The player clicked the row.
- `preview`: The player started the audio preview.
- `open`: The player opened the beatmap's osu! page or `.osz` mirror link.
- `dismiss` / `undo_dismiss`: The player hid or restored a beatmap (persisted across runs when `exclude_dismissed` is enabled).

A scheduled background task (`FeedbackService`) checks whether the player actually played that map within the next 7 days (including failed plays), and does a one-time recent-scores check about 20 hours after the event. Set `FEEDBACK_CHECK=0` (or `false`) to disable the scheduled check.

Each row's state is tracked by `played_at` and `checked_at`:
- `played_at` set: The player played the map (`played_mods` and `played_rank` record the first play).
- `played_at` is NULL and `checked_at` is set: The player hadn't played it as of `checked_at`.
- Both NULL: Not checked yet (don't count as "not played").

Quick breakdown query by event type:

```sql
SELECT event_type, COUNT(*) AS events, COUNT(played_at) AS played,
       SUM(played_at IS NULL AND checked_at IS NOT NULL) AS not_played
FROM feedback_events
GROUP BY event_type;
```
