# Codebase Reading Order

## Preface

This repository spans six modules across three languages, split into two largely independent halves that meet only at the immutable SQLite catalog (`recommender.db`):

- **Part I - Live Application (`shared/`, `backend/`, `bot/`, `frontend/`):** Serves the website and Discord bot in production.
- **Part II - Offline Python Pipelines (`classifier/`, `catalog/`):** Runs locally to train the NM1–NM5 classifier, ingest `.osu` files, build `recommender.db`, and precompute predictions.

Use this bottom-up reading order so each file builds on concepts you have already seen.

---

# Part I: Live Application

## 1. `shared/` - Contracts & Constants

Base path: `shared/src/main/java/com/recommendosu/shared/`

1. **Constants & JSON setup**
   - [Mods.java](../shared/src/main/java/com/recommendosu/shared/Mods.java) - canonical mod acronyms, valid combinations, default exclusions, beatmap statuses, and date/year bounds.
   - [ScoringDefaults.java](../shared/src/main/java/com/recommendosu/shared/ScoringDefaults.java) - default difficulty floors and feature weights.
   - [JsonSupport.java](../shared/src/main/java/com/recommendosu/shared/JsonSupport.java) - shared Jackson mapper configuration.
2. **Core DTOs** (`dto/`)
   - [RecommendationSettings.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationSettings.java) - request filter & scoring settings.
   - [RecommendationConfig.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationConfig.java) - composite score weights and sorting config.
   - [Recommendation.java](../shared/src/main/java/com/recommendosu/shared/dto/Recommendation.java) - single beatmap recommendation payload (including matched-play attribution).
   - [RecommendationResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationResponse.java), [RecommendationPageResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/RecommendationPageResponse.java), & [PlayerProfile.java](../shared/src/main/java/com/recommendosu/shared/dto/PlayerProfile.java) - initial/paged result envelopes and inferred player profile payload.
   - [FeedbackEvent.java](../shared/src/main/java/com/recommendosu/shared/dto/FeedbackEvent.java) & [DismissedCountResponse.java](../shared/src/main/java/com/recommendosu/shared/dto/DismissedCountResponse.java) - click, preview, and persistent dismiss telemetry payloads.
3. **Supporting DTOs** (`dto/`)
   - Skim `AuthMeResponse`, `LogoutResponse`, `CancelResponse`, `DeleteResponse`, `PresetRequest`, `PresetResponse`, `HealthResponse`, `ErrorResponse`, `ChangelogEntry`, and the `Bot*` request/response records.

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
   - [IntIntMap.java](../backend/src/main/java/com/recommendosu/backend/catalog/IntIntMap.java) & [CatalogBinaryIO.java](../backend/src/main/java/com/recommendosu/backend/catalog/CatalogBinaryIO.java) - compact primitive `int`-to-`int` open-addressing map and streaming `FileChannel`/`MemorySegment` binary I/O helpers.
   - [VariantTable.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTable.java) - compact Structure-of-Arrays catalog store (on-demand osu! mod scaling, dictionary-encoded metadata strings, sparse FL PP, contiguous row layout) and `VariantRows`.
   - [VariantTableLoader.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTableLoader.java) - cold SQLite catalog loader.
   - [VariantTableCache.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTableCache.java) - `.jcache` v6 sidecar serialization and streaming `MemorySegment` loader.
   - [CatalogMetadataService.java](../backend/src/main/java/com/recommendosu/backend/catalog/CatalogMetadataService.java) - startup reader for `catalog_metadata` (`status_synced_at`, with DB mtime fallback).
   - [BeatmapSearchIndex.java](../backend/src/main/java/com/recommendosu/backend/catalog/BeatmapSearchIndex.java) - CSR fuzzy metadata search index.
