# Codebase Reading Order

## Preface

Early on, this repository was small enough to hold in your head all at once: a Python script to build a beatmap table, a FastAPI endpoint to rank maps, and a single React form. As features accumulated (osu! OAuth sessions, rate-limited API syncing, full play-history tracking, fuzzy metadata search, saved filter presets, audio previews, optimistic dismiss/undo feedback, matched-play attribution, a Discord bot, an NM1-NM5 tournament-slot classifier, a Java 25 + Spring Boot 4 backend rewrite, and a TypeScript frontend) the codebase grew into six distinct modules across three languages.

Jumping into an arbitrary file now makes it easy to lose track of where data comes from or which layer owns a given invariant. This guide lays out a bottom-up reading order so each file builds on concepts you have already seen.

The repository splits into two largely independent halves that meet only at the immutable SQLite catalog (`recommender.db`):

- **Part I - Live Application (`shared/`, `backend/`, `bot/`, `frontend/`):** Serves the website and Discord bot in production.
- **Part II - Offline Python Pipelines (`classifier/`, `catalog/`):** Runs locally to train the NM1–NM5 classifier, build `recommender.db` from `.osu` files, and precompute predictions.

---

# Part I: Live Application

## 1. `shared/` - Contracts & Constants

Base path: `shared/src/main/java/com/recommendosu/shared/`

1. **Constants & JSON setup**
   - [Mods.java](../shared/src/main/java/com/recommendosu/shared/Mods.java) - canonical mod acronyms, valid combinations, default exclusions, year bounds.
   - [ScoringDefaults.java](../shared/src/main/java/com/recommendosu/shared/ScoringDefaults.java) - default difficulty floors and feature weights.
   - [JsonSupport.java](../shared/src/main/java/com/recommendosu/shared/JsonSupport.java) - shared Jackson mapper configuration.
2. **Core DTOs** (`dto/`)
   - [RecommendationSettings.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationSettings.java) - request filter & scoring settings.
   - [RecommendationConfig.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationConfig.java) - composite score weights and sorting config.
   - [Recommendation.java](../shared/src/main/java/com/recommendosu/shared/dto/Recommendation.java) - single beatmap recommendation payload (including matched-play attribution).
   - [RecommendationResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationResponse.java), [RecommendationPageResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationPageResponse.java), & [PlayerProfile.java](../shared/src/main/java/com/recommendosu/shared/dto/PlayerProfile.java) - initial/paged result envelopes and inferred player profile payload.
   - [FeedbackEvent.java](../shared/src/main/java/com/recommendosu/shared/dto/FeedbackEvent.java) & [DismissedCountResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/DismissedCountResponse.java) - click, preview, and persistent dismiss telemetry payloads.
3. **Supporting DTOs** (`dto/`)
   - Skim `AuthMeResponse`, `LogoutResponse`, `CancelResponse`, `HealthResponse`, `ErrorResponse`, `ChangelogEntry`, and the `Bot*` request/response records.

---

## 2. `backend/` - Feature-Based Spring Boot API & Engine

Base path: `backend/src/main/java/com/recommendosu/backend/`

### A. Entry, configuration, persistence & shared web layer
1. [RecommendOsuApplication.java](../backend/src/main/java/com/recommendosu/backend/RecommendOsuApplication.java) - Spring Boot entrypoint.
2. `config/` & `persistence/`
   - [RecommendOsuProperties.java](../backend/src/main/java/com/recommendosu/backend/config/RecommendOsuProperties.java) - typed application properties.
   - [BackendBeansConfig.java](../backend/src/main/java/com/recommendosu/backend/config/BackendBeansConfig.java) - catalog, store, and cache bean wiring.
   - [SqliteStore.java](../backend/src/main/java/com/recommendosu/backend/persistence/SqliteStore.java) - SQLite connection and transaction helper for `app.db`.
3. `web/`
   - [ApiHttpException.java](../backend/src/main/java/com/recommendosu/backend/web/ApiHttpException.java) & [GlobalExceptionHandler.java](../backend/src/main/java/com/recommendosu/backend/web/GlobalExceptionHandler.java) - HTTP error mapping.
   - [WebMvcConfig.java](../backend/src/main/java/com/recommendosu/backend/web/WebMvcConfig.java) & [OpenApiConfig.java](../backend/src/main/java/com/recommendosu/backend/web/OpenApiConfig.java) - bot key interceptor, `@CurrentPlayer` resolver, and OpenAPI metadata.

