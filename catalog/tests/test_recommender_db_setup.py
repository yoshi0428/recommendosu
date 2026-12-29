"""Fast tests for `catalog/db_setup/{db_table_creation,db_insertion}.py`."""

import sqlite3
from types import SimpleNamespace

from catalog.db_setup import db_insertion, db_table_creation

EXPECTED_CATALOG_TABLES = {
    "beatmaps",
    "beatmap_variants",
    "variant_predictions",
    "classifier_prediction_status",
    "catalog_metadata",
}

EXPECTED_VARIANT_COLUMNS = {
    "variant_id",
    "beatmap_id",
    "mods",
    "star_rating",
    "pp",
    "pp_aim",
    "pp_speed",
    "pp_acc",
    "pp_flashlight",
}


def _tables(db_path):
    with sqlite3.connect(db_path) as conn:
        return {
            r[0]
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")
        }


def test_create_catalog_tables_normalized_schema(tmp_path):
    cat_db = tmp_path / "recommender.db"
    with sqlite3.connect(cat_db) as conn:
        db_table_creation.create_catalog_tables(conn)
        bm_cols = {r[1] for r in conn.execute("PRAGMA table_info(beatmaps)")}
        bv_cols = {r[1] for r in conn.execute("PRAGMA table_info(beatmap_variants)")}

    assert _tables(cat_db) == EXPECTED_CATALOG_TABLES
    assert "max_combo" in bm_cols
    assert bv_cols == EXPECTED_VARIANT_COLUMNS


def test_insert_base_beatmap_and_variant_upserts(tmp_path):
    cat_db = tmp_path / "recommender.db"
    base = {
        "beatmap_id": "12345",
        "beatmapset_id": "6789",
        "title": "Song",
        "artist": "Artist",
        "creator": "Mapper",
        "version": "Insane",
        "preview_time": 1000,
        "hp_drain": 5.0,
        "circle_size": 4.0,
        "od": 8.0,
        "ar": 9.0,
        "slider_multiplier": 1.4,
        "slider_tick": 1.0,
        "bpm": 180.0,
        "min_bpm": 180.0,
        "max_bpm": 180.0,
        "length_seconds": 90.0,
        "object_count": 200,
    }
    diff = SimpleNamespace(
        stars=5.5,
        max_combo=300,
        pp=250.0,
        pp_aim=120.0,
        pp_speed=80.0,
        pp_acc=50.0,
        pp_flashlight=0.0,
    )

    with sqlite3.connect(cat_db) as conn:
        db_table_creation.create_catalog_tables(conn)
        db_insertion.insert_base_beatmap(conn, base, "abc123", 2024, "ranked", max_combo=300)
        vid1, mods1 = db_insertion.insert_variant(conn, "12345", [], diff)
        vid2, mods2 = db_insertion.insert_variant(conn, "12345", ["DT"], diff)
        # Re-inserting ranked as loved preserves ranked status and existing max_combo
        db_insertion.insert_base_beatmap(conn, base, "abc123", 2024, "loved")
        conn.commit()

        assert mods1 == "NM"
        assert mods2 == "DT"
        assert vid1 != vid2
        assert conn.execute(
            "SELECT status, max_combo FROM beatmaps WHERE beatmap_id = '12345'"
        ).fetchone() == ("ranked", 300)
        assert conn.execute(
            "SELECT star_rating, pp, pp_aim, pp_speed, pp_acc, pp_flashlight "
            "FROM beatmap_variants WHERE variant_id = ?",
            (vid2,),
        ).fetchone() == (5.5, 250.0, 120.0, 80.0, 50.0, 0.0)