5. `osu/` - external osu! API v2 client
   - [RateLimiter.java](../backend/src/main/java/com/recommendosu/backend/osu/RateLimiter.java) -> [OsuApiClient.java](../backend/src/main/java/com/recommendosu/backend/osu/OsuApiClient.java) -> [OsuApiClientFactory.java](../backend/src/main/java/com/recommendosu/backend/osu/OsuApiClientFactory.java)
6. `auth/` - OAuth2 login & session auth
   - [SessionTokenRepository.java](../backend/src/main/java/com/recommendosu/backend/auth/SessionTokenRepository.java) -> [OsuOAuthService.java](../backend/src/main/java/com/recommendosu/backend/auth/OsuOAuthService.java) -> [CurrentPlayer.java](../backend/src/main/java/com/recommendosu/backend/auth/CurrentPlayer.java), [AuthenticatedPlayer.java](../backend/src/main/java/com/recommendosu/backend/auth/AuthenticatedPlayer.java), [AuthController.java](../backend/src/main/java/com/recommendosu/backend/auth/AuthController.java)
7. `player/` - score collection & play history
   - [ScoreRepository.java](../backend/src/main/java/com/recommendosu/backend/player/ScoreRepository.java), [PlayedBeatmapRepository.java](../backend/src/main/java/com/recommendosu/backend/player/PlayedBeatmapRepository.java) -> [ScoreCollector.java](../backend/src/main/java/com/recommendosu/backend/player/ScoreCollector.java), [PlayedMapsSyncWorker.java](../backend/src/main/java/com/recommendosu/backend/player/PlayedMapsSyncWorker.java)
8. `recommend/` - scoring pipeline, caching & web endpoints
   - [AbilityMath.java](../backend/src/main/java/com/recommendosu/backend/recommend/AbilityMath.java) - recency decay and weighted mean/std math.
   - [ContentSimilarity.java](../backend/src/main/java/com/recommendosu/backend/recommend/ContentSimilarity.java) - 10-feature winsorized z-score similarity (with filter pre-masking), single-variant scorer, and matched-play attribution.
   - [ModPreferences.java](../backend/src/main/java/com/recommendosu/backend/recommend/ModPreferences.java) - player mod affinity scores.
   - [ClassifierInfluence.java](../backend/src/main/java/com/recommendosu/backend/recommend/ClassifierInfluence.java) - NM1–NM5 skill profile alignment.
   - [VariantRanking.java](../backend/src/main/java/com/recommendosu/backend/recommend/VariantRanking.java) - eligible-beatmap pre-masking, candidate filtering, difficulty profiling, composite scoring, and parallel sorting.
   - [ResultCache.java](../backend/src/main/java/com/recommendosu/backend/recommend/ResultCache.java) - in-memory paged result cache.
   - [RecommenderService.java](../backend/src/main/java/com/recommendosu/backend/recommend/RecommenderService.java) -> [RecommendController.java](../backend/src/main/java/com/recommendosu/backend/recommend/RecommendController.java)
9. `feedback/` - interaction telemetry & persistent dismissals
   - [FeedbackRepository.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackRepository.java) -> [FeedbackService.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackService.java) -> [FeedbackController.java](../backend/src/main/java/com/recommendosu/backend/feedback/FeedbackController.java)
10. `preset/` - synced filter presets
    - [AbstractPresetRepository.java](../backend/src/main/java/com/recommendosu/backend/preset/AbstractPresetRepository.java) -> [PlayerPresetRepository.java](../backend/src/main/java/com/recommendosu/backend/preset/PlayerPresetRepository.java) -> [PresetController.java](../backend/src/main/java/com/recommendosu/backend/preset/PresetController.java)
11. `bot/` - internal Discord bot API & Discord-only link/preset tables
    - [DiscordLinkRepository.java](../backend/src/main/java/com/recommendosu/backend/bot/DiscordLinkRepository.java), [DiscordPresetRepository.java](../backend/src/main/java/com/recommendosu/backend/bot/DiscordPresetRepository.java) -> [BotController.java](../backend/src/main/java/com/recommendosu/backend/bot/BotController.java)
