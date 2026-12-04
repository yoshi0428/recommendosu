"""
Fast tests for beatmap_classifier/classifier_db_setup/populate.py.

Uses synthetic .osu files and a stubbed difficulty calculator so we verify:
  - Simultaneous population of curated_collection.db and expanded_collection.db
  - MD5 deduplication across collections and multi-slot folders
  - Support for curated's DT2_and_DT3 slot column
  - Multi-category removal on curated vs preservation on expanded
  - Single-target override mode (--db / --data-dir)
"""

import sqlite3
from types import SimpleNamespace

from beatmap_classifier.classifier.training_data import get_tournament_label_sets
from beatmap_classifier.classifier_db_setup import populate


def _write_osu(path, seed=0):
    path.parent.mkdir(parents=True, exist_ok=True)
    objects = "\n".join(
        f"{100 + 20 * (i % 5) + seed},{100 + 15 * (i % 4)},{1000 + 250 * i},{5 if i == 0 else 1},0,0:0:0:0:"
        for i in range(10)
    )
    path.write_text(
        "osu file format v14\n\n[General]\nMode: 0\n\n"
        f"[Metadata]\nBeatmapID:{path.stem}\nBeatmapSetID:{1000 + seed}\n\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:8\nApproachRate:9\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n\n"
        f"[HitObjects]\n{objects}\n"
    )


def _fake_difficulty(calls):
    def _calc(file_path, mods, star_calculator):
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

    return _calc


def test_simultaneous_populate_deduplicates_and_cleans_curated(tmp_path, monkeypatch):
    curated_dir = tmp_path / "data" / "curated"
    expanded_dir = tmp_path / "data" / "expanded"
    curated_db = tmp_path / "curated_collection.db"
    expanded_db = tmp_path / "expanded_collection.db"

    # Map 100: identical file in curated/NM1, expanded/NM1, and expanded/NM3 (should compute once!)
    _write_osu(curated_dir / "NM1" / "100.osu", seed=1)
    _write_osu(expanded_dir / "NM1" / "100.osu", seed=1)
    _write_osu(expanded_dir / "NM3" / "100.osu", seed=1)

    # Map 200: curated-only DT2_and_DT3 map
    _write_osu(curated_dir / "DT2_and_DT3" / "200.osu", seed=2)

    # Map 300: multi-slot map in curated (NM1 + HD2) -> should be cleaned out of curated_collection.db
    _write_osu(curated_dir / "NM1" / "300.osu", seed=3)
    _write_osu(curated_dir / "HD2" / "300.osu", seed=3)

    # Map 400: expanded-only NM2 map
    _write_osu(expanded_dir / "NM2" / "400.osu", seed=4)

    calls = []
    monkeypatch.setattr(populate, "VersionAwareOsuCalculator", lambda: object())
    monkeypatch.setattr(populate, "calculate_difficulty", _fake_difficulty(calls))

    populate.main(
        curated_db=curated_db,
        curated_dir=curated_dir,
        expanded_db=expanded_db,
        expanded_dir=expanded_dir,
        num_workers=1,
    )

    # 4 unique .osu files x 4 mods = 16 calls (NOT 7 files x 4 = 28 calls).
    assert len(calls) == 16

    with sqlite3.connect(curated_db) as conn:
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        assert "beatmap_vectors" not in tables
        cur_labels = get_tournament_label_sets(conn.cursor())
        # Map 300 had 2 slots (NM1 + HD2), so clean_multicategory_maps.sql removed it.
        assert cur_labels == {"100": ("nm1",), "200": ("dt2_and_dt3",)}

    with sqlite3.connect(expanded_db) as conn:
        exp_labels = get_tournament_label_sets(conn.cursor())
        # Map 100 keeps both NM1 and NM3 in expanded_collection.db.
        assert exp_labels == {"100": ("nm1", "nm3"), "400": ("nm2",)}


def test_single_target_override_mode(tmp_path, monkeypatch):
    custom_dir = tmp_path / "custom"
    custom_db = tmp_path / "custom.db"
    _write_osu(custom_dir / "NM4" / "500.osu", seed=5)
    _write_osu(custom_dir / "NM5" / "500.osu", seed=5)

    calls = []
    monkeypatch.setattr(populate, "VersionAwareOsuCalculator", lambda: object())
    monkeypatch.setattr(populate, "calculate_difficulty", _fake_difficulty(calls))

    populate.main(database_path=custom_db, root_dir=custom_dir, keep_multicategory=True, num_workers=1)

    assert len(calls) == 4  # Deduplicated across NM4 and NM5
    with sqlite3.connect(custom_db) as conn:
        assert get_tournament_label_sets(conn.cursor()) == {"500": ("nm4", "nm5")}
