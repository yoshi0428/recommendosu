# Changelog

## 2026-12-29: graveyard/unranked maps, date filters, faster 10x-ready backend, and scoring tweaks

<!-- discord
- Added Qualified, Pending, WIP, and Graveyard beatmaps to the pool ([TBD] beatmaps total) with multi-select status filters on both the website and Discord bot.
- Replaced the year-only filter with full `YYYY-MM-DD` date ranges.
- Adjusted default scoring weights (`mod_preference` 0.05 to 0.10, `difficulty` 0.25 to 0.20) after evaluating the recommender on production data, and retrained the NM1-5 classifier on `rosu-pp-py`.
- Rebuilt the backend cache/search engine and frontend virtualizer to handle 10x larger catalogs smoothly.
-->

The first full pass of the new ingestion pipeline is finally done. The mappool now covers Ranked, Loved, Qualified, Pending, WIP, and Graveyard beatmaps, growing from 155,168 beatmaps to [TBD] beatmaps ([TBD] mod variants).

The updated dataset and anonymized `app.db` snapshot are available on [Google Drive](https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0).

### Multi-status and date range filters

You can now mix and match any combination of statuses (`Ranked`, `Loved`, `Qualified`, `Pending`, `WIP`, `Graveyard`) instead of picking a single dropdown option. Both the website and the Discord bot (`/rec`) support multi-select status filters. The old year-only filter has also been replaced with full `YYYY-MM-DD` start and end dates.

### Scoring weight tweak and retrained classifier

Using production telemetry and an offline temporal holdout across real player histories stored on the site, I evaluated the default scoring weights and automatic star rating window. Bumping `mod_preference` from `0.05` to `0.10` (and adjusting `difficulty` from `0.25` to `0.20`, leaving `content` at `0.50` and `classifier` at `0.20`) consistently improved ranking quality across players. Widening the automatic star rating window actually hurt it, so the star window stays at `1.00x std`.