### B. Feature modules
4. `catalog/` - immutable beatmap catalog & search index
   - [VariantTable.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTable.java) - Structure-of-Arrays in-memory catalog store and compact `VariantRows`.
   - [VariantTableLoader.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTableLoader.java) - cold SQLite catalog loader.
   - [VariantTableCache.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTableCache.java) - `.jcache` sidecar serialization and parallel `MemorySegment` loader.
   - [BeatmapSearchIndex.java](../backend/src/main/java/com/recommendosu/backend/catalog/BeatmapSearchIndex.java) - CSR fuzzy metadata search index.
5. `osu/` - external osu! API v2 client
   - [RateLimiter.java](../backend/src/main/java/com/recommendosu/backend/osu/RateLimiter.java) → [OsuApiClient.java](../backend/src/main/java/com/recommendosu/backend/osu/OsuApiClient.java) → [OsuApiClientFactory.java](../backend/src/main/java/com/recommendosu/backend/osu/OsuApiClientFactory.java)
6. `auth/` - OAuth2 login & session auth
   - [SessionTokenRepository.java](../backend/src/main/java/com/recommendosu/backend/auth/SessionTokenRepository.java) → [OsuOAuthService.java](../backend/src/main/java/com/recommendosu/backend/auth/OsuOAuthService.java) → [CurrentPlayer.java](../backend/src/main/java/com/recommendosu/backend/auth/CurrentPlayer.java), [AuthenticatedPlayer.java](../backend/src/main/java/com/recommendosu/backend/auth/AuthenticatedPlayer.java), [AuthController.java](../backend/src/main/java/com/recommendosu/backend/auth/AuthController.java)
7. `player/` - score collection & play history
   - [ScoreRepository.java](../backend/src/main/java/com/recommendosu/backend/player/ScoreRepository.java), [PlayedBeatmapRepository.java](../backend/src/main/java/com/recommendosu/backend/player/PlayedBeatmapRepository.java) → [ScoreCollector.java](../backend/src/main/java/com/recommendosu/backend/player/ScoreCollector.java), [PlayedMapsSyncWorker.java](../backend/src/main/java/com/recommendosu/backend/player/PlayedMapsSyncWorker.java)
8. `recommend/` - scoring pipeline, caching & web endpoints
   - [AbilityMath.java](../backend/src/main/java/com/recommendosu/backend/recommend/AbilityMath.java) - recency decay and weighted mean/std math.
   - [ContentSimilarity.java](../backend/src/main/java/com/recommendosu/backend/recommend/ContentSimilarity.java) - 10-feature winsorized z-score similarity, single-variant scorer, and matched-play attribution.
   - [ModPreferences.java](../backend/src/main/java/com/recommendosu/backend/recommend/ModPreferences.java) - player mod affinity scores.
   - [ClassifierInfluence.java](../backend/src/main/java/com/recommendosu/backend/recommend/ClassifierInfluence.java) - NM1–NM5 skill profile alignment.
   - [VariantRanking.java](../backend/src/main/java/com/recommendosu/backend/recommend/VariantRanking.java) - candidate filtering, difficulty profiling, composite scoring, and parallel sorting.
   - [ResultCache.java](../backend/src/main/java/com/recommendosu/backend/recommend/ResultCache.java) - in-memory paged result cache.
   - [RecommenderService.java](../backend/src/main/java/com/recommendosu/backend/recommend/RecommenderService.java) → [RecommendController.java](../backend/src/main/java/com/recommendosu/backend/recommend/RecommendController.java)
9. `feedback/` - interaction telemetry & persistent dismissals
   - [FeedbackRepository.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackRepository.java) → [FeedbackService.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackService.java) → [FeedbackController.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackController.java)
10. `preset/` - synced filter presets
    - [PlayerPresetRepository.java](../backend/src/main/java/com/recommendosu/backend/preset/PlayerPresetRepository.java) → [PresetController.java](../backend/src/main/java/com/recommendosu/backend/preset/PresetController.java)