12. `system/` - health & changelog
    - [ChangelogService.java](../backend/src/main/java/com/recommendosu/backend/system/ChangelogService.java) (live Markdown parser for `catalog/changelog.md`, extracting optional `<!-- discord ... -->` summaries) -> [SystemController.java](../backend/src/main/java/com/recommendosu/backend/system/SystemController.java)
13. *(Optional CLI)* [BenchmarkRunner.java](../backend/src/main/java/com/recommendosu/backend/BenchmarkRunner.java), [VariantTableScaler.java](../backend/src/main/java/com/recommendosu/backend/catalog/VariantTableScaler.java), & [RecommenderEvaluator.java](../backend/src/main/java/com/recommendosu/backend/recommend/RecommenderEvaluator.java) - unified interactive offline benchmark, scaled load simulator, and reproducible temporal-holdout recommender evaluator (see [EVALUATION.md](EVALUATION.md)).

### C. Test suite (`backend/src/test/java/com/recommendosu/backend/`)
14. Shared fixture: [TestCatalogBuilder.java](../backend/src/test/java/com/recommendosu/backend/TestCatalogBuilder.java) - builds temporary SQLite catalogs and `app.db` instances for tests.
15. Core algorithm & ranking tests: [ScoringMathAndFailedScoresTest.java](../backend/src/test/java/com/recommendosu/backend/ScoringMathAndFailedScoresTest.java), [ContentSimilarityTest.java](../backend/src/test/java/com/recommendosu/backend/ContentSimilarityTest.java), [ModPreferencesTest.java](../backend/src/test/java/com/recommendosu/backend/ModPreferencesTest.java), [VariantRankingTest.java](../backend/src/test/java/com/recommendosu/backend/VariantRankingTest.java), [AlgorithmAndIndexEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/AlgorithmAndIndexEdgeCasesTest.java), [RecommenderEvaluatorTest.java](../backend/src/test/java/com/recommendosu/backend/RecommenderEvaluatorTest.java).
16. Catalog, persistence & service tests: [DatabaseCatalogCacheAndChangelogTest.java](../backend/src/test/java/com/recommendosu/backend/DatabaseCatalogCacheAndChangelogTest.java), [SearchAndInfrastructureTest.java](../backend/src/test/java/com/recommendosu/backend/SearchAndInfrastructureTest.java), [ScoreCollectorAndApiClientTest.java](../backend/src/test/java/com/recommendosu/backend/ScoreCollectorAndApiClientTest.java), [FeedbackAndPlayedMapsTest.java](../backend/src/test/java/com/recommendosu/backend/FeedbackAndPlayedMapsTest.java), [ExperimentalFeaturesTest.java](../backend/src/test/java/com/recommendosu/backend/ExperimentalFeaturesTest.java), [CoreServicesAndCatalogEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/CoreServicesAndCatalogEdgeCasesTest.java), [BackendOptimizationsTest.java](../backend/src/test/java/com/recommendosu/backend/BackendOptimizationsTest.java).
17. Controller, auth & integration tests: [BackendIntegrationTest.java](../backend/src/test/java/com/recommendosu/backend/BackendIntegrationTest.java), [SwaggerDisabledTest.java](../backend/src/test/java/com/recommendosu/backend/SwaggerDisabledTest.java), [SharedConstantsAndFrontendContractTest.java](../backend/src/test/java/com/recommendosu/backend/SharedConstantsAndFrontendContractTest.java), [ControllerAuthAndApiEdgeCasesTest.java](../backend/src/test/java/com/recommendosu/backend/ControllerAuthAndApiEdgeCasesTest.java).

---

## 3. `bot/` - Discord Bot

Base path: `bot/src/main/java/com/recommendosu/bot/`

