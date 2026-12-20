"""
Fast tests for classifier/db_setup/populate.py.

Uses synthetic .osu files and a stubbed difficulty calculator so we verify:
  - Simultaneous population of curated_collection.db and expanded_collection.db
  - MD5 deduplication across collections and multi-slot folders
  - Support for curated's DT2_and_DT3 slot column
  - Multi-category removal on curated vs preservation on expanded
  - Single-target override mode (--db / --data-dir)
"""

import sqlite3
from types import SimpleNamespace

import pytest

from classifier.core.training_data import get_tournament_label_sets
from classifier.db_setup import populate


@pytest.fixture
def difficulty_calls(monkeypatch):
    calls = []

    def _calc(file_path, mods, _star_calculator):
        calls.append((file_path, tuple(mods)))
        return SimpleNamespace(
            stars=5.5 + 0.2 * len(mods),
            max_combo=50,
            pp=200.0,
            pp_aim=100.0,
            pp_speed=50.0,
            pp_acc=50.0,
            pp_flashlight=0.0,
        )

    monkeypatch.setattr(populate, "VersionAwareOsuCalculator", lambda: object())
    monkeypatch.setattr(populate, "calculate_difficulty", _calc)
    return calls


def test_simultaneous_populate_deduplicates_and_cleans_curated(tmp_path, write_osu, difficulty_calls):
    curated_dir = tmp_path / "data" / "curated"
    expanded_dir = tmp_path / "data" / "expanded"
    curated_db = tmp_path / "curated_collection.db"
    expanded_db = tmp_path / "expanded_collection.db"

    # Map 100: identical file in curated/NM1, expanded/NM1, and expanded/NM3 (should compute once!)
    write_osu(curated_dir / "NM1" / "100.osu", seed=1, beatmapset_id=1001)
    write_osu(expanded_dir / "NM1" / "100.osu", seed=1, beatmapset_id=1001)
    write_osu(expanded_dir / "NM3" / "100.osu", seed=1, beatmapset_id=1001)

    # Map 200: curated-only DT2_and_DT3 map
    write_osu(curated_dir / "DT2_and_DT3" / "200.osu", seed=2, beatmapset_id=1002)

    # Map 300: multi-slot map in curated (NM1 + HD2) -> should be cleaned out of curated_collection.db
    write_osu(curated_dir / "NM1" / "300.osu", seed=3, beatmapset_id=1003)
    write_osu(curated_dir / "HD2" / "300.osu", seed=3, beatmapset_id=1003)

    # Map 400: expanded-only NM2 map
    write_osu(expanded_dir / "NM2" / "400.osu", seed=4, beatmapset_id=1004)

    populate.main(
        curated_db=curated_db,
        curated_dir=curated_dir,
        expanded_db=expanded_db,
        expanded_dir=expanded_dir,
        num_workers=1,
    )

    # 4 unique .osu files x 4 mods = 16 calls (NOT 7 files x 4 = 28 calls).
    assert len(difficulty_calls) == 16

    with sqlite3.connect(curated_db) as conn:
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        assert "beatmap_vectors" not in tables
        # Map 300 had 2 slots (NM1 + HD2), so clean_multicategory_maps.sql removed it.
        assert get_tournament_label_sets(conn.cursor()) == {"100": ("nm1",), "200": ("dt2_and_dt3",)}

    with sqlite3.connect(expanded_db) as conn:
        # Map 100 keeps both NM1 and NM3 in expanded_collection.db.
        assert get_tournament_label_sets(conn.cursor()) == {"100": ("nm1", "nm3"), "400": ("nm2",)}


def test_single_target_override_mode(tmp_path, write_osu, difficulty_calls):
    custom_dir = tmp_path / "custom"
    custom_db = tmp_path / "custom.db"
    write_osu(custom_dir / "NM4" / "500.osu", seed=5, beatmapset_id=1005)
    write_osu(custom_dir / "NM5" / "500.osu", seed=5, beatmapset_id=1005)

    populate.main(database_path=custom_db, root_dir=custom_dir, keep_multicategory=True, num_workers=1)

    assert len(difficulty_calls) == 4  # Deduplicated across NM4 and NM5
    with sqlite3.connect(custom_db) as conn:
        assert get_tournament_label_sets(conn.cursor()) == {"500": ("nm4", "nm5")}