11. `bot/` - internal Discord bot API & Discord-only link/preset tables
    - [DiscordLinkRepository.java](../backend/src/main/java/com/recommendosu/backend/bot/DiscordLinkRepository.java), [DiscordPresetRepository.java](../backend/src/main/java/com/recommendosu/backend/bot/DiscordPresetRepository.java) → [BotController.java](../backend/src/main/java/com/recommendosu/backend/bot/BotController.java)
12. `system/` - health & changelog
    - [ChangelogService.java](../backend/src/main/java/com/recommendosu/backend/system/ChangelogService.java) → [SystemController.java](../backend/src/main/java/com/recommendosu/backend/system/SystemController.java)
13. *(Optional CLI)* [BenchmarkRunner.java](../backend/src/main/java/com/recommendosu/backend/BenchmarkRunner.java) - offline load/query/search benchmark.

### E. Test suite (`backend/src/test/java/com/recommendosu/backend/`)
15. Shared fixture: [TestCatalogBuilder.java](../backend/src/test/java/com/recommendosu/backend/TestCatalogBuilder.java) - builds temporary SQLite catalogs and `app.db` instances for tests.
16. Core algorithm & ranking tests: [ScoringMathAndFailedScoresTest.java](../backend/src/test/java/com/recommendosu/backend/ScoringMathAndFailedScoresTest.java), [ContentSimilarityTest.java](../backend/src/test/java/com/recommendosu/backend/ContentSimilarityTest.java), [ModPreferencesTest.java](../backend/src/test/java/com/recommendosu/backend/ModPreferencesTest.java), [VariantRankingTest.java](../backend/src/test/java/com/recommendosu/backend/VariantRankingTest.java), [AlgorithmAndIndexEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/AlgorithmAndIndexEdgeCasesTest.java).
17. Catalog, persistence & service tests: [DatabaseCatalogCacheAndChangelogTest.java](../backend/src/test/java/com/recommendosu/backend/DatabaseCatalogCacheAndChangelogTest.java), [SearchAndInfrastructureTest.java](../backend/src/test/java/com/recommendosu/backend/SearchAndInfrastructureTest.java), [ScoreCollectorAndApiClientTest.java](../backend/src/test/java/com/recommendosu/backend/ScoreCollectorAndApiClientTest.java), [FeedbackAndPlayedMapsTest.java](../backend/src/test/java/com/recommendosu/backend/FeedbackAndPlayedMapsTest.java), [CoreServicesAndCatalogEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/CoreServicesAndCatalogEdgeCasesTest.java).
18. Controller, auth & integration tests: [BackendIntegrationTest.java](../backend/src/test/java/com/recommendosu/backend/BackendIntegrationTest.java), [SwaggerDisabledTest.java](../backend/src/test/java/com/recommendosu/backend/SwaggerDisabledTest.java), [SharedConstantsAndFrontendContractTest.java](../backend/src/test/java/com/recommendosu/backend/SharedConstantsAndFrontendContractTest.java), [ControllerAuthAndApiEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/ControllerAuthAndApiEdgeCasesTest.java).

---

## 3. `bot/` - Discord Bot

Base path: `bot/src/main/java/com/recommendosu/bot/`

1. [BackendClient.java](../bot/src/main/java/com/recommendosu/bot/BackendClient.java) - HTTP client calling `BotController`.
2. [BotOptions.java](../bot/src/main/java/com/recommendosu/bot/BotOptions.java) - slash-command option parsing, preset overrides, and Discord markdown formatting.
3. [BotHelp.java](../bot/src/main/java/com/recommendosu/bot/BotHelp.java) & [BotChangelog.java](../bot/src/main/java/com/recommendosu/bot/BotChangelog.java) - `/help` and `/changelog` embed builders.
4. [RecommendOsuBot.java](../bot/src/main/java/com/recommendosu/bot/RecommendOsuBot.java) - JDA 6 listener, slash commands, pagination sessions, and preset autocomplete.
5. **Test suite** (`bot/src/test/java/com/recommendosu/bot/`): [BotOptionsFormattingTest.java](../bot/src/test/java/com/recommendosu/bot/BotOptionsFormattingTest.java), [BotClientAndHelpTest.java](../bot/src/test/java/com/recommendosu/bot/BotClientAndHelpTest.java), [BotChangelogTest.java](../bot/src/test/java/com/recommendosu/bot/BotChangelogTest.java), [RecommendOsuBotTest.java](../bot/src/test/java/com/recommendosu/bot/RecommendOsuBotTest.java).