1. [BackendClient.java](../bot/src/main/java/com/recommendosu/bot/BackendClient.java) - HTTP client calling `BotController`.
2. [BotCommands.java](../bot/src/main/java/com/recommendosu/bot/BotCommands.java) - Discord slash-command definitions and option constants.
3. [BotOptions.java](../bot/src/main/java/com/recommendosu/bot/BotOptions.java) - slash-command option parsing and preset overrides into `RecommendationSettings`.
4. [BotFormatter.java](../bot/src/main/java/com/recommendosu/bot/BotFormatter.java) - Discord markdown, embed, preset summary, prediction bar, and profile formatting.
5. [PaginationSession.java](../bot/src/main/java/com/recommendosu/bot/PaginationSession.java) - interactive recommendation pagination state, button action parsing, and page rendering.
6. [BotHelp.java](../bot/src/main/java/com/recommendosu/bot/BotHelp.java) & [BotChangelog.java](../bot/src/main/java/com/recommendosu/bot/BotChangelog.java) - `/help` and `/changelog` embed builders (prefers explicit Discord summaries, sanitizes/shortens full Markdown within Discord limits).
7. [RecommendOsuBot.java](../bot/src/main/java/com/recommendosu/bot/RecommendOsuBot.java) - JDA 6 listener wiring slash commands, pagination sessions, and preset autocomplete.
8. **Test suite** (`bot/src/test/java/com/recommendosu/bot/`): [BotOptionsFormattingTest.java](../bot/src/test/java/com/recommendosu/bot/BotOptionsFormattingTest.java), [BotClientAndHelpTest.java](../bot/src/test/java/com/recommendosu/bot/BotClientAndHelpTest.java), [BotChangelogTest.java](../bot/src/test/java/com/recommendosu/bot/BotChangelogTest.java), [RecommendOsuBotTest.java](../bot/src/test/java/com/recommendosu/bot/RecommendOsuBotTest.java).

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
   - [storage.ts](../frontend/src/utils/storage.ts) - safe `localStorage`/`sessionStorage` read/write helpers.
   - [recommendation.ts](../frontend/src/utils/recommendation.ts) - default settings builder, excluded mods, and shared formatting/key helpers.
   - [filters.ts](../frontend/src/utils/filters.ts) - single-source filter schema driving defaults, sanitization, equality, URL encoding/parsing, preset persistence, and active-filter summaries.
   - [virtualScroll.ts](../frontend/src/utils/virtualScroll.ts) - capped-height virtual scroll compression helpers keeping DOM coordinates below browser `float32` and max-height limits on 100k–10M row lists.
4. `hooks/`
   - [useAuth.ts](../frontend/src/hooks/useAuth.ts) - session query and logout mutation.
   - [useTimerMap.ts](../frontend/src/hooks/useTimerMap.ts) - shared `useTimerMap` and `useTimeout` hooks with automatic unmount cleanup.
   - [useFilterPresets.ts](../frontend/src/hooks/useFilterPresets.ts) - saved preset state and active match detection.
   - [useFeedbackToasts.ts](../frontend/src/hooks/useFeedbackToasts.ts) - timed feedback toast and undo toast queue management.
   - [useDismissMutations.ts](../frontend/src/hooks/useDismissMutations.ts) - optimistic dismiss/undo mutations and dismiss animation state.
   - [useRecommendationResults.ts](../frontend/src/hooks/useRecommendationResults.ts) - recommendation runs, cancellation, sparse paging, and debounced search.

### B. App shell & workspace page
5. [main.tsx](../frontend/src/main.tsx) -> [App.tsx](../frontend/src/App.tsx) - router, lazy chunks, and route error boundaries.
6. Shell & auth (`components/`): [PageShell.tsx](../frontend/src/components/PageShell.tsx), [PageErrorBoundary.tsx](../frontend/src/components/PageErrorBoundary.tsx), [AuthScreen.tsx](../frontend/src/components/AuthScreen.tsx).
7. [RecommendationsPage.tsx](../frontend/src/pages/RecommendationsPage.tsx) - main workspace tying together header, search, presets, results, score breakdown, and toasts.

