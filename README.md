# recommendosu

This document is not complete. When I have time, I add to it. [recommendosu.com](https://recommendosu.com/) runs on a VPS.

To add the Discord bot to your server, use this [link](https://discord.com/oauth2/authorize?client_id=1561877569727369296).

The project has a Discord server. To join it, use this [link](https://discord.gg/Dh4TzKGGB7).

The recommender gets your top plays and recent plays with your osu! API token.
It compares each ranked map and loved map (approximately 155,000) with each of these plays.
Each map keeps only its highest similarity to one of your plays.

The catalog database (`recommender.db`) stores each map as NM plus 19 mod combinations (approximately 3.1 million variants in total) and is opened strictly read-only at runtime.
All mutable state (player scores, full play history, OAuth sessions/tokens, feedback events, and Discord `/link` records) lives in a separate small SQLite database (`app.db`, configured with `APP_DB_PATH`).
The live backend (`backend/`) is a **Java 25 + Spring Boot 3.5** service with Virtual Threads, and the Discord bot (`bot/`) is a stateless **Java 25 + JDA 5** client sharing DTOs and mod constants via `shared/`.
The recommender applies your difficulty range and your filters first, so a typical request scores approximately 96,000-210,000 variants.

At startup, the backend memory-maps the variant columns and CSR search index from a native-endian binary sidecar cache (`<db>.jcache`, ~258 MB) via Java 25 `FileChannel.map` + `MemorySegment` parallel bulk copies, loading all 3.10 million variants in ~0.08-0.25 seconds (rebuilt automatically whenever `recommender.db`'s size, mtime, or inode changes).
On this machine, a typical request takes approximately **60 ms**, and the worst-case request (`min_stars = 0`, all mod combinations, ~3.01 million variants) takes approximately **195 ms**.
These times do not include the requests to the osu! API (refer to [osu! API usage](#osu-api-usage)).

The frontend gets the first 1,000 recommendations immediately. When you scroll, it gets the remaining recommendations.
For the measurement procedure and architecture details, refer to [docs/PERFORMANCE.md](docs/PERFORMANCE.md). For why the live backend moved from Python + FastAPI to Java + Spring Boot, refer to [docs/RATIONALE.md](docs/RATIONALE.md).

The recommender uses content similarity.
I did not use user-user or item-item collaborative filtering.
Collaborative filtering needs play data from many users in each country, and it takes too much time to collect this data.

[osu!Oracle](https://github.com/token03/osu_oracle) gave the start for the beatmap classifier of this repository.
These projects gave ideas for this project:
[AlphaOSU](https://github.com/AlphaOSU/AlphaOSU),
[pupsbot](https://github.com/Pupariaa/pupsbot),
[osu-pps](https://osu-pps.com/#/osu/maps),
and the recommender of [Bryan Chan](https://bryanchan.org/blog/pp-recommender).

I developed this project on my PC (specifications below).
The recommender does not need a GPU.
The classifier sorts maps into the tournament categories NM1 to NM5 using a single-pass 50/50 ensemble of multi-output XGBoost and a small 2-layer tabular MLP (GPU is optional for faster training; inference runs on CPU in pure NumPy + XGBoost with no PyTorch needed).
I calculated the classifier predictions for the ranked beatmaps from 2007 to 2026 before deployment.
The predictions are in `catalog/recommender.local.db`. The file `catalog/recommender.db` has the same data.

```
OS - Fedora 44
IDE - Visual Studio Code, with OpenJDK 25 + miniconda
CPU - AMD Ryzen 7 5700X
GPU - ASUS Prime RTX 5060 Ti 16GB
RAM - Crucial (2 x 32GB) DDR4-3200MHz CL32
```

# Data

The dataset of the classifier is the tournament maps from these [collections](https://osucollector.com/users/18473778/uploads/collections) on osu!collector.
Before, it was the maps from [these collections](https://osucollector.com/users/14551370/uploads/collections) on osu!collector.

Thank you to [Specter](https://osu.ppy.sh/users/14551370) and [Mai-Sakurajima](https://osu.ppy.sh/users/18473778), who made many tournament collections public.

The dataset of the recommender is all the ranked and loved beatmaps from 2007 to 2026. The main source is [osu!dl](https://osudl.org/). The forum posts [2007-2023](https://osu.ppy.sh/community/forums/topics/330552?n=1) and [2024-2026](https://osu.ppy.sh/community/forums/topics/2045828?n=1) are the other sources.

The .osu files, the classifier database, and the recommender database are available at this [download link](https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0?usp=sharing).

# Requirements

### Live Backend & Discord Bot (Java 25 + Maven)

- **JDK 25** (OpenJDK / Eclipse Temurin 25) and **Maven 3.9+**
- **Spring Boot 3.5.7** (`spring-boot-starter-web`, Virtual Threads, Jackson, Logback)
- **sqlite-jdbc 3.49.1.0**
- **JDA 5.3.2** (Discord bot, excluding `opus-java`)

### Offline Classifier & Catalog DB Setup (Python)

The offline training and catalog population pipelines in `classifier/` and `catalog/db_setup/` use these Python libraries:

```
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

This section lists the entry points.
Each subsection names the folder that its file paths start from.
Run all commands from the repository root.

### Java Backend & Discord Bot

The multi-module Maven reactor (`pom.xml`) builds three modules:

- `shared/`: Shared REST DTOs (`dto/*.java`), scoring defaults (`ScoringDefaults.java`), Jackson helper (`JsonSupport.java`), and osu! mod constants/canonicalizer (`Mods.java`) compiled into both `backend` and `bot`.
- `backend/`: **Spring Boot 3.5** backend (`RecommendOsuApplication.java`) exposing all `/health`, `/api/v1/changelog`, `/api/v1/auth/*`, `/api/v1/recommend*`, `/api/v1/feedback`, and `/api/v1/bot/*` endpoints:
  - `config/{RecommendOsuProperties,WebMvcConfig}.java` and `src/main/resources/application.yml`
  - `web/{SystemController,AuthController,RecommendController,BotController,CurrentPlayer,CurrentPlayerArgumentResolver,BotTokenInterceptor,SessionAuthInterceptor,ApiHttpException,GlobalExceptionHandler}.java`
  - `core/{VariantTable,VariantTableLoader,VariantTableCache,BeatmapSearchIndex,ContentSimilarity,VariantRanking,AbilityMath,ClassifierInfluence,ModPreferences,RecommenderService,ScoreCollector,PlayedMapsSyncWorker,FeedbackService}.java`
  - `store/{SqliteStore,ScoreRepository,PlayedBeatmapRepository,SessionRepository,FeedbackRepository,DiscordLinkRepository}.java`, `auth/OsuOAuthService.java`, `osu/{OsuApiClient,OsuApiClientFactory,RateLimiter}.java`, `cache/ResultCache.java`, `changelog/ChangelogService.java`
  - `BenchmarkRunner.java`: Offline 3.10M-variant benchmark against `recommender.db` + `app.db` (refer to [docs/PERFORMANCE.md](docs/PERFORMANCE.md)).
- `bot/`: Stateless **JDA 5** Discord bot (`RecommendOsuBot.java`, `BackendClient.java`, `BotOptions.java`, `BotHelp.java`, `BotChangelog.java`) registering `/rec`, `/link`, `/unlink`, `/classify`, `/changelog`, and `/help`.

```bash
### Build shared, backend, and bot (and run all JUnit 5 tests)
mvn package

### Run the Spring Boot backend locally
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx1536m \
  -jar backend/target/backend.jar

### Pre-build the binary sidecar catalog cache (<db>.jcache) offline
java --enable-native-access=ALL-UNNAMED -XX:+UseZGC -Xms512m -Xmx2g \
  -Dloader.main=com.recommendosu.backend.core.VariantTable \
  -cp backend/target/backend.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  --db catalog/recommender.db
```

### Beatmap Classifier

The paths in this subsection are in `classifier/`.

- `dot_osu_extract/downloader_backoff.py`: Downloads the .osu files of the beatmap IDs in a .txt file from osu.direct. If a download fails, the script waits for an exponentially longer time before it tries again.
  - Give it a .txt file, or a folder to download all of its .txt files.
  - Each list goes to a subfolder of `outputs/` with the name of its list folder: `tournament/NM1.txt` goes to `outputs/tournament/NM1/`, `general/aim.txt` to `outputs/general/aim/`, and `expanded_collection/NM1.txt` to `outputs/expanded_collection/NM1/`. Thus, lists from different folders do not share an output folder.
- `db_setup/populate.py`: Builds both classifier databases simultaneously in one deduplicated pass (`curated_collection.db` from `data/curated/<SLOT>/` with multi-slot maps removed, and `expanded_collection.db` from `data/expanded/<SLOT>/` with multi-slot maps kept). Identical `.osu` files shared across folders or across both collections are parsed and difficulty-calculated once. The command is `python -m classifier.db_setup.populate`. Use `--db` and `--data-dir` (plus optional `--keep-multicategory`) for a single custom database.
- `dot_osu_extract/osucollector_scraper.py`: Gets the tournament-slot collections from osu!collector. It sorts their beatmap IDs into one list for each slot, in `dot_osu_extract/expanded_collection/<SLOT>.txt`. These maps are the training data of the current model.
  - It keeps the collection JSON and a manifest (slot, skill, beatmapset ID and checksum of each map) in `dot_osu_extract/outputs/expanded_collection_cache/`.
  - To download the .osu files, use `downloader_backoff.py expanded_collection`. Place them under `data/expanded/` (and curated maps under `data/curated/`), then run `python -m classifier.db_setup.populate`.
- `train_classifier.py`: Trains the single-pass 50/50 XGBoost + SmallMLP classifier that the website uses, and saves it in `models/classifier/`. The command is `python -m classifier.train_classifier`. By default, it reads `expanded_collection.db` (`data/expanded/`) and appends any NM1-NM5 maps present only in `curated_collection.db` (`data/curated/`). `--db`, `--osu-dir`, `--extra-db`, `--no-extra-db`, `--out`, `--mlp-weight`, and `--device` customize this.
  - A single pass over each `.osu` file extracts rhythm-snap histograms, stream/burst/slider run lengths, slider curvature/SV dynamics, conditional jump/stream/slider-exit geometry, and windowed density/velocity peaks, combined with non-duplicated NM/HD/HR/DT stats and cross-mod ratios.
  - Each fold trains one joint `XGBClassifier` (`multi_strategy="multi_output_tree"`) and one small 2-layer MLP (`297→256→128→5`, `LayerNorm + SiLU + EMA`, exported to portable `.npz` weights), predicting an independent probability for each of NM1 to NM5.
  - The 5 folds keep all difficulties of a beatmapset together (`GroupKFold`). Prediction averages the 5 fold blends on CPU using pure NumPy + XGBoost (no PyTorch dependency at inference time).
- `classify_beatmap.py`: Shows the prediction probabilities for the beatmap IDs that you type.
- `model_evaluation.ipynb`: Evaluation and error-analysis notebook (confusion matrices, calibration/PR/ROC curves, stratified accuracy, feature importances, and top confident mistakes).
- `core/inference.py`: Runs the trained model on one beatmap. `classify_beatmap.py` and `precompute_nm1-5.py` use it.
  - `core/features.py` contains the single-pass `.osu` and variant feature extractor shared by training and inference.
  - `core/model.py` contains the multi-output XGBoost + `NumpyMLP` blend, training, and `.ubj`/`.npz` save/load logic.
  - `core/training_data.py` defines tournament slots and loads labels from a classifier database.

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

Both training and inference call the same `extract_features()` function with no dataset-wide normalization constants, eliminating training/serving skew. `classifier/tests/test_classifier_features.py` verifies exact feature agreement between the classifier database and the recommender database.

When `populate.py` is complete, it runs `clean_multicategory_maps.sql` on `curated_collection.db` (removing maps pooled in more than one slot) while keeping multi-slot maps in `expanded_collection.db` (`--keep-curated-multicategory` and `--clean-expanded-multicategory` override these defaults).
To inspect multi-slot maps in either database, run `view_multicategory_maps.sql` in a database browser. I used DB Browser for SQLite.

### Catalog Data & Setup Scripts

The paths in this subsection and in the next subsection are in `catalog/`.

- `db_setup/populate.py`: Builds the split recommender databases: populates the immutable catalog database (`--db`, default `dummy.db`, holding `beatmaps`, `beatmap_variants`, `variant_predictions`, `classifier_prediction_status`) and initializes the mutable runtime database (`--app-db`, default `app.db`, holding `scores`, `played_beatmaps`, `sessions`, `oauth_tokens`, `feedback_events`, `discord_links`; pass `--no-app-db` to skip).
- `db_setup/beatmap_id_resolution.py`: Finds the real beatmap ID of each .osu file before `populate.py` inserts it.
- `db_setup/precompute_nm1-5.py`: Stores the NM1-NM5 probabilities of the fusion classifier for each NM variant in the recommender database. The default database is `dummy.db` (refer to `DB_PATH` at the top of the file).
- `changelog.json`: The changelog that the website shows at `/changelog` and that the bot shows with `/changelog`. The newest entry is first. Each entry has this format: `{"date": "2026-11-01", "title": "...", "changes": ["...", "..."]}`.
  - The Spring Boot backend (`ChangelogService`) reads this file at each request. Thus, on the server, a change shows immediately, and a restart is not necessary.
  - This is possible because `catalog/` is mounted in the backend container.

### Rebuilding the recommender database

If you want to make the database again from the .osu files, do this procedure. If not, you do not need it.
The [download link](#data) includes a complete database.

The scripts read the .osu files from `data/<Ranked|Loved>/<year>/*.osu`.
The scripts get the beatmap status and the year from the folder names.

The application does not use the new catalog database until you copy or rename it:

- For a local run, use `recommender.local.db`.
- For production, use `recommender.db`.

Because user scores and play history live in `app.db`, replacing the catalog file does not overwrite player data, and the startup cache (`<db>.jcache`) rebuilds automatically on the next boot.

Do the two steps from the project root, in this sequence:

1. `populate.py` creates the immutable catalog tables (`beatmaps`, `beatmap_variants`, `variant_predictions`, `classifier_prediction_status`) in `--db` and initializes the separate mutable runtime tables in `--app-db` (default `app.db`, idempotent; pass `--no-app-db` to leave `app.db` untouched). It inserts each osu!standard beatmap and its 20 mod variants (NM and 19 mod combinations) and calculates star rating and pp with `VersionAwareOsuCalculator` (~7 hours 30 minutes).

   ```bash
   # Check the ID resolution first. Nothing is written to a database.
   python -m catalog.db_setup.populate --resolve-only --seed-db catalog/dummy.db

   # Populate a fresh catalog database and initialize app.db alongside it
   python -m catalog.db_setup.populate --db catalog/fresh.db --app-db catalog/app.db --seed-db catalog/dummy.db

   # Rebuild only the catalog database without touching app.db
   python -m catalog.db_setup.populate --db catalog/fresh.db --no-app-db --seed-db catalog/dummy.db
   ```

   Without `--seed-db`, the ID resolution sends approximately 22,000 API requests at approximately 1 request each second.
   This adds approximately 6 hours before the difficulty calculation starts.
   The API requests need `OSU_CLIENT_ID` and `OSU_CLIENT_SECRET` in `.env`.

   The script keeps the API responses in `db_setup/populate_logs/api_lookup_cache.json`.
   If the run stops, run the same command again. The script continues from the last request.
   You can also run `--resolve-only` first, without `--seed-db`. This sends all the requests. Then, examine the log before you start the full run.

   Before the difficulty calculation, the script finds the real beatmap ID of each file.
   The `BeatmapID` in the file is not always correct:
   - Files before format v10 do not have it.
   - Some files have `0` or `-1`, for example some guest difficulties.
   - Some different files have the same ID. For example, each difficulty copies the ID of the Normal difficulty.

   `beatmap_id` is the primary key. If the script inserts these IDs without a change, the files overwrite each other.
   For these files, and for files without `ApproachRate` or `BeatmapSetID`, the script uses these sources in this sequence:
   1. `db_setup/fixed_beatmap_rows.csv`: IDs, beatmapset IDs, and ARs that I corrected manually. These are for maps that the API cannot find by checksum. These values replace the ID in the file.
   2. `--seed-db`: the IDs that an existing database found for the same file contents. The script opens this database read-only. This source is optional, but without it a full run sends approximately 22,000 more API requests.
   3. The osu! API (`/beatmaps/lookup?checksum=<md5>`). The script keeps the responses in `db_setup/populate_logs/api_lookup_cache.json`, so a second run does not send the requests again.

   The script does not insert files that it cannot resolve.
   If no source gives the AR of a file, the script uses the OD, as osu! does.
   The script inserts each file in its own transaction savepoint. Thus, one bad file cannot roll back the other files of a batch.
   The file `db_setup/populate_logs/populate_<timestamp>.csv` lists each file that needed resolution, that the script skipped, or that failed.

2. `precompute_nm1-5.py` runs the classifier on each NM variant. It stores the NM1 to NM5 probabilities.
   Each value is the probability of the slot, scaled so that the five values add up to 1.
   - The script reads and writes the database in `DB_PATH` at the top of the file. Set it to the database that you filled in step 1.
   - The script reads the model files in `classifier/models/classifier/` in the repository root. `train_classifier.py` writes these files.
   - The script also reads the NM/HD/HR/DT `beatmap_variants` rows of each map.
   - `SELECTION_MODE` selects the variants to classify:
     - `"pending"`: the variants that are not classified.
     - `"failed"`: the pending variants and the variants that failed before.
     - `"all"`: all variants. Use this value after you train the model again.

### Frontend

Use Docker Compose to run the frontend. Refer to the section [Docker Commands](#docker-commands).

# Testing

Tests live inside their respective modules so every directory is self-contained:

- **Spring Boot backend** (`backend/src/test/java/`): JUnit 5 + `@SpringBootTest`
- **JDA Discord bot** (`bot/src/test/java/`): JUnit 5
- **React frontend** (`frontend/tests/`): Vitest
- **Offline Python classifier & DB setup** (`classifier/tests/` and `catalog/tests/`): pytest (`pytest.ini` discovers both)

```bash
### Java backend (57 tests) + Discord bot (16 tests), from the repository root
mvn test

### Offline Python classifier & DB setup tests, from the repository root
pip install -r requirements-dev.txt
python -m pytest

### also run the slower Python tests against the real catalog/dummy.db
python -m pytest -m slow

### frontend
cd frontend
npm install
npm test
```

The Java backend test suite covers the full Spring Boot HTTP API (`BackendIntegrationTest`), content similarity (`ContentSimilarityTest`), variant ranking (`VariantRankingTest`), scoring math & failed plays (`ScoringMathAndFailedScoresTest`), mod preferences (`ModPreferencesTest`), fuzzy search, result cache & OAuth token refresh (`SearchAndInfrastructureTest`), feedback & played-maps sync (`FeedbackAndPlayedMapsTest`), score collection & osu! API retry/rate-limit (`ScoreCollectorAndApiClientTest`), read-only catalog / WAL `app.db` / `.jcache` sidecar / changelog (`DatabaseCatalogCacheAndChangelogTest`), and frontend/backend constant contract tests (`SharedConstantsAndFrontendContractTest`).

The Java bot test suite covers option parsing, markdown/link escaping & formatting (`BotOptionsFormattingTest`, `RecommendOsuBotTest`), HTTP backend client & `/help` limits (`BotClientAndHelpTest`), and `/changelog` Discord embed limits (`BotChangelogTest`).

Some offline Python tests need files that are not in the repository: `dummy.db`, the .osu files in `catalog/data`, or `osu-tools-py`.
If these files are not available, those tests are skipped automatically.

# osu! API usage

The osu! API asks for [a maximum of 60 requests each minute](https://osu.ppy.sh/docs/). It permits some short bursts.
The API issues each user token to this application. Thus, the backend uses one request limit for all users together:

- One rate limiter serves the full JVM process (`RateLimiter.SHARED` in `backend/src/main/java/com/recommendosu/backend/osu/RateLimiter.java`).
  - It sends a maximum of 4 requests at the same time (`REQUEST_BURST`). After that, it sends one request each 1.07 seconds (approximately).
  - Thus, a 60-second period never has more than 60 requests (`REQUESTS_PER_MINUTE`).
  - All `OsuApiClient` instances share it, and low-priority background workers (`PlayedMapsSyncWorker`, `FeedbackService`) wait for a full bucket and 2 seconds of foreground idle time before consuming a token.
- A score refresh is 4 requests. These are 2 pages of 100 top plays and 2 pages of 100 recent plays.
  - The backend fetches the top list and the recent list concurrently on Java 25 virtual threads (`ScoreCollector.fetchPlayerScores`).
  - Thus, a refresh takes approximately one round trip for each page, not 4 round trips and 3.3 seconds of interval.
  - With 300 ms for each request, this is approximately 0.6 seconds, not 4.5 seconds.
- The backend does not refresh scores that are new.
  - If the scores of a player had a successful refresh in the last 2 minutes, the next recommendation uses them again. The interval is `SCORE_REFRESH_INTERVAL_SEC` in `ScoreCollector.java`.
  - For example, a player changes a setting and starts the recommendation again.
  - The recommendations include a map that the player played in these 2 minutes, until the next refresh.

The rate limiter and the refresh times are in the memory of the backend.
This is satisfactory because production runs one Spring Boot JVM process.
With more replicas, each one gets its own limit of 60 requests each minute; moving this state to a shared store (such as Redis) would then be required.

# Feedback

The website logs what a logged-in player does with a recommendation. The Discord bot does not log feedback.
Each event is one row of `feedback_events` in `app.db` (`APP_DB_PATH`).

- `details`: the player clicked the row.
- `preview`: the audio preview started.
- `open`: the player opened the osu! page of the map.

A background daemon thread (`FeedbackService`) then finds out whether the player played the map in the 7 days after the event.
It reads the scores that the backend stored. Failed plays count as plays.
The thread also fetches the recent scores of the player one time, approximately 20 hours after an event.
If you do not want the thread, set `FEEDBACK_CHECK=0` (or `false`).

The columns show the result:

- `played_at` is set: the player played the map. `played_mods` and `played_rank` describe the first play.
- `played_at` is NULL and `checked_at` is set: the player did not play the map before `checked_at`.
- `played_at` is NULL and `checked_at` is NULL: the result is not known. Do not count this event as "not played".

This query shows the result of each event type:

```sql
SELECT event_type, COUNT(*) AS events, COUNT(played_at) AS played,
       SUM(played_at IS NULL AND checked_at IS NOT NULL) AS not_played
FROM feedback_events
GROUP BY event_type;
```

# Logging

The Spring Boot backend writes its logs via SLF4J / Logback (configured in `backend/src/main/resources/application.yml`).
To change the quantity of log messages, set `LOG_LEVEL`. The default value is `INFO`.

In production (`compose.production.yml`), the backend also writes rotating logs to `logs/backend.log` in the repository folder (`LOG_FILE=/app/logs/backend.log`).
The local stack writes logs only to stdout (`docker compose logs`).

When the log file reaches 10 MB, Logback rotates it and keeps up to 5 archived files.
To write to a file outside Docker Compose, set `LOG_FILE` to a path.

# Docker Commands

This section gives some Docker commands.

Each stack needs a long `docker compose` prefix: the project name and two compose files.
These two shell functions hold the prefixes, so that the commands below show only what changes.
Run them in your shell from the repository root before you use the commands. They work in bash and zsh.

```bash
# The local stack. The local compose file runs the containers as your user.
dc_local() { HOST_UID=$(id -u) HOST_GID=$(id -g) docker compose -p recommendosu-local -f compose.yml -f compose.local.yml "$@"; }

# The production stack.
dc_prod() { docker compose -p recommendosu-prod -f compose.yml -f compose.production.yml "$@"; }
```

The functions stay only for the current shell session.
To keep them, add the two lines to your `~/.bashrc` or `~/.zshrc`.

### Local and dev Discord bot

The local stack also runs a dev Discord bot. This bot is a second Discord application. It is different from the deployed bot:

- It has its own token.
- Its commands are only in your test server.
- It is stateless: its `/link` data is stored in the local backend's `app.local.db`.
- It sends requests to the local backend.

To set up the dev bot, do these steps:

1. In the [Discord developer portal](https://discord.com/developers/applications), make a new application (for example, "recommendosu dev"). Copy its token from Bot -> Reset Token.
2. Add the bot to your test server. Use OAuth2 -> URL Generator, with the scopes `bot` and `applications.commands`.
3. In `.env`, set `DEV_DISCORD_TOKEN` to the token of the bot.
4. In `.env`, set `DEV_BOT_GUILD_ID` to the ID of the test server. To get the ID, turn on Developer Mode, right-click the server, and select Copy Server ID. The commands in this server update immediately.

If `DEV_DISCORD_TOKEN` is not set, all other services start. The dev bot cannot log in, and it stops.
The links of the dev bot go to the live website. These links are the "full list at recommendosu.com" footer and the link of `/changelog`.

```bash
### everything, website and dev bot
dc_local --profile bot up --build -d

### rebuild/recreate nginx first
dc_local build nginx && dc_local up -d --no-deps nginx

### rebuild/recreate frontend and backend without touching nginx
dc_local build frontend backend && dc_local up -d --no-deps frontend backend

### start or rebuild only the dev bot, without touching the website
dc_local --profile bot up --build -d --no-deps bot

### soft shutdown and restart to test nginx-only page
dc_local stop frontend backend
dc_local start frontend backend

### logs (add bot, backend, ... at the end for one service)
dc_local --profile bot logs -f

### full shutdown, website and dev bot
dc_local --profile bot down
```

### Production and Discord bot

The Discord bot (`bot/`) is in the `bot` compose profile. Commands without `--profile bot` do not change the bot.

The bot sends requests to the backend through the compose network. Thus, it must run in the same project as the website (`-p recommendosu-prod`).
Without `-p`, Compose starts a different project with a second backend.

The bot needs `DISCORD_TOKEN` and `BOT_API_KEY` in `.env` (refer to `.env.example`).
The backend also reads `BOT_API_KEY`. Thus, restart the backend after you set it.

The commands of the bot are registered in each server that has the bot.
A change to the commands can take approximately one hour to show.
The bot container is stateless; `/link` data is stored in the backend's `app.db` (`discord_links` table).

The local stack never uses `DISCORD_TOKEN`. Its bot logs in with `DEV_DISCORD_TOKEN` (refer to [Local and dev Discord bot](#local-and-dev-discord-bot)).
If two bots log in with the same token, both bots reply to each command.

```bash
### everything, website and bot
dc_prod --profile bot up --build -d

### website only, without touching the bot
dc_prod up --build -d

### rebuild/recreate nginx first
dc_prod build nginx && dc_prod up -d --no-deps nginx

### rebuild/recreate frontend and backend without touching nginx
dc_prod build frontend backend && dc_prod up -d --no-deps frontend backend

### start or rebuild the bot, without touching the website
dc_prod --profile bot build bot && dc_prod --profile bot up -d --no-deps bot

### rebuild/recreate the backend and the bot (after changing BotController.java or shared/)
dc_prod --profile bot build backend bot && dc_prod --profile bot up -d --no-deps backend bot

### soft shutdown and restart to test nginx-only page
dc_prod stop frontend backend
dc_prod start frontend backend

### stop and start the bot only
dc_prod --profile bot stop bot
dc_prod --profile bot start bot

### frontend, backend, and nginx logs
dc_prod logs -f

### frontend, backend, nginx, and Discord bot logs
dc_prod --profile bot logs -f

### only Discord bot logs
dc_prod --profile bot logs -f bot

### full shutdown, website only
dc_prod down

### full shutdown, website and bot
dc_prod --profile bot down
```

### Clearing Cache

```
docker builder du
docker builder prune -a
docker builder du
docker system df
```

# Tips

If you change the code and the login does not work, examine `OSU_REDIRECT_URI` in `.env.local` or `.env.production`.
Make sure that this value is also in your OAuth application:

![Example](./oauth-example.png)

[SQLite to ER Diagram](https://sqltoerdiagram.com/sqlite/) made the following diagrams.

This is the recommender's immutable state database schema.

![Schema](./immutable-states.png)

This is the recommender's mutable state database schema.

![Schema](./mutable-states.png)

This is the classifier's database schema.

![Schema](./classifier_schema.png)