---

## 4. `frontend/` - React + TypeScript Web App

Base path: `frontend/src/`

### A. Types, API, utilities, and hooks
1. `types/`
   - [recommendation.ts](../frontend/src/types/recommendation.ts) - shared domain interfaces (`Recommendation`, `RecommendationSettings`, `FilterPreset`, `User`, `FeedbackEvent`).
2. `api/` & root
   - [client.ts](../frontend/src/api/client.ts) - backend HTTP calls.
   - [queryClient.ts](../frontend/src/queryClient.ts) - TanStack Query defaults.
3. `utils/`
   - [recommendation.ts](../frontend/src/utils/recommendation.ts) - default settings builder and excluded mods.
   - [filterPresets.ts](../frontend/src/utils/filterPresets.ts) - preset sanitization, equality, summaries, and `localStorage` persistence.
   - [virtualScroll.ts](../frontend/src/utils/virtualScroll.ts) - capped-height virtual scroll compression helpers keeping DOM coordinates below browser `float32` and max-height limits on 100k–3M+ row lists.
4. `hooks/`
   - [useAuth.ts](../frontend/src/hooks/useAuth.ts) - session query and logout mutation.
   - [useFilterPresets.ts](../frontend/src/hooks/useFilterPresets.ts) - saved preset state and active match detection.
   - [useRecommendationResults.ts](../frontend/src/hooks/useRecommendationResults.ts) - recommendation runs, cancellation, sparse paging, debounced search, and optimistic dismiss/undo.

### B. App shell & workspace page
5. [main.tsx](../frontend/src/main.tsx) → [App.tsx](../frontend/src/App.tsx) - router, lazy chunks, and route error boundaries.
6. Shell & auth (`components/`): [PageShell.tsx](../frontend/src/components/PageShell.tsx), [PageErrorBoundary.tsx](../frontend/src/components/PageErrorBoundary.tsx), [AuthScreen.tsx](../frontend/src/components/AuthScreen.tsx).
7. [RecommendationsPage.tsx](../frontend/src/pages/RecommendationsPage.tsx) - main workspace tying together header, search, presets, results, score breakdown, and toasts.

### C. UI components
8. Header & settings (`components/` and `components/recommendations/`)
   - [SiteHeader.tsx](../frontend/src/components/SiteHeader.tsx) → [RecommendationSettingsModal.tsx](../frontend/src/components/recommendations/RecommendationSettingsModal.tsx), [PlayerProfilePanel.tsx](../frontend/src/components/recommendations/PlayerProfilePanel.tsx)
   - [NumberInput.tsx](../frontend/src/components/NumberInput.tsx), [BasicOptions.tsx](../frontend/src/components/BasicOptions.tsx), [ModCheckboxes.tsx](../frontend/src/components/ModCheckboxes.tsx), [ModOptions.tsx](../frontend/src/components/ModOptions.tsx), [CandidateFilters.tsx](../frontend/src/components/CandidateFilters.tsx), [DifficultyProfile.tsx](../frontend/src/components/DifficultyProfile.tsx), [ScoringOptions.tsx](../frontend/src/components/ScoringOptions.tsx)
9. Search, presets, results & audio (`components/recommendations/`)
   - [PresetSaveControl.tsx](../frontend/src/components/recommendations/PresetSaveControl.tsx) → [FilterPresetBar.tsx](../frontend/src/components/recommendations/FilterPresetBar.tsx) → [RecommendationSearchBar.tsx](../frontend/src/components/recommendations/RecommendationSearchBar.tsx)
   - [AudioPreview.tsx](../frontend/src/components/recommendations/AudioPreview.tsx) → [RecommendationRow.tsx](../frontend/src/components/recommendations/RecommendationRow.tsx) → [RecommendationBody.tsx](../frontend/src/components/recommendations/RecommendationBody.tsx)
10. Static & info pages (`components/` and `pages/`)
    - [ContentPage.tsx](../frontend/src/components/ContentPage.tsx) → [About.tsx](../frontend/src/pages/About.tsx), [Changelog.tsx](../frontend/src/pages/Changelog.tsx), [Terms.tsx](../frontend/src/pages/Terms.tsx), [Privacy.tsx](../frontend/src/pages/Privacy.tsx).