### C. UI components
8. Header, modals & settings (`components/` and `components/recommendations/`)
   - [SiteHeader.tsx](../frontend/src/components/SiteHeader.tsx), [RecommendationSettingsModal.tsx](../frontend/src/components/recommendations/RecommendationSettingsModal.tsx), [PlayerProfilePanel.tsx](../frontend/src/components/recommendations/PlayerProfilePanel.tsx), [RecommendationOverlays.tsx](../frontend/src/components/recommendations/RecommendationOverlays.tsx)
   - [NumberInput.tsx](../frontend/src/components/NumberInput.tsx), [BasicOptions.tsx](../frontend/src/components/BasicOptions.tsx), [StatusOptions.tsx](../frontend/src/components/StatusOptions.tsx), [ModCheckboxes.tsx](../frontend/src/components/ModCheckboxes.tsx), [ModOptions.tsx](../frontend/src/components/ModOptions.tsx), [CandidateFilters.tsx](../frontend/src/components/CandidateFilters.tsx), [TuningOptions.tsx](../frontend/src/components/TuningOptions.tsx)
9. Search, presets, results & audio (`components/recommendations/`)
   - [PresetSaveControl.tsx](../frontend/src/components/recommendations/PresetSaveControl.tsx) -> [FilterPresetBar.tsx](../frontend/src/components/recommendations/FilterPresetBar.tsx) -> [RecommendationSearchBar.tsx](../frontend/src/components/recommendations/RecommendationSearchBar.tsx)
   - [AudioPreview.tsx](../frontend/src/components/recommendations/AudioPreview.tsx) -> [RecommendationRow.tsx](../frontend/src/components/recommendations/RecommendationRow.tsx), [VirtualScrollbar.tsx](../frontend/src/components/recommendations/VirtualScrollbar.tsx) -> [RecommendationBody.tsx](../frontend/src/components/recommendations/RecommendationBody.tsx)
10. Static & info pages (`components/` and `pages/`)
    - [ContentPage.tsx](../frontend/src/components/ContentPage.tsx) -> [About.tsx](../frontend/src/pages/About.tsx), [Changelog.tsx](../frontend/src/pages/Changelog.tsx) (Markdown renderer with collapsible `### Technical notes` disclosures), [LegalPage.tsx](../frontend/src/pages/LegalPage.tsx).

### D. Test suite (`frontend/tests/`)
11. Harness & utilities: [setup.ts](../frontend/tests/setup.ts), [helpers.tsx](../frontend/tests/helpers.tsx), [filters.test.ts](../frontend/tests/filters.test.ts), [virtualScroll.test.ts](../frontend/tests/virtualScroll.test.ts), [client.test.ts](../frontend/tests/client.test.ts).
12. Settings, search, hooks & recommendation components: [SettingsComponents.test.tsx](../frontend/tests/SettingsComponents.test.tsx), [SearchAndPresets.test.tsx](../frontend/tests/SearchAndPresets.test.tsx), [useRecommendationResults.test.tsx](../frontend/tests/useRecommendationResults.test.tsx), [AudioPreview.test.tsx](../frontend/tests/AudioPreview.test.tsx), [RecommendationRow.test.tsx](../frontend/tests/RecommendationRow.test.tsx), [RecommendationBody.test.tsx](../frontend/tests/RecommendationBody.test.tsx).
13. Shell, pages & routing: [PageErrorBoundary.test.tsx](../frontend/tests/PageErrorBoundary.test.tsx), [Changelog.test.tsx](../frontend/tests/Changelog.test.tsx), [LegalPages.test.tsx](../frontend/tests/LegalPages.test.tsx), [RecommendationsPage.test.tsx](../frontend/tests/RecommendationsPage.test.tsx), [App.test.tsx](../frontend/tests/App.test.tsx).

