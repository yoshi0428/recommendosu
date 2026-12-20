"""
Fast tests for catalog/db_setup/{db_table_creation,populate}.py.

Verifies the immutable catalog DB vs. mutable app DB split:
  - create_catalog_tables creates ONLY catalog tables (no player/auth/feedback tables)
  - create_app_tables creates ONLY mutable runtime tables + score indexes
  - populate_databases builds both DBs separately, finalizes the catalog DB in DELETE
    journal mode, preserves existing app.db rows, rejects identical paths, and honors
    app_db_path=None (--no-app-db)
"""

import sqlite3
from types import SimpleNamespace

import pytest

from catalog.db_setup import db_table_creation, populate

EXPECTED_CATALOG_TABLES = {
    "beatmaps",
    "beatmap_variants",
    "variant_predictions",
    "classifier_prediction_status",
}

EXPECTED_APP_TABLES = {
    "sessions",
    "oauth_tokens",
    "oauth_states",
    "feedback_events",
    "scores",
    "played_beatmaps",
    "played_beatmaps_sync",
    "discord_links",
}


def _tables(db_path):
    with sqlite3.connect(db_path) as conn:
        tables = {
            r[0]
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")
        }
    return tables


def _write_osu(path, beatmap_id, beatmapset_id):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        "osu file format v14\n\n[General]\nMode: 0\nPreviewTime: 1000\n\n"
        f"[Metadata]\nTitle:Song\nArtist:Artist\nCreator:Mapper\nVersion:Insane\n"
        f"BeatmapID:{beatmap_id}\nBeatmapSetID:{beatmapset_id}\n\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:8\nApproachRate:9\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n\n"
        "[HitObjects]\n100,100,1000,5,0,0:0:0:0:\n200,150,2000,1,0,0:0:0:0:\n"
    )


def _fake_difficulty(_file_path, mods, _star_calculator):
    return SimpleNamespace(
        stars=5.0 + 0.1 * len(mods),
        max_combo=100,
        pp=200.0,
        pp_aim=100.0,
        pp_speed=50.0,
        pp_acc=50.0,
        pp_flashlight=0.0,
    )


def test_schema_separation(tmp_path):
    cat_db = tmp_path / "recommender.db"
    app_db = tmp_path / "app.db"

    with sqlite3.connect(cat_db) as conn:
        db_table_creation.create_catalog_tables(conn)
    with sqlite3.connect(app_db) as conn:
        db_table_creation.create_app_tables(conn)
        indexes = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='index'")}

    assert _tables(cat_db) == EXPECTED_CATALOG_TABLES
    assert _tables(app_db) == EXPECTED_APP_TABLES
    assert EXPECTED_CATALOG_TABLES.isdisjoint(EXPECTED_APP_TABLES)
    assert {
        "idx_feedback_checked_created",
        "idx_feedback_played_created",
        "idx_scores_beatmap",
        "idx_scores_player_beatmap",
        "idx_scores_player_created",
    }.issubset(indexes)
    assert "idx_scores_player" not in indexes


def test_populate_creates_separate_catalog_and_app_dbs(tmp_path, monkeypatch):
    data_dir = tmp_path / "data"
    _write_osu(data_dir / "Ranked" / "2024" / "map.osu", beatmap_id=12345, beatmapset_id=6789)

    cat_db = tmp_path / "recommender.db"
    app_db = tmp_path / "app.db"
    overrides = tmp_path / "overrides.csv"
    overrides.write_text("md5,beatmap_id,beatmapset_id,ar\n")

    monkeypatch.setattr(populate, "VersionAwareOsuCalculator", lambda: object())
    monkeypatch.setattr(populate, "calculate_difficulty", _fake_difficulty)

    res = populate.populate_databases(
        db_path=cat_db,
        app_db_path=app_db,
        data_dir=data_dir,
        overrides_path=overrides,
        api_cache_path=tmp_path / "cache.json",
        workers=1,
        log_dir=tmp_path / "logs",
    )
    assert res == {"standard": 1, "rejected": 0, "inserted": 1, "failed": 0}
    assert _tables(cat_db) == EXPECTED_CATALOG_TABLES
    assert _tables(app_db) == EXPECTED_APP_TABLES

    with sqlite3.connect(cat_db) as conn:
        assert conn.execute("PRAGMA journal_mode").fetchone()[0].lower() == "delete"
        assert conn.execute("SELECT COUNT(*) FROM beatmaps").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM beatmap_variants").fetchone()[0] == len(populate.MOD_VARIANTS)

    with sqlite3.connect(app_db) as conn:
        assert conn.execute("PRAGMA journal_mode").fetchone()[0].lower() == "wal"
        # Seed a user row and confirm re-initializing app_db preserves it.
        conn.execute("INSERT INTO discord_links VALUES (1, 100, 'player', '2026-01-01')")
        conn.commit()

    populate.initialize_app_database(app_db)
    with sqlite3.connect(app_db) as conn:
        assert conn.execute("SELECT COUNT(*) FROM discord_links").fetchone()[0] == 1


def test_populate_rejects_same_path_and_supports_no_app_db(tmp_path, monkeypatch):
    data_dir = tmp_path / "data"
    _write_osu(data_dir / "Ranked" / "2024" / "map.osu", beatmap_id=999, beatmapset_id=888)
    overrides = tmp_path / "overrides.csv"
    overrides.write_text("md5,beatmap_id,beatmapset_id,ar\n")

    same_db = tmp_path / "same.db"
    with pytest.raises(ValueError, match="separate database files"):
        populate.populate_databases(
            db_path=same_db, app_db_path=same_db, data_dir=data_dir, overrides_path=overrides, workers=1
        )

    monkeypatch.setattr(populate, "VersionAwareOsuCalculator", lambda: object())
    monkeypatch.setattr(populate, "calculate_difficulty", _fake_difficulty)

    cat_only = tmp_path / "catalog_only.db"
    populate.populate_databases(
        db_path=cat_only,
        app_db_path=None,
        data_dir=data_dir,
        overrides_path=overrides,
        api_cache_path=tmp_path / "cache.json",
        workers=1,
        log_dir=tmp_path / "logs",
    )
    assert _tables(cat_only) == EXPECTED_CATALOG_TABLES
