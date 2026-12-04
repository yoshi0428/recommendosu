# recommendosu

This document is not complete. When I have time, I add to it. [recommendosu.com](https://recommendosu.com/) runs on a VPS.

To add the Discord bot to your server, use this [link](https://discord.com/oauth2/authorize?client_id=1561877569727369296).

The project has a Discord server. To join it, use this [link](https://discord.gg/Dh4TzKGGB7).

The recommender gets your top plays and recent plays with your osu! API token.
It compares each ranked map and loved map (approximately 155,000) with each of these plays.
Each map keeps only its highest similarity to one of your plays.

The catalog database (`recommender.db`) stores each map as NM plus 19 mod combinations (approximately 3.1 million variants in total) and is opened strictly read-only at runtime.
All mutable state (player scores, full play history, OAuth sessions/tokens, feedback events, and Discord `/link` records) lives in a separate small SQLite database (`app.db`, configured with `APP_DB_PATH`).
The recommender applies your difficulty range and your filters first, so a typical request scores approximately 150,000-210,000 variants.

At startup, the backend memory-maps the variant columns and search index from a sidecar cache (`<db>.cache/`), booting in under a second (rebuilt automatically whenever `recommender.db` changes).
On the server, a typical request takes approximately 0.5-0.6 seconds, and the worst-case request (`max_stars = inf`, all mod combinations, ~3 million variants) takes approximately 1.2-1.4 seconds.
These times do not include the requests to the osu! API (refer to [osu! API usage](#osu-api-usage)).

The frontend gets the first 1,000 recommendations immediately. When you scroll, it gets the remaining recommendations.
For the measurement procedure and architecture details, refer to [PERFORMANCE.md](PERFORMANCE.md).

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
I used the GPU only to train the classifier. The classifier sorts maps into the tournament categories NM1 to NM5.
I calculated the classifier predictions for the ranked beatmaps from 2007 to 2026 before deployment.
The predictions are in `beatmap_recommender/recommender.local.db`. The file `beatmap_recommender/recommender.db` has the same data.

```
OS - Fedora 44
IDE - PyCharm, with the miniconda distribution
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

The code needs these Python libraries:

```
fastapi
httpx
numpy
pandas
scikit-learn
osu-tools-py
pydantic
python-dotenv
pytest
torch
tqdm
uvicorn[standard]
discord.py
```

# Running the code

This section lists the entry points.
Each subsection names the folder that its file paths start from.
Run all commands from the repository root.

### Beatmap Classifier

The paths in this subsection are in `beatmap_classifier/`.

- `dot_osu_extract/downloader_backoff.py`: Downloads the .osu files of the beatmap IDs in a .txt file from osu.direct. If a download fails, the script waits for an exponentially longer time before it tries again.
  - Give it a .txt file, or a folder to download all of its .txt files.
  - Each list goes to a subfolder of `outputs/` with the name of its list folder: `tournament/NM1.txt` goes to `outputs/tournament/NM1/`, `general/aim.txt` to `outputs/general/aim/`, and `expanded_collection/NM1.txt` to `outputs/expanded_collection/NM1/`. Thus, lists from different folders do not share an output folder.
- `classifier_db_setup/populate.py`: Fills a classifier database from the .osu files in `data/<SLOT>/`. The default database is `expanded_collection.db`. The options are `--db`, `--data-dir`, and `--keep-multicategory`. Use `--keep-multicategory` to keep the maps that are in more than one slot. `train_fusion.py` needs them. The command is `PYTHONPATH=. python beatmap_classifier/classifier_db_setup/populate.py --keep-multicategory`.
- `dot_osu_extract/osucollector_scraper.py`: Gets the tournament-slot collections from osu!collector. It sorts their beatmap IDs into one list for each slot, in `dot_osu_extract/expanded_collection/<SLOT>.txt`. These maps are the training data of the current model.
  - It keeps the collection JSON and a manifest (slot, skill, beatmapset ID and checksum of each map) in `dot_osu_extract/outputs/expanded_collection_cache/`.
  - To download the .osu files, use `downloader_backoff.py expanded_collection`. To make a classifier database from them, use `populate.py --data-dir dot_osu_extract/outputs/expanded_collection`.
- `train_fusion.py`: Trains the fusion classifier that the website uses, and saves it in `models/fusion/`. The command is `python -m beatmap_classifier.train_fusion`. By default, it reads `expanded_collection.db` and `data/`. `--db` and `--osu-dir` select others.
  - One network reads the hit objects of each map from the .osu file (21 channels for each object). It also reads the NM/HD/HR/DT stats and the movement features of the map.
  - The network gives a different probability to each of NM1 to NM5, because a map can be in more than one slot.
  - The training keeps an exponential moving average of the weights.
  - The training makes one model for each fold. The folds keep all difficulties of a beatmapset together. The prediction is the average of the 5 models.
- `classify_beatmap.py`: Shows the prediction probabilities for the beatmap IDs that you type.
- `classifier/inference.py`: Runs the trained model on one beatmap. `classify_beatmap.py` and `precompute_nm1-5.py` use it.
  - `classifier/fusion.py` contains the model: the input parser, the network, and the training.
  - `classifier/training_data.py` loads a classifier database for `train_fusion.py`.

#### The fusion network

```mermaid
flowchart TD
    osu[".osu file"] --> rich["rich_sequence()<br/>objects × 21 channels (max 4096)"]
    variants["beatmap_variants rows<br/>NM / HD / HR / DT"] --> tab["tabular_row()<br/>48 stats + 12 movement features"]
    osu --> vectors["parser vectors"] --> tab

    subgraph seq["Sequence branch"]
        rich --> stem["Conv1d 21→32, kernel 7<br/>BatchNorm + ReLU"]
        stem --> r1["ResBlock 32→32"] --> p1["MaxPool ×2"]
        p1 --> r2["ResBlock 32→64"] --> p2["MaxPool ×2"]
        p2 --> r3["ResBlock 64→128"]
        r3 --> pool["Masked pooling<br/>mean ‖ max ‖ std → 384"]
    end

    subgraph stats["Stats branch"]
        tab --> mlp["Linear 60→128<br/>ReLU + Dropout 0.1"]
    end

    pool --> cat["Concatenate → 512"]
    mlp --> cat
    cat --> h1["Linear 512→128<br/>ReLU + Dropout 0.3"]
    h1 --> h2["Linear 128→5<br/>logits NM1-NM5"]
    h2 --> sig["Sigmoid per slot"]
    sig --> avg["Average of the 5 fold models"]
    avg --> norm["Scaled to sum to 1<br/>→ variant_predictions"]
```

Each ResBlock has two kernel-5 convolutions with BatchNorm, ReLU, dropout 0.1, and a skip connection.
A mask keeps the padding out of each layer and out of the pooling.
The network has approximately 254,000 parameters.

The training uses these items:

- A binary cross-entropy for each slot, because a map can be in more than one slot.
- Random horizontal flips and vertical flips of the maps.
- An exponential moving average of the weights (decay 0.999). The training checks and saves this average.

The parser stores all vector channels, including `speed_change` and `time_diff_change`. Thus, the training reads them directly from the database.
The training and the prediction divide `time_diff` and `time_diff_change` by the same `max_time_diff`.
This value is in `models/fusion/fusion_config.json`. Thus, the training and the prediction always make the same inputs.
The test `tests/test_classifier_features.py` in the repository root makes sure that the inputs are the same.

When `populate.py` is complete, it runs `clean_multicategory_maps.sql`.
This script removes the maps that are in more than one tournament slot.
The option `--keep-multicategory` stops this step.
To see these maps before they are removed, run `view_multicategory_maps.sql` in a database browser. I used DB Browser for SQLite.

### Beatmap Recommender

The paths in this subsection and in the next subsection are in `beatmap_recommender/`.

- `data/extract_osu.py`: Extracts the .osu files from directories of .osz archives.
- `recommender_db_setup/populate.py`: Fills the recommender catalog database. The default database is `dummy.db` (refer to `--db`). This is a different script from the classifier script, because the recommender needs the beatmapset IDs and does not need the CNN vectors.
- `recommender_db_setup/beatmap_id_resolution.py`: Finds the real beatmap ID of each .osu file before `populate.py` inserts it.
- `recommender_db_setup/precompute_nm1-5.py`: Stores the NM1-NM5 probabilities of the fusion classifier for each NM variant in the recommender database. The default database is `dummy.db` (refer to `DB_PATH` at the top of the file).
- `demo_recommender.py`: CLI demo for a single player (`PYTHONPATH=. python -m beatmap_recommender.demo_recommender`).
- `migrate_to_app_db.py`: One-time idempotent migration script that copies legacy `auth.db`, `feedback.db`, `bot/data/links.db`, and user tables from `recommender.db` into `app.db` (`PYTHONPATH=. python -m beatmap_recommender.migrate_to_app_db`).
- `core/variant_table.py`: Columnar variant table and sidecar disk cache (`*.db.cache/`). Pre-build offline with `PYTHONPATH=. python -m beatmap_recommender.core.variant_table --db beatmap_recommender/recommender.db`.
- `routes/` & `auth/store.py`: FastAPI routers (`recommend.py`, `bot.py`, `auth.py`, `schemas.py`) and unified auth storage backed by `app.db`.
- `changelog.json`: The changelog that the website shows at `/changelog` and that the bot shows with `/changelog`. The newest entry is first. Each entry has this format: `{"date": "2026-11-01", "title": "...", "changes": ["...", "..."]}`.
  - The backend reads this file at each request. Thus, on the server, a change shows immediately, and a restart is not necessary.
  - This is possible because `beatmap_recommender/` is mounted in the backend container.
- `recommender.py`: The recommender orchestration of the backend.
- `benchmarks/profile_recommender.py` and `benchmarks/snapshot_recommender.py`: Measure the time of the recommender, and make sure that a change does not change its output. Refer to [PERFORMANCE.md](PERFORMANCE.md).

### Rebuilding the recommender database

If you want to make the database again from the .osu files, do this procedure. If not, you do not need it.
The [download link](#data) includes a complete database.

The scripts read the .osu files from `data/<Ranked|Loved>/<year>/*.osu`.
The scripts get the beatmap status and the year from the folder names.

The application does not use the new catalog database until you copy or rename it:

- For a local run, use `recommender.local.db`.
- For production, use `recommender.db`.

Because user scores and play history live in `app.db`, replacing the catalog file does not overwrite player data, and the startup cache (`<db>.cache/`) rebuilds automatically on the next boot.

Do the two steps from the project root, in this sequence:

1. `populate.py` makes the tables. It inserts each osu!standard beatmap and its 20 mod variants (NM and 19 mod combinations).
   It calculates the star rating and the pp with `VersionAwareOsuCalculator`. This step takes approximately 7 hours 30 minutes.

   ```bash
   # Check the ID resolution first. Nothing is written to a database.
   python -m beatmap_recommender.recommender_db_setup.populate --resolve-only --seed-db beatmap_recommender/dummy.db

   # Populate a fresh database
   python -m beatmap_recommender.recommender_db_setup.populate --db beatmap_recommender/fresh.db --seed-db beatmap_recommender/dummy.db

   # No existing database to seed from: every unresolved file goes through the osu! API
   python -m beatmap_recommender.recommender_db_setup.populate --db beatmap_recommender/fresh.db
   ```

   Without `--seed-db`, the ID resolution sends approximately 22,000 API requests at approximately 1 request each second.
   This adds approximately 6 hours before the difficulty calculation starts.
   The API requests need `OSU_CLIENT_ID` and `OSU_CLIENT_SECRET` in `.env`.

   The script keeps the API responses in `recommender_db_setup/populate_logs/api_lookup_cache.json`.
   If the run stops, run the same command again. The script continues from the last request.
   You can also run `--resolve-only` first, without `--seed-db`. This sends all the requests. Then, examine the log before you start the full run.

   Before the difficulty calculation, the script finds the real beatmap ID of each file.
   The `BeatmapID` in the file is not always correct:
   - Files before format v10 do not have it.
   - Some files have `0` or `-1`, for example some guest difficulties.
   - Some different files have the same ID. For example, each difficulty copies the ID of the Normal difficulty.

   `beatmap_id` is the primary key. If the script inserts these IDs without a change, the files overwrite each other.
   For these files, and for files without `ApproachRate` or `BeatmapSetID`, the script uses these sources in this sequence:
   1. `recommender_db_setup/fixed_beatmap_rows.csv`: IDs, beatmapset IDs, and ARs that I corrected manually. These are for maps that the API cannot find by checksum. These values replace the ID in the file.
   2. `--seed-db`: the IDs that an existing database found for the same file contents. The script opens this database read-only. This source is optional, but without it a full run sends approximately 22,000 more API requests.
   3. The osu! API (`/beatmaps/lookup?checksum=<md5>`). The script keeps the responses in `recommender_db_setup/populate_logs/api_lookup_cache.json`, so a second run does not send the requests again.

   The script does not insert files that it cannot resolve.
   If no source gives the AR of a file, the script uses the OD, as osu! does.
   The script inserts each file in its own transaction savepoint. Thus, one bad file cannot roll back the other files of a batch.
   The file `recommender_db_setup/populate_logs/populate_<timestamp>.csv` lists each file that needed resolution, that the script skipped, or that failed.

2. `precompute_nm1-5.py` runs the fusion classifier on each NM variant. It stores the NM1 to NM5 probabilities.
   Each value is the probability of the slot, scaled so that the five values add up to 1.
   If a GPU is available, the script uses it.
   - The script reads and writes the database in `DB_PATH` at the top of the file. Set it to the database that you filled in step 1.
   - The script reads the model files in `beatmap_classifier/models/fusion/` in the repository root. `train_fusion.py` writes these files.
   - The script also reads the NM/HD/HR/DT `beatmap_variants` rows of each map.
   - `SELECTION_MODE` selects the variants to classify:
     - `"pending"`: the variants that are not classified.
     - `"failed"`: the pending variants and the variants that failed before.
     - `"all"`: all variants. Use this value after you train the model again.

### Frontend

Use Docker Compose to run the frontend. Refer to the section Docker Commands.

# Testing

The backend tests use pytest. The frontend tests use Vitest.
The two test suites are in `tests/`. The frontend tests are in `tests/frontend/`.

```
### backend, from the repository root
pip install -r requirements-dev.txt
python -m pytest

### also run the slower tests against the real beatmap_recommender/dummy.db
python -m pytest -m slow

### frontend
cd frontend
npm install
npm test
```

Some tests need files that are not in the repository: `dummy.db`, the .osu files in `beatmap_recommender/data`, or osu-tools-py.
If these files are not available, these tests do not run.

### A note on how the tests were written

[Claude Code](https://claude.com/claude-code), the AI coding assistant of Anthropic, gave much help with the tests of this project.
I knew the general concepts of software tests, but I had not written many tests.
Claude Code wrote these items:

- The backend test suite and the frontend test suite.
- The test configuration.
- The comments that explain each test technique where the tests use it.

# osu! API usage

The osu! API asks for [a maximum of 60 requests each minute](https://osu.ppy.sh/docs/). It permits some short bursts.
The API issues each user token to this application. Thus, the backend uses one request limit for all users together:

- One rate limiter serves the full process (`RateLimiter` in `beatmap_recommender/api/osu_api_client.py`).
  - It sends a maximum of 4 requests at the same time (`REQUEST_BURST`). After that, it sends one request each 1.07 seconds (approximately).
  - Thus, a 60-second period never has more than 60 requests (`REQUESTS_PER_MINUTE`).
  - All `OsuAPIClient` objects use it, including the database setup scripts.
- A score refresh is 4 requests. These are 2 pages of 100 top plays and 2 pages of 100 recent plays.
  - The backend gets the top list and the recent list at the same time.
  - Thus, a refresh takes approximately one round trip for each page, not 4 round trips and 3.3 seconds of interval.
  - With 300 ms for each request, this is approximately 0.6 seconds, not 4.5 seconds.
- The backend does not refresh scores that are new.
  - If the scores of a player had a successful refresh in the last 2 minutes, the next recommendation uses them again. The interval is `SCORE_REFRESH_INTERVAL` in `score_collector.py`.
  - For example, a player changes a setting and starts the recommendation again.
  - The recommendations include a map that the player played in these 2 minutes, until the next refresh.

The rate limiter and the refresh times are in the memory of the backend.
This is satisfactory because production runs only one uvicorn process.
With more workers or replicas, each one gets its own limit of 60 requests each minute.
Then, this data must move to a shared location, for example Redis.

# Feedback

The website logs what a logged-in player does with a recommendation. The Discord bot does not log feedback.
Each event is one row of `feedback_events` in `app.db` (`APP_DB_PATH`).

- `details`: the player clicked the row.
- `preview`: the audio preview started.
- `open`: the player opened the osu! page of the map.

A background thread then finds out whether the player played the map in the 7 days after the event.
It reads the scores that the backend stored. Failed plays count as plays.
The thread also fetches the recent scores of the player one time, approximately 20 hours after an event.
If you do not want the thread, set `FEEDBACK_CHECK=0`.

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

The backend writes its logs with the Python `logging` module.
To change the quantity of log messages, set `LOG_LEVEL`. The default value is `INFO`.
`LOG_LEVEL=DEBUG` also writes the full recommendation configuration and the 10 best results of each request.

In production (`compose.production.yml`), the backend also writes the logs to `logs/backend.log` in the repository folder.
These logs include the startup messages of uvicorn and one line for each request.
The local stack writes the logs only to stdout (`docker compose logs`).

When the file is 10 MB, the backend starts a new file. It keeps 5 old files (`backend.log.1` to `backend.log.5`).
To get the same file outside Docker Compose, set `LOG_FILE` to a path.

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

The local stack never uses `DISCORD_TOKEN`. Its bot logs in with `DEV_DISCORD_TOKEN` (refer to Local and dev Discord bot).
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

### rebuild/recreate the backend and the bot (after changing the bot endpoints in routes/bot.py)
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

This is the recommender + auth + bot database schema.

![Schema](./recommender_schema.png)

This is the classifier database schema.

![Schema](./classifier_schema.png)