---

# Part II: Offline Python Pipelines

These two modules run offline on a development machine rather than on the live VPS. Read `classifier/` first if you want to understand how NM1–NM5 predictions are produced before `catalog/` stores them into `recommender.db`.

## 5. `classifier/` - NM1–NM5 Beatmap Skill Classifier

Base path: `classifier/`

### A. Dataset collection
1. `dot_osu_extract/`
   - [osucollector_scraper.py](../classifier/dot_osu_extract/osucollector_scraper.py) - scrapes tournament-slot collections from osu!collector into per-slot ID lists.
   - [downloader_backoff.py](../classifier/dot_osu_extract/downloader_backoff.py) - downloads `.osu` files for each ID list with rate-limit backoff.
   - [dataset_analysis.ipynb](../classifier/dataset_analysis.ipynb) - Polars + Colab-ready exploratory data analysis of beatmap distributions, mod physics, tournament slot fingerprints, and cross-slot versatility.

### B. Feature engineering, model training & inference
2. `core/`
   - [features.py](../classifier/core/features.py) - single-pass `.osu` parser and rhythm/aim/slider/stream feature extractor.
   - [training_data.py](../classifier/core/training_data.py) - scans slot-named `.osu` directories (`data/expanded/<SLOT>/`, `data/curated/<SLOT>/`) into multi-label slot mappings.
   - [model.py](../classifier/core/model.py) - joint multi-output XGBoost + 2-layer PyTorch `SmallMLP` (exported to pure-NumPy `.npz` weights).
   - [inference.py](../classifier/core/inference.py) - loads the 50/50 XGBoost + `NumpyMLP` ensemble for single-map and batched CPU inference.
3. Entrypoints & analysis
   - [train_classifier.py](../classifier/train_classifier.py) - 5-fold grouped-CV training CLI computing NM/HD/HR/DT `rosu-pp-py` stats + `.osu` features directly from slot folders in one pass.
   - [classify_beatmap.py](../classifier/classify_beatmap.py) - interactive CLI to download and classify any osu! beatmap ID.
   - [model_evaluation.ipynb](../classifier/model_evaluation.ipynb) - Polars + Colab-ready evaluation notebook for inspecting fold metrics and class behavior.

### C. Test suite (`classifier/tests/`)
4. Shared fixtures: [conftest.py](../classifier/tests/conftest.py).
5. Collection & downloader tests: [test_osucollector_scraper.py](../classifier/tests/test_osucollector_scraper.py), [test_downloader_backoff.py](../classifier/tests/test_downloader_backoff.py).
6. Feature, training & inference tests: [test_classifier_features.py](../classifier/tests/test_classifier_features.py), [test_classifier_features_extra.py](../classifier/tests/test_classifier_features_extra.py), [test_train_classifier.py](../classifier/tests/test_train_classifier.py), [test_classifier_inference.py](../classifier/tests/test_classifier_inference.py), [test_classify_beatmap.py](../classifier/tests/test_classify_beatmap.py).

---

## 6. `catalog/` - Offline Catalog Database Builder

Base path: `catalog/`

### A. Shared parsing, mod calculation & SQLite primitives (`db_setup/`)
1. [parser.py](../catalog/db_setup/parser.py) - decodes and parses `.osu` bytes/files into base metadata, timing points, and object counts.
2. [beatmap_mods.py](../catalog/db_setup/beatmap_mods.py) - canonical `MOD_VARIANTS` (20 combinations), `rosu-pp-py` (`lazer=True`) difficulty/PP calculation, effective mod-stat formulas, and `build_variant_stats()`.
3. [db_table_creation.py](../catalog/db_setup/db_table_creation.py) - schema definitions for the immutable catalog DB (`recommender.db`); [migrate.sql](../catalog/db_setup/migrate.sql) is a one-off migration script copying player score/play tables into `app.db`.
4. [db_insertion.py](../catalog/db_setup/db_insertion.py) - transactional beatmap and mod-variant upserts.