The NM1-5 classifier was also retrained on stats computed with [rosu-pp-py](https://github.com/MaxOhn/rosu-pp-py) (`lazer=True`) so its training features match the new catalog pipeline directly.

### Richer website changelog

This page now reads from a single Markdown file (`catalog/changelog.md`) instead of a flat JSON list. Entries can use subsections, tables, and longer notes here while `/changelog` on Discord still gets short summaries.

### Technical notes

Going from ~155k beatmaps to [TBD] (~10x larger) meant the previous ingestion scripts, backend memory layout, and frontend table would not hold up on the 4 vCPU / 8 GB VPS. Most of the work in this update went into scaling every layer to that pool size.

#### Unified 3-stage ingestion pipeline

The old `catalog/` scripts are replaced by a 3-stage pipeline: API Status Sync, direct `.osu` streaming Fetch, and incremental SQLite Build + Classification.

- Zstd shards + `ingest_state.db`: storing ~1.5M+ loose `.osu` files on disk wrecks inode counts and makes rebuilds I/O-bound. Stage 2 packs `.osu` files into zstd-compressed shards tracked by a resumable SQLite state database (`ingest_state.db`), and Stage 3 streams through those shards sequentially.
- `rosu-pp-py` (`lazer=True`): stat calculation moved from `osu-tools-py` to Rust-backed `rosu-pp-py`. This drops the .NET runtime dependency, avoids old `.osu` version edge cases, and runs fast enough to compute ~30M variants on a desktop CPU.
- Normalized schema + incremental updates: `beatmap_variants` no longer duplicates beatmap-level metadata 20 times per map. Stage 3 can also recompute only newly fetched or status-changed beatmaps during future monthly runs.
- Direct classifier workflow: the intermediate `classifier/db_setup` database step is gone. Training reads directly from the slot `.osu` folders, and Stage 3 runs in-memory batch inference straight into `recommender.db`.

#### Backend memory layout and hot path (Spring Boot 4.2 + Java 25, JDA 6)

- Compact Structure-of-Arrays catalog (~25.4 B/variant): eliminated per-variant `beatmapCodes` using uniform 20-variant stride, moved Flashlight PP into a sparse structure, dictionary-encoded repeated strings into a flat UTF-8 slab, replaced boxed lookup maps with an open-addressed primitive `IntIntMap`, and moved mod stat scaling on demand.
- `.jcache` v6 sidecar: uses parallel `MemorySegment` reads under `Arena.ofShared()` and a 64 KB streaming writer. On the 155k-map pool, this shrinks the sidecar from 258 MB down to 107 MB.
- Similarity and ranking: filters pre-mask at the beatmap level before touching variants. Content similarity scores against an L1-resident `SeedSoA` (`float[10][S]`) in 4,096-beatmap parallel AVX2 chunks, with zero-allocation single-variant scoring. Final ranking sorts candidates using IEEE-754 bit-packed `long[]` `parallelSort` (8 B/row), packing score bits and row index into one primitive `long` to avoid object allocation.
- Fuzzy search: rewritten onto a flat CSR inverted index with 64-bit character bitmask pruning and zero-allocation rolling-row Damerau-Levenshtein.
- Caching and concurrency: replaced per-request result storage with a 512 MB global LRU `ResultCache` that switches from eager (24 B/row) to lazy per-row scoring (4 B/row) on huge result sets. Enabled `-XX:+UseCompactObjectHeaders` alongside ZGC and Virtual Threads, and kept osu! API score refreshes outside the compute semaphore (`clamp(CPUs/2, 1, 2)`) with cooperative cancellation.

Measured on desktop (155k-map pool, excluding osu! API refreshes) and a 10x synthetic catalog (`31.0M` variants pinned to 4 vCPUs):

| Metric | 155k maps (prev `.jcache` v4) | 155k maps (`.jcache` v6) | 10x pool (`31M` variants, 4 vCPU) |
|---|---:|---:|---:|
| `.jcache` size on disk | 258 MB | 107 MB | 1,068 MB |
| Warm cache load | ~0.09-0.24s | ~0.05s | 0.25s |
| Typical ALL query | ~55-60 ms | 45.1 ms | 273.0 ms |
| Fuzzy search (`"freedm"`) | ~13 ms | 5.3 ms | 28.0 ms |
| Worst-case `min_stars=0` | ~195 ms | 162.1 ms | 2,080.7 ms |

#### Recommender evaluation (telemetry + temporal holdout)

To check whether weight and filter changes actually help, I added `RecommenderEvaluator` in the backend (running the exact production scoring engine offline) and a Polars evaluation notebook (`catalog/recommender_evaluation.ipynb`). I also added `catalog/censor_app_db.py` to strip OAuth tokens from `app.db` so the anonymized snapshot can be published on [Google Drive](https://drive.google.com/drive/folders/18nN9ndIKrnCCmfb1NyfjgoRwFgJCklU0).

The offline tests use `NDCG@100` (Normalized Discounted Cumulative Gain at 100). It measures how well a player's unseen future top plays appear near the top of their first 100 recommendations on a 0 to 1 scale, where hitting rank #1 counts much more than rank #90. `ExNDCG@100` is the stricter version that requires matching both the beatmap and the exact mod combination.

- Online telemetry (39 logged-in users, 679 checked opens over 35 days): 50.5% of opened maps were played within 7 days (median 2.9 minutes after opening, 84.0% exact mod match). A player-clustered logistic regression confirmed that `final_score` predicts play conversion even after controlling for list position (`OR = 1.92` per `+0.10` score, `p = 7.2e-5`).
- Offline 80/20 temporal holdout (107 players, 15,039 older train plays to 3,554 unseen future top plays): the full hybrid beats random ranking by ~52x on `NDCG@100` (`0.0572` vs `0.0011`) and beats every standalone signal by 3x to 6x.
- Mod weight bump (paired sign tests across all 107 players): shifting `0.05` weight from `difficulty` to `mod_preference` (`0.05` to `0.10`) improved `NDCG@100` (`38W/19L`, `p = 0.0164`) and `ExNDCG@100` (`37W/14L`, `p = 0.0018`).
- Auto star rating window: widening from `1.00x std` to `1.50x std` or `Unbounded` lost on three times as many players as it helped (`10W/30L`, `p = 0.0022`) while inflating candidate pools and latency. Keeping `1.00x std` as default gave better precision and speed.

#### Frontend O(1) virtualizer and bounded paging

Browsers cap CSS element heights around 16M-33M px depending on the engine, which breaks standard DOM-spacer virtualizers past a few hundred thousand rows. I replaced `@tanstack/react-virtual` with a custom O(1) fixed-height virtualizer and `VirtualScrollbar` that maps scroll position directly to virtual row indices (verified up to 10M rows with a Playwright benchmark). `useRecommendationResults` now evicts distant pages past `MAX_CACHED_PAGES` and cancels out-of-window fetches during fast scrolling. Filters, URL params, and saved presets also share a single schema in `filters.ts`.

#### Notebooks and docs

Full architecture and benchmark write-ups are now split into [DESIGN.md](https://github.com/yoshi0428/recommendosu/blob/main/docs/DESIGN.md) and [PERFORMANCE.md](https://github.com/yoshi0428/recommendosu/blob/main/docs/PERFORMANCE.md). All four analysis notebooks run on Polars and include a Google Colab bootstrap cell (`catalog/colab_bootstrap.py`) that pulls only the required dataset slices from Google Drive via HTTP Range requests:

- Catalog EDA: [catalog_analysis.ipynb](https://github.com/yoshi0428/recommendosu/blob/main/catalog/catalog_analysis.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/main/catalog/catalog_analysis.ipynb))
- Recommender evaluation: [recommender_evaluation.ipynb](https://github.com/yoshi0428/recommendosu/blob/main/catalog/recommender_evaluation.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/main/catalog/recommender_evaluation.ipynb))
- Tournament dataset EDA: [dataset_analysis.ipynb](https://github.com/yoshi0428/recommendosu/blob/main/classifier/dataset_analysis.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/main/classifier/dataset_analysis.ipynb))
- Classifier evaluation: [model_evaluation.ipynb](https://github.com/yoshi0428/recommendosu/blob/main/classifier/model_evaluation.ipynb) ([Open in Colab](https://colab.research.google.com/github/yoshi0428/recommendosu/blob/main/classifier/model_evaluation.ipynb))

If you read the notebooks in Google Colab on a wide monitor, Colab caps Markdown text cells to ~60em and ignores CSS injected from inside the notebook. To let text sections use the full width, add this rule in the Stylus browser extension for `colab.research.google.com`:

```css
:root {
  --colab-text-max-width: none; /* or e.g. 1400px / 90% */
}

.markdown,
.markdown-google-sans,
.markdown-google-sans p,
.markdown-google-sans li,
.markdown-google-sans ul,
.markdown-google-sans ol,
.markdown-google-sans blockquote,
.markdown-google-sans pre,
.markdown-google-sans table,
.cell.text .main-content,
.textcell_render {
  max-width: var(--colab-text-max-width) !important;
}
```

## 2026-12-27: delayed December 2026 maps

<!-- discord
- Heads up: December's map update is delayed while a new 3-stage ingestion pipeline runs its first full pass (~10-15 days).
- This pass adds graveyard, pending, WIP, and qualified beatmaps to the pool while refreshing ranked and loved maps.
- Check out [rosu-pp-py](https://github.com/MaxOhn/rosu-pp-py) if you need a fast osu! difficulty/pp calculator.
-->

This is just a heads up changelog on December's beatmap update. I am currently running a program that needs around 10-15 days to finish its first pass, which will bring graveyard, pending, WIP, and qualified beatmaps into the recommender's mappool. It also has the nice side effect of updating the ranked and loved beatmaps in the same pass :).

Merry Christmas (ik im off by 2 days lol), and hoping for another good grad school semester like Fall 2026!

### Technical notes

The program is a unified beatmap ingestion pipeline that makes updating the mappool much easier compared to the older Python scripts in `catalog/` at commit `f86622a`. It runs in 3 stages:

1. Status Sync
2. Fetch
3. Database Build + Classification

Future passes should take much less time, since most beatmaps will already be in the database. After this initial pass, monthly updates only need to pick up changes from the previous month, keeping in line with the monthly updates I have been doing.

If you need a faster osu! difficulty/pp calculator for your own projects, go check out [rosu-pp-py](https://github.com/MaxOhn/rosu-pp-py).

## 2026-12-22: similar-map mode, player profile, cross-device presets, and faster row loading

<!-- discord
- Added single-beatmap similarity mode (click the search icon on a row or run `/similar` on Discord).
- Added a computed Player Profile view (website header modal & `/profile`) showing difficulty comfort zone, preferred mods, and NM1-NM5 skill breakdown.
- Synced saved filter presets across devices and linked Discord accounts, plus shareable auto-running URLs.
- Persisted dismissed beatmaps across runs, reorganized Advanced Settings into tabs, and sped up deep-list scrolling.
-->

This update focuses on exploring around specific maps, seeing what the recommender actually thinks your playstyle looks like, and making filters easier to carry between devices and Discord.

### Single-beatmap similarity mode

You can now find maps similar to one specific beatmap + mod variant instead of your whole profile. Click the search icon on any recommendation row on the website, or run `/similar` in the Discord bot. Similarity is computed variant-to-variant from the target map's stats and deduplicated per beatmap so the same map does not flood the list across mod combinations.

### Player profile view

Both the website (via the header modal) and the Discord bot (`/profile`) now show the profile the recommender infers from your scores: your difficulty comfort zone, preferred mods, and NM1-NM5 skill breakdown. This makes it easier to sanity-check why certain maps are showing up before tweaking weights or filters.

### Synced presets, shareable URLs, and persistent dismissals

- Saved filter presets now sync through the server instead of staying trapped in one browser's `localStorage`, so they follow you across devices and stay shared with your linked Discord account.
- Filter settings and similarity seeds sync live into the page URL, so sharing a link auto-runs the same query when opened.
- Dismissed ("Not interested") beatmaps now persist across runs by default. Advanced Settings shows how many maps you have dismissed and includes a one-click clear button.

### Layout cleanup

The Advanced Settings modal is now split into responsive tabs instead of one long scroll. I also tightened up the header and results table with locked column widths, tabular numbers, an active playing-row highlight, coloured mod labels, a floating Back to top button, and a toast for the `.osz` mirror fallback hint.

### Technical notes

Deep-list scrolling and row paging got a full pass across both the backend and frontend:

- Backend: increased page size to 250 rows, added gzip HTTP compression and non-null JSON payloads, and switched result pagination to uncontended page slicing.
- Frontend: added bidirectional page prefetching, memoized fixed-height desktop rows, preconnect hints for osu! cover assets, and a GPU-composited virtualized table with capped-height scroll compression so scrolling stays smooth even hundreds of thousands of rows deep (where native DOM element height limits normally break virtualizers).

## 2026-12-19: matched-play attribution and simplified mobile layout

<!-- discord
- Recommendations now show the top/recent play behind each map's highest content similarity (clicking links to that osu! score).
- Simplified the mobile header while keeping the search bar and result count always visible.
-->

Recommendations now tell you which of your own plays drove the match, and the mobile header takes less tapping to get around.

### Matched-play attribution

Each recommendation row now shows a compact subtitle under the beatmap title pointing to the top or recent play that gave it its highest content similarity (for example, `60% match - Mou Ii kai? NM`). Hovering shows whether it came from a Top or Recent play along with the difficulty name, and clicking it takes you to that exact score on `osu.ppy.sh` (falling back to the beatmap page if the score is no longer available).

### Mobile header cleanup

I removed the collapsible filters dropdown and search toggle on mobile. The header now stays on a single row (`Buy me a coffee!`, `Apply & Run`, `Filters`, `About`, `Logout`) while keeping the search bar and result count visible at all times.

## 2026-12-19: direct .osz beatmap downloads and optimistic row dismissal

<!-- discord
- Added one-click `.osz` downloads via osu.direct on each row.
- Added optimistic "Not interested" row dismissal with a 5-second Undo toast.
-->

Two small quality-of-life additions to cut down the friction of actually trying out recommended maps and pruning the ones you do not want to see.

- Direct `.osz` downloads: added a compact download button next to each beatmap cover to grab the `.osz` directly via `osu.direct`. Each row has a 2-second cooldown to prevent accidental double-clicks, plus a one-time dismissible notice linking to Beatconnect and `osu.ppy.sh` as fallbacks.
- Optimistic "Not interested" dismissal: each row now has a dismiss button that fades the map out right away without re-fetching the whole list, pops up a 5-second Undo toast to restore it, and rolls the row back automatically if the server request fails.

### Technical notes

Expanded `POST /api/v1/feedback` to accept `dismiss` and `undo_dismiss` events so dismissal state is recorded alongside clicks and audio previews.

## 2026-12-16: saved filter presets for website & Discord bot

<!-- discord
- Added one-click saved filter presets on the website toolbar & Advanced Settings modal.
- Added `/preset save`, `/preset list`, `/preset delete`, and `/rec preset:` autocomplete on Discord.
-->

If you switch between different filter setups (like farming DT vs. looking for NM stream practice), you no longer have to re-enter all of your settings every time.

- Website: saved filter presets appear as one-click chips in the results toolbar, starting with a built-in `Default` reset chip, 3 removable starter presets, and unlimited custom presets. Clicking a preset applies its mods, candidate filters, difficulty profile, and scoring weights and runs recommendations immediately. You can save presets from the toolbar or inside Advanced Settings, scroll through them horizontally with the mouse wheel, and inspect a preset's saved settings before deleting it.
- Discord bot: added `/preset save`, `/preset list`, and `/preset delete` (with a confirmation prompt showing the saved settings), plus a `preset` option with live autocomplete on `/rec` so you can start from any saved preset and override individual filters on the fly.

### Technical notes

Website presets are stored in `localStorage` for now, while Discord bot presets are stored per user on the server for `/rec` autocomplete.

## 2026-12-04: Java 25 + Spring Boot backend & JDA 5 Discord bot

<!-- discord
- Rewrote the backend (Java 25 + Spring Boot) and Discord bot (JDA), cutting typical query times from ~420 ms to ~60 ms (~7x faster) and worst-case queries from ~1.0s to ~195 ms.
- Replaced the startup cache with a 258 MB memory-mapped `.jcache` sidecar.
-->

The live backend and Discord bot have been rewritten from Python into Java 25. Everything still behaves the same from the outside, except recommendation queries and search are noticeably snappier and the repository is split cleanly by module (`backend/`, `bot/`, `shared/`, `catalog/`, `classifier/`, `frontend/tests/`, and `docs/`).

I also added a bit of frontend and nginx polish along the way: a lazy-loaded home route, better dark-mode button contrast, HTTP/2, and static caching headers.

### Technical notes

The backend now runs on Java 25 + Spring Boot 3.5 with Virtual Threads and ZGC, and the Discord bot runs on Java 25 + JDA 5, sharing DTOs, mod constants, and scoring defaults through the `shared/` Maven module.

Measured on my desktop (excluding osu! API score refreshes):

| Metric | Python + FastAPI | Java 25 + Spring Boot |
|---|---:|---:|
| Typical recommendation request | ~420 ms | ~60 ms (~7x faster) |
| Worst-case request (~3.01M variants) | ~1.0s | ~195 ms (~5x faster) |
| Startup sidecar cache size | 459 MB | 258 MB (`.jcache`) |
| Cold cache rebuild | ~14.4s | ~9.0s |
| Fuzzy search | - | ~12.7 ms |

Instead of the old Python startup cache, the backend now reads a native-endian binary sidecar (`.jcache`) via Java 25 `FileChannel.map` and `MemorySegment`. More details on the benchmarks and architectural trade-offs are documented in `docs/PERFORMANCE.md` and `docs/RATIONALE.md`.

## 2026-12-03: split databases, simpler classifier, and TanStack frontend

<!-- discord
- Split the catalog (`recommender.db`) and mutable user state (`app.db`), making catalog updates safe and the Discord bot stateless.
- Added an on-disk memory-mapped startup cache and simplified the NM1-5 classifier to a CPU-only XGBoost + MLP ensemble.
- Migrated the frontend to TanStack Query/Virtual/Markdown and cut score lookups to a single fetch per request.
-->

A fairly large cleanup pass across the database layout, classifier, and frontend to make updates safer and remove unnecessary complexity before the backend rewrite.

- Database split: separated the strictly read-only beatmap catalog (`recommender.db`) from mutable runtime data (`app.db`: player scores, play history, OAuth sessions/tokens, feedback events, and Discord `/link` records). Because user state no longer lives alongside the catalog, swapping in a new monthly `recommender.db` is safe and the Discord bot is now stateless.
- Simpler NM1-5 classifier: replaced the heavier PyTorch pipeline with a single-pass 50/50 ensemble of multi-output XGBoost and a small 2-layer tabular MLP. Inference runs in pure NumPy + XGBoost on CPU with no PyTorch dependency and precomputes much faster.
- Frontend and bot cleanup: moved data fetching, virtualization, and static pages onto `@tanstack/react-query`, `@tanstack/react-virtual`, and `@tanstack/markdown` (turning About, Terms, and Privacy into plain Markdown files), cut score lookups down to one fetch per request, simplified the difficulty math, and centralized Discord bot command error handling.

### Technical notes

Added an on-disk memory-mapped startup cache so restarting the backend does not have to re-read all 3.1M beatmap variants out of SQLite every time.

## 2026-12-02: November 2026 maps

- Included Ranked/Loved maps from November 2026. Base beatmap count increased from 154,190 to 155,168.
- Added a search bar that appears after a recommendation request completes. It uses approximate string matching on the artist, title, version, and creator fields.

## 2026-11-26: edge case

Resolved an edge case where recommendations did not return given a player ID that leads to a non-osu!std main page in their profile.

## 2026-11-24: click and preview feedback, terms and privacy pages

- The site now saves your clicks and audio previews of recommendations, and whether you played the map in the 7 days after. I'll use this to make the recommendations better.
- To find plays, the site also checks your recent osu! scores about 20 hours after a click or preview, even if you're not on the site then.
- The Discord bot doesn't save clicks or previews.
- Added a [Terms of Service](/terms) and a [Privacy Policy](/privacy) for the website. The Privacy Policy lists what the site stores and how to have it removed.

## 2026-11-24: fairer map similarity, same results for every status filter

- Fixed a bug: with Map Status set to Ranked, the top ranked maps were in a different order than with All. A filter changed the similarity score of the same map. Now a status filter only removes maps.
- "Exclude already played" also no longer changes the scores of the other maps.
- One loved gimmick map (186 stars, over 6 million aim pp) made aim pp count for almost nothing in the similarity of every other map. Extreme maps no longer change the scale for everyone, so aim pp counts again.
- Expect your All recommendations to change: about a third of the top 50 is different. Ranked barely changes.
- About 80 of the least similar maps never showed up with All, because of a fixed search limit. The limit is gone.
- Maps that you played a few days ago could still show up for up to a week. Your full play history now updates once a day, not once a week.

## 2026-11-20: new NM1-5 classifier, full play history, dark mode only

- New NM1-5 classifier! It's trained on ~17k tournament maps from [osu!collector pools](https://osucollector.com/users/18473778/uploads/collections) instead of the previous ~3.9k, and one network now reads both the map's hit objects and its NM/HD/HR/DT stats instead of a CNN feeding an XGBoost model.
- It guesses one of a map's pooled slots ~0.5% more often than the old model on the same maps, and since a lot of maps get pooled in more than one slot, it can now say a map fits several.
- The old model almost never picked NM5, the new one does, so expect your NM1-5 percentages to shift a bit.
- "Exclude already played" now knows every map you've ever played, not just your top and recent plays. The first time you run a recommendation it fetches your full play history in the background (a minute or two for most players), so maps you played long ago stop showing up from the next run on.
- Failed plays don't count towards your difficulty, mod, or NM1-5 preferences anymore, so a few fails on maps way above your level won't drag your recommendations up. They still count as played.
- Removed the PP Potential goal, set a minimum PP filter instead. Without star rating filters, a minimum PP also lifts the automatic star rating ceiling so harder maps that reach it can still show up.
- The Discord bot's `/rec` doesn't have the goal option anymore for the same reason.
- The site is dark mode only now, the light mode toggle is gone.
- The audio preview player sits in the bottom left now, with previous/next buttons (they skip variants of the same map) and a repeat toggle.
- The score breakdown pops up in the bottom right instead, next to the player, and only on wider screens.
- If a page fails to load (like right after I update the site), you get a message with a way back instead of a blank page.

## 2026-11-01: changelog page and /changelog

- there's a changelog now! this page on the website, and `/changelog` for the Discord bot
- cancelling a recommendation sometimes showed a red error banner even though it cancelled fine, that's fixed
- switching between light and dark mode now applies everywhere, before the loading screen and the About page could stay on the old theme
- if logging out fails, you'll actually see an error now instead of nothing happening
- the bot's `/help` said the page buttons work for 30 minutes, it's really 10 minutes without a click
- the backend uses about half as much memory as before, it was keeping two copies of every beatmap variant

## 2026-11-01: database rebuild + October 2026 maps

- The described changes below will apply starting tomorrow
- I found that around ~1.8k maps from 2012 got poof'd out of existence, due to a 2.5k batch insert fail from a UTF-16 taiko `.osu` file
- Redesigned the recommender database creation, it was too messy previously. It caches the API calls to fetch missing beatmap details in a JSON ([`api_lookup_cache.json`](https://github.com/yoshi0428/recommendosu/blob/main/beatmap_recommender/recommender_db_setup/populate_logs/api_lookup_cache.json)) and also has the option to use a seed database. Logs for problematic beatmaps (~22k) are in the form of a CSV file where it describes the problem, how it got resolved, and by which source (seed, api, ...)
- CSV logs found 2 difficulties from [beatmapset 2321908](https://osu.ppy.sh/beatmapsets/2321908) that were rejected from an older `.osu` file. I redownloaded the `.osz` file associated to that beatmap and corrected the `.osu` files.
- Included Ranked/Loved maps from October 2026
- Whenever the changes are applied, there will be a total of 154,190 beatmaps compared to 151,240 previously

## 2026-10-22: favicon

the site's favicon matches the Discord bot's pfp now

## 2026-10-21: less memory

first round of memory optimizations, the server hands back ~440MB it was holding onto after startup

## 2026-10-20: audio previews from osu!

audio previews are osu!'s own ~10 second clips now (the same ones you hear in osu!), so they start at the map's preview point

## 2026-10-19: Discord bot

- first iteration of the Discord bot is out! `/rec` gives you recommendations right in Discord, with the same default settings as the website
- `/link` your osu! username once and `/rec` uses it without typing it every time, `/unlink` removes it
- `/classify` tells you what a map mostly tests (aim, streams, alt, tech, or speed & stamina), from a beatmap link or a number from your last `/rec`
- `/help` explains every option with examples

## 2026-10-18: worst case under 5 seconds

- I won't go too deep into the optimization details, but just know that worst case query takes less than 5 seconds now
- Check the repository's `README.md` for the complete description
- running the recommender again within 2 minutes (like after changing a setting) doesn't fetch your scores from osu! again, which was the longest wait

## 2026-10-17: frontend improvements

- the website got a round of frontend improvements, including a better recommendation row layout around 760px to 900px wide
- pages load faster now (optimized the Lighthouse score)

## 2026-10-16: more optimizations

many optimizations related to the Python configuration, Docker, the frontend and the backend

## 2026-10-14: better NM1-5 classifier

massive improvement to the NM1-5 classifier from switching its CNN to residual blocks

## 2026-10-13: min pp in Balanced

- setting a min pp in the Balanced goal (without star filters) lifts the automatic star rating ceiling, since you're clearly trying to push
- added a Tips section to the [About](/about) page, e.g. setting either star rating filter replaces the automatic difficulty threshold

## 2026-10-12: fixed databases

- Changed HR variant's CS non-calculator multiplier from 1.4x to 1.3x
- Found and fixed mismatch of `.osu` files before v14 when calculating stats with `osu-tools-py`. It previously defaulted to v14 on files that were older than v14, which is around 39k beatmaps (around 2007 - 2016?). The base beatmaps were correct, it was just the beatmap variants that were completely off.
- Star filtering should work properly, case of filling min and max star fields should not return a range from 0* to max star field value.
- the NM1-5 classifier was retrained with these fixes
- updated files are on [Google Drive](https://drive.google.com/drive/folders/1ieotIJppsimwpRJbcZzQ7oC41nzc7Oz2?usp=sharing)

## 2026-10-12: Loved maps

- hello again, filtering for Loved beatmaps possible now
- While inspecting the Loved beatmaps, I found some anomalies within the Ranked maps, where `beatmapset_id` were `-1`. The corrected values are in `fixed_beatmap_rows.csv`.
- In the case of Primary - in the Garden (Heanday)'s Collab Insane, the `beatmap_id` `545053` is completely wrong and should be `691208` instead.
- I removed columns `2007` to `2026` in `variant_predictions` table since the years are already present in `beatmaps` and `beatmap_variants`
- Added a `status` field in `beatmaps` and `beatmap_variants` tables to signify Ranked or Loved
- Some Loved beatmaps are extremely weird and return nothing for the NM1-5 classifier's predictions, because they have 0 vectors: `470113` (`HitObjects` is completely empty), `1021194` and `326585` (one slider of length 1850 / 1793, which gets filtered out by `MAX_SLIDER_LENGTH = 500`), `260177` (all spinners, so nothing is left)
- Loved beatmap `1981090` completely broke the similarity search because of its bpm being infinity, so the code needed to be able to handle that.
- Found an unintended behavior where a certain `beatmap_id` with multiple variants would only return its highest scoring variant. It should now be possible for it to return all its variants, regardless of its scores.
- Using paging and caching to not make the frontend explode in the worst case scenario, which is returning around 3 million ranked beatmap rows. Expect this query (`max_stars=99999999999` + all mod combinations) to complete in around 1 minute.
- Updated the [About](/about) page to better describe the min/max star ratings' functionality.
- your top plays are fetched past the first 100 now, osu! only returns 100 per request so the rest were getting cut off
- corrected the PP Potential goal's pp ranges
- The updated databases along with the `.osu` files are on [MediaFire](https://www.mediafire.com/file/m2mt1kwzt6bgjjs/recommendosu-data_12-10-2026.zip/file)

## 2026-10-10: year range wording

better description for the year range option

## 2026-10-09: year range + speed

- slight speed increase from moving the application's sqlite database to in-memory, instead of going back and forth with the SSD
- very noticeable loop and algorithm improvements, number of neighbors and recommendations are effectively uncapped now
- i legit have to read over the code changes like 10-20 times to really understand what just happened
- and filtering by year range is possible, the setup was done well so implementation was easy
- a player ID that's wrong or restricted gives a proper error message now

## 2026-10-06: September 2026 maps

- it is now possible to obtain maps from September 2026
- corrected ~350 ranked beatmap difficulties from 2007-2012
- ranked maps from September 2026 are inside of `beatmap_recommender`'s `.db` files
- you may notice a new field named `year` in tables `beatmaps` and `beatmap_variants`, this is just to prepare for the filtering by year range feature
- better training methodology for the NM1-5 classifier
- the updated dataset is on [MediaFire](https://www.mediafire.com/file/9gwvef84g4ezn74/recommendosu-data_06-10-2026.zip/file)

## 2026-10-02: Balanced + PP Potential improvements

- Improved Balanced goal's final sorting
- Using an exponential decay sum over the top plays' pp values to calculate the difficulty profile's pp mean and std: `weight = 0.80 ** (rank - 1)`, so for example top play #1 -> `0.80 ** 0 = 1`, top play #2 -> `0.80 ** 1 = 0.80`, top play #3 -> `0.80 ** 2 = 0.64`, and so on...
- Increased standard deviation values in PP Potential goal, since it seemed way too soft... so from `0.75 - 2.00` std to `2.50 - 5.00` std which is closer to what I look for when trying to make top plays. Keep in mind that the recommendation's PP values are associated with 100% accuracy, which is why I've increased the lower bound by a lot. I might adjust the upper bound if needed 👀
- Added an additional constraint to HEAVILY penalize recommendations outside of PP Potential goal's bounds. From my profile: PP potential range `488.2 - 542.6` PP (`mean=433.9, std=21.7`), so lower bound -> `433.9 + (21.7 * 2.50) = 488.15` and upper bound -> `433.9 + (21.7 * 5.00) = 542.4`

## 2026-09-30: major speed improvements

- deployed some major improvements to the recommender's speed
- this time is for the nearest neighbors calculation, we're only using scikit-learn's `NearestNeighbors` which cut down the worst case scenario from 27 seconds to ~7 seconds!
- you may have noticed a slight speed improvement before that, it was from moving the hard difficulty constraints to the database query instead of applying them after the query

## 2026-09-29: more time for slow devices

increased the timeout limit so recommendations come back on weaker devices too

## 2026-09-27: similarity search + lots of changes

- I've changed the similarity search between top/recent plays and the full mappool to account for `pp_aim`, `pp_acc`, and `pp_speed` because I found that it was giving me too many aim maps as a stream player. now im getting something like [this map's Extreme diff](https://osu.ppy.sh/beatmapsets/801704#osu/1693573), which makes more sense to me
- Recommendation goal weights have been shifted to include the classifier as an extra signal
- The user can now adjust the amount of nearest neighbors to each top/recent play
- Number of Recommendations cap increased from 1,000 to 100,000, since the rows are virtualized and returning the ranked recommendations isn't the bottleneck
- Added a maximum difficulty threshold to prevent myself from being suggested >1000pp plays 🤣
- No need to adjust the difficulty star rating standard deviation to get maps outside the minimum/maximum difficulty threshold, setting min and max stars should result in similar behavior
- I opted to not go the GPU route (with CuPy) for the nearest neighbors calculation, because I found these timing values with Number of Neighbors set to 146,096: 27 seconds on a 5700X, 23 seconds on a RTX5060 Ti. so there is a legitimate case where a better CPU will simply do a lot better than the GPU above

## 2026-09-26: missing 2007-2012 diffs

- i tracked down and corrected the ~350 missing ranked beatmap difficulties from 2007-2012, they should be in the possible mappool now (`unfetchable_beatmaps_rows.csv`)
- the audio preview's volume carries over between maps now

## 2026-09-25: NM1-5 predictions in the dataset

- my bad i forgot to run the NM1-5 population script for the databases in `recommendosu-data_24-09-2026.zip`
- `recommendosu-data_25-09-2026.zip` should have them on [MediaFire](https://www.mediafire.com/file/imtk1ttkqumogel/recommendosu-data_25-09-2026.zip/file)
- the [About](/about) page links the Discord server now

## 2026-09-24: audio previews

you can listen to a map's audio preview right from the recommendations list

## 2026-09-22: advanced settings names

better names for the options in the advanced settings, and filled out more of the [About](/about) page

## 2026-09-21: exact mod combinations + difficulty fix

- fixed the issue where mrekk was getting 6-7* NM maps
- exact mod combinations: only recommend the exact combo you checked, e.g. HDDT but not HD or DT
- turning on exact mod combinations in the advanced settings switches the front page's mod checkboxes to that mode too
- these should generally be better weights, I noticed that recent plays had too much influence on the final recommendations
- setting a min star rating now works even when it's outside your usual star range
- a fallback page shows up while the website is restarting

## 2026-09-20: excluding mods and recent plays

- the mod checkboxes have three states now: required, excluded or allowed
- you can leave out your recent plays, not just the maps you've already played
- unknown mods (like SD) in your scores don't break things anymore

## 2026-09-18: already played maps + phone layout

- choose whether maps you've already played are included or excluded
- fixed the phone layout, hopefully a better mobile experience

## 2026-09-17: recommendosu is up

- the website is up! log in with osu! and get beatmap recommendations based on your top and recent plays
- the dataset is published too, see the README