### D. Test suite (`frontend/tests/`)
11. Harness & utilities: [setup.ts](../frontend/tests/setup.ts), [SettingsHarness.tsx](../frontend/tests/SettingsHarness.tsx), [recommendation.test.ts](../frontend/tests/recommendation.test.ts), [filterPresets.test.ts](../frontend/tests/filterPresets.test.ts), [virtualScroll.test.ts](../frontend/tests/virtualScroll.test.ts), [client.test.ts](../frontend/tests/client.test.ts).
12. Settings, search & recommendation components: [ModOptions.test.tsx](../frontend/tests/ModOptions.test.tsx), [CandidateFilters.test.tsx](../frontend/tests/CandidateFilters.test.tsx), [SettingsComponents.test.tsx](../frontend/tests/SettingsComponents.test.tsx), [SearchAndPresets.test.tsx](../frontend/tests/SearchAndPresets.test.tsx), [AudioPreview.test.tsx](../frontend/tests/AudioPreview.test.tsx), [RecommendationRow.test.tsx](../frontend/tests/RecommendationRow.test.tsx), [RecommendationBody.test.tsx](../frontend/tests/RecommendationBody.test.tsx).
13. Shell, pages & routing: [PageErrorBoundary.test.tsx](../frontend/tests/PageErrorBoundary.test.tsx), [Changelog.test.tsx](../frontend/tests/Changelog.test.tsx), [LegalPages.test.tsx](../frontend/tests/LegalPages.test.tsx), [RecommendationsPage.test.tsx](../frontend/tests/RecommendationsPage.test.tsx), [App.test.tsx](../frontend/tests/App.test.tsx).

---

# Part II: Offline Python Pipelines

These two modules run offline on a development machine rather than on the live VPS. Read `classifier/` first if you want to understand how NM1–NM5 predictions are produced before `catalog/` stores them into `recommender.db`.

## 5. `classifier/` - NM1–NM5 Beatmap Skill Classifier

Base path: `classifier/`

### A. Dataset collection & training database
1. `dot_osu_extract/`
   - [osucollector_scraper.py](../classifier/dot_osu_extract/osucollector_scraper.py) - scrapes tournament-slot collections from osu!collector into per-slot ID lists.
   - [downloader_backoff.py](../classifier/dot_osu_extract/downloader_backoff.py) - downloads `.osu` files for each ID list with rate-limit backoff.
2. `db_setup/`
   - [db_table_creation.py](../classifier/db_setup/db_table_creation.py) - SQLite schema for training collections (`curated_collection.db` / `expanded_collection.db`).
   - [db_insertion.py](../classifier/db_setup/db_insertion.py) - builds NM/HD/HR/DT variant stat rows and inserts labeled beatmaps.
   - [populate.py](../classifier/db_setup/populate.py) - orchestrates building both training databases from downloaded `.osu` files.
   - *(Optional SQL utilities)* [view_multicategory_maps.sql](../classifier/view_multicategory_maps.sql) & [clean_multicategory_maps.sql](../classifier/clean_multicategory_maps.sql) - inspect or deduplicate maps appearing in multiple slots.
   - [dataset_analysis.ipynb](../classifier/dataset_analysis.ipynb) - exploratory data analysis of `expanded_collection.db` (beatmap distributions, mod physics, tournament slot fingerprints, and cross-slot versatility).

### B. Feature engineering, model training & inference
3. `core/`
   - [features.py](../classifier/core/features.py) - single-pass `.osu` parser and rhythm/aim/slider/stream feature extractor.
   - [training_data.py](../classifier/core/training_data.py) - merges labeled collections and builds grouped cross-validation datasets.
   - [model.py](../classifier/core/model.py) - joint multi-output XGBoost + 2-layer PyTorch `SmallMLP` (exported to pure-NumPy `.npz` weights).
   - [inference.py](../classifier/core/inference.py) - loads the 50/50 XGBoost + `NumpyMLP` ensemble for single-map and batched CPU inference.