### B. Unified multi-status ingestion & monthly sync (`ingest/`)
5. Storage, control plane & progress
   - [osu_codec.py](../catalog/ingest/osu_codec.py) - RFC 8878 Zstandard compression helper (`compression.zstd` on Python 3.14+ with `zstandard`/`zlib` fallback).
   - [shard_store.py](../catalog/ingest/shard_store.py) - `OsuShardStore` managing 16 compressed SQLite shards (`beatmap_id % 16`, `ROWID`, 4 KiB pages) with MD5 integrity checks.
   - [state_db.py](../catalog/ingest/state_db.py) - `IngestStateDB` SQLite WAL control plane tracking per-beatmap status, checksums, sync checkpoints, fetch/compute state, and quarantine causes.
   - [progress.py](../catalog/ingest/progress.py) - hybrid progress tracking (`tqdm` on interactive TTY + rotating structured file/non-TTY heartbeat logs).
6. Pipeline stages & CLI
   - [api_sync.py](../catalog/ingest/api_sync.py) - Stage 1 osu! API v2 client (`nsfw=true` default), resumable initial chronological crawl, and 4-pass monthly sync (delta updates, volatile status batch checks, recent ranked/loved, rolling graveyard liveness sweep).
   - [fetcher.py](../catalog/ingest/fetcher.py) - Stage 2 streaming multi-worker direct `.osu` fetcher (`osu.ppy.sh` + `osu.direct` via pooled `requests.Session`, gzip decompression, rate-limit header awareness, rolling 24h caps, cross-mirror failover, strict MD5 verification, and shared `download_osu_bytes()` helper).
   - [incremental_builder.py](../catalog/ingest/incremental_builder.py) - Stage 3 incremental `rosu-pp-py` (`lazer=True`) 20-mod difficulty pool (hard per-map timeouts + `is_suspicious()` guard), `beatmaps.last_updated_date` (`YYYYMMDD`) & `catalog_metadata('status_synced_at')` stamping, fast `status_dirty` SQL updates, in-memory batched NM1–NM5 inference (`reclassify_catalog()`), and full-beatmap quarantine.
   - [cli.py](../catalog/ingest/cli.py) - unified CLI (`sync`, `fetch`, `build`, `reclassify`, `status`, `quarantine`).
   - [catalog_analysis.ipynb](../catalog/catalog_analysis.ipynb) - Polars + Colab-ready full-catalog EDA notebook covering status/era trends (2007-2026), 20-mod PP physics, NM1-NM5 skill landscape, and mapper fingerprints.
   - [censor_app_db.py](../catalog/censor_app_db.py), [recommender_eval_results.json](../catalog/recommender_eval_results.json), & [recommender_evaluation.ipynb](../catalog/recommender_evaluation.ipynb) - production `app.db` sanitizer (purging auth/PII/preset tables, pseudonymizing IDs, and running `VACUUM`), committed offline temporal-holdout benchmark JSON, and Polars + Colab-ready evaluation notebook.
   - [colab_bootstrap.py](../catalog/colab_bootstrap.py) - zero-dependency Google Colab helper fetching only required dataset files from Google Drive via HTTP `Range` requests.

### C. Test suite (`catalog/tests/`)
7. Parsing, mods, catalog DB & Colab bootstrap tests: [test_parser.py](../catalog/tests/test_parser.py), [test_beatmap_mods.py](../catalog/tests/test_beatmap_mods.py), [test_recommender_db_setup.py](../catalog/tests/test_recommender_db_setup.py), [test_censor_app_db.py](../catalog/tests/test_censor_app_db.py), [test_colab_bootstrap.py](../catalog/tests/test_colab_bootstrap.py).
8. Unified ingestion, sync, build & reclassify tests: [test_ingest_pipeline.py](../catalog/tests/test_ingest_pipeline.py).
