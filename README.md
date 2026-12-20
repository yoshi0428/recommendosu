# recommendosu

This README is a work in progress and I add to it whenever I have time. The live site is running at [recommendosu.com](https://recommendosu.com/) on a VPS.

- Add the Discord bot to your server using [this link](https://discord.com/oauth2/authorize?client_id=1561877569727369296).
- Join the project's Discord server using [this link](https://discord.gg/Dh4TzKGGB7).

## How it works

The recommender pulls your top plays and recent plays using your osu! API token, then compares every ranked and loved beatmap (~155,000 maps) against those plays. Each map keeps only its highest similarity to one of your plays.

The catalog database (`recommender.db`) stores each map as NM plus 19 mod combinations (~3.1 million variants total) and is opened strictly read-only at runtime. All mutable state (player scores, full play history, OAuth sessions and tokens, feedback events, and Discord `/link` records) lives in a separate small SQLite database (`app.db`, configured via `APP_DB_PATH`).

The live backend (`backend/`) is a **Java 25 + Spring Boot 4.2** service with Virtual Threads, and the Discord bot (`bot/`) is a stateless **Java 25 + JDA 6** client sharing DTOs and mod constants through `shared/`. Because the recommender applies your difficulty range and filters first, a typical request only scores around 96,000–210,000 variants.

At startup, the backend memory-maps the variant columns and CSR search index from a native-endian binary sidecar cache (`<db>.jcache`, ~258 MB) using Java 25 `FileChannel.map` and `MemorySegment` parallel bulk copies, loading all 3.10 million variants in ~0.08–0.25s (and rebuilding automatically whenever `recommender.db`'s size, mtime, or inode changes). On my PC, a typical request takes around **60 ms**, and the worst-case request (`min_stars = 0`, all mod combinations, ~3.01 million variants) takes around **195 ms**. Those times exclude osu! API calls (see [osu! API usage](#osu-api-usage)). The frontend loads the first 1,000 recommendations right away and fetches the rest as you scroll.

For more details, see:
- [docs/SCORING_MATH.md](docs/SCORING_MATH.md) for the exact symbolic scoring, similarity, difficulty-profile, and classifier equations.
- [docs/PERFORMANCE.md](docs/PERFORMANCE.md) for benchmarks and performance architecture.
- [docs/RATIONALE.md](docs/RATIONALE.md) for why the backend moved from Python + FastAPI to Java + Spring Boot and why the frontend uses React, Bootstrap, and TanStack.
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) and [docs/CONNECT.md](docs/CONNECT.md) for VPS setup and SSH notes.

I went with content similarity instead of user-user or item-item collaborative filtering, since collaborative filtering needs play data from a huge number of users across every country and collecting all of that takes way too long.

[osu!Oracle](https://github.com/token03/osu_oracle) was the starting point for the beatmap classifier in this repo. Ideas for the recommender also came from [AlphaOSU](https://github.com/AlphaOSU/AlphaOSU), [pupsbot](https://github.com/Pupariaa/pupsbot), [osu-pps](https://osu-pps.com/#/osu/maps), and [Bryan Chan's recommender](https://bryanchan.org/blog/pp-recommender). Direct `.osz` beatmap downloads on recommendation rows are powered by [osu.direct](https://osu.direct/), with [Beatconnect](https://beatconnect.io/) provided as a fallback mirror.

I developed everything on the PC below. The recommender doesn't need a GPU. The classifier sorts maps into the tournament slots NM1–NM5 using a single-pass 50/50 ensemble of multi-output XGBoost and a small 2-layer tabular MLP (a GPU helps speed up training, while inference runs on CPU in pure NumPy + XGBoost without PyTorch). I precomputed the classifier predictions for all ranked and loved maps from 2007 to 2026 before deployment, and stored them in `catalog/recommender.local.db` (same data as `catalog/recommender.db`).

```text
OS  - Fedora 44
IDE - IntelliJ IDEA, with OpenJDK 25 + miniconda
CPU - AMD Ryzen 7 5700X
GPU - ASUS Prime RTX 5060 Ti 16GB
RAM - Crucial (2 x 32GB) DDR4-3200MHz CL32
```

Downloaded IntelliJ IDEA plugins used:

- CSV Editor
- Developer Tools
- EnvFile
- GitToolBox
- Json Helper
- Jupyter
- Jupyter Notebook Colab
- Notebook Files
- Pylint
- Python Community Edition
- Python DAP Debugger
- Rainbow Brackets
- SonarQube for IDE
- StringManipulation
- Visual Studio Code Dark Plus Theme

# Data

The classifier's training set comes from the tournament map [collections](https://osucollector.com/users/18473778/uploads/collections) on osu!collector (previously from [these collections](https://osucollector.com/users/14551370/uploads/collections)). Huge thanks to [Specter](https://osu.ppy.sh/users/14551370) and [Mai-Sakurajima](https://osu.ppy.sh/users/18473778) for making so many tournament pools public.

The recommender's dataset covers all ranked and loved beatmaps from 2007 to 2026, mostly from [osu!dl](https://osudl.org/) along with the [2007-2023](https://osu.ppy.sh/community/forums/topics/330552?n=1) and [2024-2026](https://osu.ppy.sh/community/forums/topics/2045828?n=1) forum packs.

You can download the `.osu` files, the classifier database, and the recommender database from [this Google Drive folder](https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0?usp=sharing).

# Requirements

### Live Backend & Discord Bot (Java 25 + Maven)

- **JDK 25** (OpenJDK / Eclipse Temurin 25) and **Maven 3.9+**.
- **Spring Boot 4.2.0** (`spring-boot-starter-webmvc`, Virtual Threads, Jackson 3, Logback).
- **sqlite-jdbc 3.55.0.0**.
- **JDA 6.8.0** (Discord bot, excluding `opus-java`).

### Offline Classifier & Catalog DB Setup (Python)

The offline training and catalog population scripts in `classifier/` and `catalog/db_setup/` use these Python packages:

```text
numpy
pandas
scikit-learn
osu-tools-py
python-dotenv
pytest
torch       # only needed when training the SmallMLP branch in train_classifier.py
tqdm
xgboost
```

# Running the code

Run all commands below from the repository root. Each subsection notes which folder its file paths are relative to.

### Java Backend & Discord Bot

The Maven multi-module build (`pom.xml`) has three modules:

```text
shared/src/main/java/com/recommendosu/shared/
├── dto/                  # Shared REST DTOs compiled into both backend and bot
├── JsonSupport.java      # Shared Jackson 3 ObjectMapper
├── Mods.java             # osu! mod constants and canonicalizer
└── ScoringDefaults.java  # Default scoring weights and bounds

backend/src/main/java/com/recommendosu/backend/
├── RecommendOsuApplication.java  # Spring Boot 4.2 entry point
├── BenchmarkRunner.java          # Offline 3.10M-variant CLI benchmark
├── config/               # Wiring: properties, Spring beans, WebMvc, OpenAPI (/docs, /openapi.json)
├── controller/           # Controller layer: REST endpoints (/health, /api/v1/*), session auth, error handling
├── core/                 # Domain/service layer: VariantTable, .jcache mmap cache, CSR search, similarity, ranking, feedback
├── repository/           # Repository layer: SqliteStore + repositories for scores, played maps, sessions, feedback, links
├── auth/                 # osu! OAuth token lifecycle
├── osu/                  # Rate-limited osu! API v2 client
├── cache/                # Per-owner in-memory pagination/search result cache
└── changelog/            # Live changelog.json loader

bot/src/main/java/com/recommendosu/bot/
├── RecommendOsuBot.java  # Stateless JDA 6 Discord bot (/rec, /link, /unlink, /classify, /changelog, /help)
├── BackendClient.java    # HTTP client calling /api/v1/bot/*
├── BotOptions.java       # Slash-command option parsing and embed formatting
├── BotHelp.java          # /help embed builder
└── BotChangelog.java     # /changelog embed builder
```

Backend request flow (layered REST architecture — `frontend/` and `bot/` act as the views, exchanging `shared/dto` JSON):

```text
frontend / bot  ──▶  controller  ──▶  core (+ auth, cache, changelog, osu)  ──▶  repository
                                                        ▲
                                                     config (wires everything together)
```

```bash
# Build shared, backend, and bot (and run all JUnit 6 tests)
mvn package

# Run the Spring Boot backend locally
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx1536m \
  -jar backend/target/backend.jar

# Pre-build the binary sidecar catalog cache (<db>.jcache) offline
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.core.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

### Beatmap Classifier

```text
classifier/
├── core/
│   ├── features.py         # Single-pass .osu + variant feature extraction (297 features)
│   ├── model.py            # 5-fold XGBoost + SmallMLP training, blending, and .npz export
│   ├── inference.py        # CPU-only inference (NumPy + XGBoost, no PyTorch needed)
│   └── training_data.py    # Tournament slot label loading
├── dot_osu_extract/
│   ├── osucollector_scraper.py  # Scrapes tournament-slot collections from osu!collector
│   └── downloader_backoff.py    # Downloads .osu files from osu.direct with exponential backoff
├── db_setup/
│   └── populate.py         # Builds curated_collection.db and expanded_collection.db in one pass
├── train_classifier.py     # Trains the 50/50 XGBoost + SmallMLP ensemble -> models/classifier/
├── classify_beatmap.py     # CLI to print predicted NM1-NM5 probabilities for beatmap IDs
└── model_evaluation.ipynb  # Evaluation & error-analysis notebook (PR/ROC, calibration, mistakes)
```

Key pipeline notes (paths relative to `classifier/`):

- **Data collection:** `osucollector_scraper.py` writes slot ID lists to `dot_osu_extract/expanded_collection/<SLOT>.txt` and caches raw JSON under `dot_osu_extract/outputs/expanded_collection_cache/`. Run `downloader_backoff.py expanded_collection`, place `.osu` files under `data/expanded/` (and curated maps in `data/curated/`), then run `python -m classifier.db_setup.populate`.
- **Database build:** `db_setup/populate.py` deduplicates identical `.osu` files across folders, runs `clean_multicategory_maps.sql` on `curated_collection.db`, and keeps multi-slot maps in `expanded_collection.db` (override with `--keep-curated-multicategory` / `--clean-expanded-multicategory`, or inspect with `view_multicategory_maps.sql`).
- **Training (`python -m classifier.train_classifier`):** Reads `expanded_collection.db` + any NM1–NM5 maps unique to `curated_collection.db` (customizable via `--db`, `--osu-dir`, `--extra-db`, `--no-extra-db`, `--out`, `--mlp-weight`, `--device`). Each of the 5 `GroupKFold` folds (grouped by beatmapset) trains one joint `XGBClassifier` (`multi_strategy="multi_output_tree"`) and one 2-layer MLP (`297→256→128→5`, `LayerNorm + SiLU + EMA`, exported to portable `.npz` weights).

#### The classifier pipeline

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

### Catalog Data & Setup Scripts

```text
catalog/
├── db_setup/
│   ├── populate.py               # Builds immutable catalog DB (--db) and initializes mutable app.db (--app-db)
│   ├── beatmap_id_resolution.py  # Resolves ambiguous/missing BeatmapIDs via CSV, seed DB, or osu! API
│   └── precompute_nm1-5.py       # Runs the NM1-NM5 classifier over all NM variants in the catalog DB
└── changelog.json                # Live /changelog entries for website & bot (reloaded on each request)
```

### Rebuilding the recommender database

You only need this if you want to rebuild the catalog database from `.osu` files—the [download link](#data) already includes a complete database.

The setup scripts read `.osu` files from `data/<Ranked|Loved>/<year>/*.osu` and infer each map's status and year from those folder names. The backend won't use a newly built database until you copy or rename it to `recommender.local.db` (local) or `recommender.db` (production). Since all player data lives in `app.db`, swapping the catalog file never touches user scores or play history, and `<db>.jcache` rebuilds automatically on the next boot.

Run these two steps in order from the repo root:

1. Run `populate.py` to create the catalog tables in `--db`, initialize `--app-db`, and compute star ratings and pp for all 20 mod variants per map with `VersionAwareOsuCalculator` (takes around 7 hours 30 minutes).

   ```bash
   # Check ID resolution first without writing to any database
   python -m catalog.db_setup.populate --resolve-only --seed-db catalog/dummy.db

   # Populate a fresh catalog database and initialize app.db alongside it
   python -m catalog.db_setup.populate --db catalog/fresh.db --app-db catalog/app.db --seed-db catalog/dummy.db

   # Rebuild only the catalog database without touching app.db
   python -m catalog.db_setup.populate --db catalog/fresh.db --no-app-db --seed-db catalog/dummy.db
   ```

   Without `--seed-db`, ID resolution makes ~22,000 osu! API requests at ~1 req/s (~6 extra hours, requiring `OSU_CLIENT_ID` and `OSU_CLIENT_SECRET` in `.env`). Responses are cached in `db_setup/populate_logs/api_lookup_cache.json`, so an interrupted run picks up where it left off. You can also run `--resolve-only` first and inspect the log before starting the full build.

   ID resolution is needed because `BeatmapID` inside `.osu` files isn't always reliable—files before v10 don't include it, some guest diffs have `0` or `-1`, and some diffs copy another difficulty's ID. Since `beatmap_id` is the primary key, inserting raw IDs would silently overwrite maps. For any ambiguous file (or files missing `ApproachRate` or `BeatmapSetID`), the script checks three sources in order:
   1. `db_setup/fixed_beatmap_rows.csv`: Manual overrides for maps the API can't match by checksum.
   2. `--seed-db`: Previously resolved IDs for the same file contents (opened read-only).
   3. The osu! API (`/beatmaps/lookup?checksum=<md5>`), cached in `db_setup/populate_logs/api_lookup_cache.json`.

   Unresolvable files are skipped. If AR is missing everywhere, it falls back to OD just like osu! does. Every file is inserted inside its own savepoint so one broken `.osu` file never rolls back a batch, and `db_setup/populate_logs/populate_<timestamp>.csv` logs every resolved, skipped, or failed file.

2. Run `precompute_nm1-5.py` to fill in the NM1–NM5 probabilities (scaled to sum to 1) for every NM variant.
   - Point `DB_PATH` at the top of the file to the database from step 1.
   - It loads the trained model from `classifier/models/classifier/` and reads each map's NM/HD/HR/DT `beatmap_variants` rows.
   - `SELECTION_MODE` controls what gets classified: `"pending"` (unclassified only), `"failed"` (pending plus previous failures), or `"all"` (reclassify everything after retraining).

### Frontend

Run the frontend through Docker Compose—see [Docker Commands](#docker-commands).

# Testing

Every module keeps its own tests right next to its code:

| Module | Test Directory | Framework |
|---|---|---|
| **Spring Boot backend** | `backend/src/test/java/` | JUnit 6 + `@SpringBootTest` |
| **JDA Discord bot** | `bot/src/test/java/` | JUnit 6 |
| **React frontend** | `frontend/tests/` | Vitest |
| **Python classifier & catalog** | `classifier/tests/`, `catalog/tests/` | pytest (`pytest.ini`) |

```bash
# Java backend + Discord bot tests, from the repo root
mvn test

# Offline Python classifier & DB setup tests, from the repo root
pip install -r requirements-dev.txt
python -m pytest

# Include slower Python tests that read the real catalog/dummy.db
python -m pytest -m slow

# Frontend tests
cd frontend
npm install
npm test
```

The backend test suite covers the HTTP API (`BackendIntegrationTest`, `SwaggerDisabledTest`), content similarity (`ContentSimilarityTest`), variant ranking (`VariantRankingTest`), scoring math and failed plays (`ScoringMathAndFailedScoresTest`), mod preferences (`ModPreferencesTest`), fuzzy search / result cache / OAuth refresh (`SearchAndInfrastructureTest`), feedback and played-maps sync (`FeedbackAndPlayedMapsTest`), score collection and osu! API retry/rate limiting (`ScoreCollectorAndApiClientTest`), read-only catalog / WAL `app.db` / `.jcache` sidecar / changelog (`DatabaseCatalogCacheAndChangelogTest`), frontend/backend constant contracts (`SharedConstantsAndFrontendContractTest`), and edge-case suites across algorithms, controllers, auth, and core services (`AlgorithmAndIndexEdgeCasesTest`, `ControllerAuthAndApiEdgeCasesTest`, `CoreServicesAndCatalogEdgeCasesTest`).

The bot test suite covers option parsing and markdown/link escaping (`BotOptionsFormattingTest`), the HTTP backend client and `/help` embed limits (`BotClientAndHelpTest`), `/changelog` embed limits (`BotChangelogTest`), and end-to-end slash commands, pagination, cooldowns, and preset autocomplete (`RecommendOsuBotTest`).

Offline Python tests that depend on files outside git (`dummy.db`, `.osu` files in `catalog/data`, or `osu-tools-py`) skip automatically when those files aren't present.

### Code Coverage

Each module has coverage reporting configured (generated reports are gitignored), along with matching IntelliJ IDEA run configurations in `.idea/runConfigurations/` (`Java tests (coverage)`, `Frontend tests (coverage)`, and `Python tests (coverage)`):

| Module | Tool | HTML Report (open in browser) | Machine-Readable / Raw Data |
|---|---|---|---|
| **Java backend (`backend/`)** | JaCoCo (`jacoco-maven-plugin`) | `backend/target/site/jacoco/index.html` | `backend/target/site/jacoco/jacoco.xml`, `jacoco.csv`, `backend/target/jacoco.exec` |
| **Discord bot (`bot/`)** | JaCoCo (`jacoco-maven-plugin`) | `bot/target/site/jacoco/index.html` | `bot/target/site/jacoco/jacoco.xml`, `jacoco.csv`, `bot/target/jacoco.exec` |
| **Frontend (`frontend/`)** | Vitest + `@vitest/coverage-v8` | `frontend/coverage/index.html` (and `frontend/coverage/lcov-report/index.html`) | Terminal table, `frontend/coverage/lcov.info` |
| **Python (`classifier/`, `catalog/`)** | `pytest-cov` (`requirements-dev.txt`) | `htmlcov/index.html` | Terminal missing-line table, `coverage.xml`, `.coverage` |

```bash
# Java backend + Discord bot (JaCoCo runs automatically in the test phase; `clean` ensures a fresh report)
mvn clean test

# Frontend coverage
cd frontend && npm run test:coverage

# Python coverage (fast offline tests; pass `-o addopts=""` to also include slow tests)
python -m pytest --cov=classifier --cov=catalog --cov-report=term-missing --cov-report=html --cov-report=xml
```

# osu! API usage

The osu! API asks apps to stay under [60 requests per minute](https://osu.ppy.sh/docs/) (with short bursts allowed). Because user tokens are tied to this application, the backend shares a single rate limit across all users:

- `RateLimiter.SHARED` (`backend/src/main/java/com/recommendosu/backend/osu/RateLimiter.java`) allows bursts of up to 4 concurrent requests (`REQUEST_BURST`), then spaces requests by ~1.07 seconds so a 60-second window never exceeds 60 requests (`REQUESTS_PER_MINUTE`). Low-priority background workers (`PlayedMapsSyncWorker`, `FeedbackService`) wait for a full bucket and 2 seconds of foreground idle time before taking a token.
- Each score refresh makes 4 API calls (2 pages of 100 top plays and 2 pages of 100 recent plays), fetched concurrently on Java 25 virtual threads (`ScoreCollector.fetchPlayerScores`). At ~300 ms per request, a refresh takes ~0.6s instead of ~4.5s sequentially.
- Fresh scores aren't re-fetched: if a player's scores were refreshed within the last 2 minutes (`SCORE_REFRESH_INTERVAL_SEC` in `ScoreCollector.java`), tweaking a setting and re-running reuses those stored scores right away. Any map played during those 2 minutes won't show up until the next refresh.

Both the rate limiter and refresh timestamps live in JVM memory, which works cleanly since production runs a single Spring Boot process. If you ever run multiple replicas, you'd need to move that shared state to something like Redis.

# Feedback

The website records implicit feedback when a logged-in user interacts with a recommendation (the Discord bot does not). Each interaction adds a row to `feedback_events` in `app.db` (`APP_DB_PATH`):

- `details`: The player clicked the row.
- `preview`: The player started the audio preview.
- `open`: The player opened the beatmap's osu! page.

A background daemon thread (`FeedbackService`) checks whether the player actually played that map within the next 7 days (including failed plays), and does a one-time recent-scores check about 20 hours after the event. Set `FEEDBACK_CHECK=0` (or `false`) to disable the background thread.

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

# Logging

The backend logs through SLF4J / Logback (configured in `backend/src/main/resources/application.yml`). Set `LOG_LEVEL` to change verbosity (default `INFO`).

In production (`compose.production.yml`), logs also write to `logs/backend.log` (`LOG_FILE=/app/logs/backend.log`), rotating at 10 MB and keeping up to 5 archived files. The local stack logs to stdout (`docker compose logs`). Outside Docker Compose, you can point `LOG_FILE` at any path.

# Docker Commands

Each stack uses a long `docker compose` prefix, so define these two helper functions in bash or zsh from the repo root (add them to `~/.bashrc` or `~/.zshrc` if you want them permanently):

```bash
# Local stack (runs containers as your UID/GID)
dc_local() { HOST_UID=$(id -u) HOST_GID=$(id -g) docker compose -p recommendosu-local -f compose.yml -f compose.local.yml "$@"; }

# Production stack
dc_prod() { docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml "$@"; }
```

### Local and dev Discord bot

The local stack supports a separate dev Discord bot pointing at your local backend and `app.local.db`, scoped to your test server so it never clashes with the production bot's token:

1. Create a second Discord application (e.g. "recommendosu dev") in the [Discord developer portal](https://discord.com/developers/applications) and copy its token from Bot -> Reset Token.
2. Invite it to your test server via OAuth2 -> URL Generator (`bot` and `applications.commands` scopes).
3. Set `DEV_DISCORD_TOKEN` and `DEV_BOT_GUILD_ID` (right-click your test server with Developer Mode enabled -> Copy Server ID) in `.env`. Guild commands update instantly.

If `DEV_DISCORD_TOKEN` isn't set, the website still starts normally and only the dev bot exits. Note that links embedded in the dev bot's replies (like the footer and `/changelog` link) still point to `recommendosu.com`.

```bash
# Everything (website + dev bot)
dc_local --profile bot up --build -d

# Rebuild/recreate nginx first
dc_local build nginx && dc_local up -d --no-deps nginx

# Rebuild/recreate frontend and backend without touching nginx
dc_local build frontend backend && dc_local up -d --no-deps frontend backend

# Start or rebuild only the dev bot
dc_local --profile bot up --build -d --no-deps bot

# Soft stop/start to test the nginx restarting page
dc_local stop frontend backend
dc_local start frontend backend

# Follow logs (pass a service name like backend or bot to filter)
dc_local --profile bot logs -f

# Full shutdown
dc_local --profile bot down
```

### Production and Discord bot

The Discord bot (`bot/`) sits behind the `bot` profile, so commands without `--profile bot` leave it alone. It reaches the backend over the Compose network, which is why both must share `-p recommendosu-prod`.

Set `DISCORD_TOKEN` and `BOT_API_KEY` in `.env` (see `.env.example`), and restart `backend` whenever you change `BOT_API_KEY`. Production slash commands are registered globally (changes can take up to an hour to propagate), and `/link` records live in `app.db` (`discord_links` table). The local stack never touches `DISCORD_TOKEN`—running two bots on the same token makes both reply to every command.

```bash
# Everything (website + bot)
dc_prod --profile bot up --build -d

# Website only
dc_prod up --build -d

# Rebuild/recreate nginx first
dc_prod build nginx && dc_prod up -d --no-deps nginx

# Rebuild/recreate frontend and backend without touching nginx
dc_prod build frontend backend && dc_prod up -d --no-deps frontend backend

# Start or rebuild only the bot
dc_prod --profile bot build bot && dc_prod --profile bot up -d --no-deps bot

# Rebuild backend and bot together (after changing BotController.java or shared/)
dc_prod --profile bot build backend bot && dc_prod --profile bot up -d --no-deps backend bot

# Soft stop/start to test the nginx restarting page
dc_prod stop frontend backend
dc_prod start frontend backend

# Stop/start only the bot
dc_prod --profile bot stop bot
dc_prod --profile bot start bot

# Logs
dc_prod logs -f
dc_prod --profile bot logs -f
dc_prod --profile bot logs -f bot

# Full shutdown
dc_prod down
dc_prod --profile bot down
```

### Clearing Cache

```bash
docker builder du
docker builder prune -a
docker builder du
docker system df
```

# Tips

If osu! OAuth login breaks after a change, check `OSU_REDIRECT_URI` in `.env.local` or `.env.production` and make sure it matches your osu! OAuth application settings:

![Example](./docs/res/oauth-example.png)

The schema diagrams below were generated with [SQLite to ER Diagram](https://sqltoerdiagram.com/sqlite/).

Recommender immutable catalog schema (`recommender.db`):

![Schema](./docs/res/immutable-states.png)

Recommender mutable runtime schema (`app.db`):

![Schema](./docs/res/mutable-states.png)

Classifier database schema:

![Schema](./docs/res/classifier_schema.png)