4. Entrypoints & analysis
   - [train_classifier.py](../classifier/train_classifier.py) - 5-fold grouped-CV training CLI that writes out-of-fold metrics and model artifacts.
   - [classify_beatmap.py](../classifier/classify_beatmap.py) - interactive CLI to download and classify any osu! beatmap ID.
   - [model_evaluation.ipynb](../classifier/model_evaluation.ipynb) - evaluation notebook for inspecting fold metrics and class behavior.

### C. Test suite (`classifier/tests/`)
5. Shared fixtures: [conftest.py](../classifier/tests/conftest.py).
6. Collection & DB setup tests: [test_osucollector_scraper.py](../classifier/tests/test_osucollector_scraper.py), [test_downloader_backoff.py](../classifier/tests/test_downloader_backoff.py), [test_classifier_populate.py](../classifier/tests/test_classifier_populate.py), [test_classifier_populate_extra.py](../classifier/tests/test_classifier_populate_extra.py).
7. Feature, training & inference tests: [test_classifier_features.py](../classifier/tests/test_classifier_features.py), [test_classifier_features_extra.py](../classifier/tests/test_classifier_features_extra.py), [test_train_classifier.py](../classifier/tests/test_train_classifier.py), [test_classifier_inference.py](../classifier/tests/test_classifier_inference.py), [test_classify_beatmap.py](../classifier/tests/test_classify_beatmap.py).

---

## 6. `catalog/` - Offline Catalog Database Builder

Base path: `catalog/`

### A. Raw `.osu` extraction & parsing primitives
1. `data/`
   - [extract_osu.py](../catalog/data/extract_osu.py) - unpacks `.osu` files from nested `.osz` archives into flat status/year folders.
2. `db_setup/` (parsing & difficulty calculation)
   - [parser.py](../catalog/db_setup/parser.py) - parses `.osu` metadata, timing points, and object counts.
   - [star_calculator.py](../catalog/db_setup/star_calculator.py) - version-aware osu! difficulty/pp calculator wrapper.
   - [beatmap_mods.py](../catalog/db_setup/beatmap_mods.py) - computes per-mod-variant stats across all supported mod combinations.

### B. ID resolution & SQLite schema
3. `db_setup/` (IDs & schema)
   - [osu_api.py](../catalog/db_setup/osu_api.py) - osu! API v2 checksum lookup client used when `.osu` headers lack a valid `BeatmapID`.
   - [beatmap_id_resolution.py](../catalog/db_setup/beatmap_id_resolution.py) - resolves missing/colliding beatmap IDs via CSV overrides, seed DBs, and API checksums.
   - [db_table_creation.py](../catalog/db_setup/db_table_creation.py) & [migrate.sql](../catalog/db_setup/migrate.sql) - schema definitions for the split immutable catalog DB (`recommender.db`) and mutable runtime DB (`app.db`).
   - [db_insertion.py](../catalog/db_setup/db_insertion.py) - transactional `SAVEPOINT` batch insertion of beatmaps and mod variants.

### C. Build & precompute entrypoints (`db_setup/`)
4. [populate.py](../catalog/db_setup/populate.py) - end-to-end catalog builder: scans `.osu` files, resolves IDs, computes mod variants in parallel, and writes the read-only catalog DB.
5. [precompute_nm1-5.py](../catalog/db_setup/precompute_nm1-5.py) - bridges `classifier/` and `catalog/`: extracts `.osu` features in parallel, runs batched inference via `classifier/core/inference.py`, and populates `variant_predictions` in `recommender.db`.

### D. Test suite (`catalog/tests/`)
6. Extraction, parsing & difficulty tests: [test_extract_osu.py](../catalog/tests/test_extract_osu.py), [test_parser.py](../catalog/tests/test_parser.py), [test_star_calculator.py](../catalog/tests/test_star_calculator.py), [test_beatmap_mods.py](../catalog/tests/test_beatmap_mods.py).
7. API & ID resolution tests: [test_osu_api.py](../catalog/tests/test_osu_api.py), [test_beatmap_id_resolution.py](../catalog/tests/test_beatmap_id_resolution.py).
8. Build & precompute tests: [test_populate_unit.py](../catalog/tests/test_populate_unit.py), [test_recommender_db_setup.py](../catalog/tests/test_recommender_db_setup.py), [test_precompute_nm.py](../catalog/tests/test_precompute_nm.py).
