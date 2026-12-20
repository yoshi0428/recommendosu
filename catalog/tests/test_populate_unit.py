import sqlite3
import sys
from unittest.mock import MagicMock

import pytest

from catalog.db_setup import populate
from catalog.db_setup.db_table_creation import create_catalog_tables


def test_process_difficulty_returns_failure_when_variant_fails(monkeypatch):
    def fake_calc(path, mods, calc):
        return None if mods == ["HR"] else MagicMock()

    monkeypatch.setattr(populate, "calculate_difficulty", fake_calc)
    res = populate.process_difficulty("map.osu")
    assert res == {"success": False, "file_path": "map.osu", "failed_variant": "HR"}


def test_make_api_client_authenticates(monkeypatch):
    fake_client = MagicMock()
    monkeypatch.setattr("catalog.db_setup.osu_api.AppOsuAPIClient", lambda: fake_client)
    client = populate.make_api_client()
    assert client is fake_client
    fake_client.authenticate.assert_called_once()


def test_insert_file_error_and_fallback_branches(tmp_path, monkeypatch):
    conn = sqlite3.connect(":memory:")
    create_catalog_tables(conn)

    # 1. Difficulty failure
    assert populate.insert_file(
        conn, "x.osu", {"success": False, "failed_variant": "DT"}, {}
    ) == "failed: difficulty calculation (DT)"

    # 2. Parser raises exception
    monkeypatch.setattr(populate, "parse_osu_file", lambda _p: (_ for _ in ()).throw(ValueError("bad file")))
    assert populate.insert_file(conn, "x.osu", {"success": True, "variant_results": {}}, {}).startswith(
        "failed: parser error ValueError: bad file"
    )

    # 3. Parser returns None (non-standard)
    monkeypatch.setattr(populate, "parse_osu_file", lambda _p: None)
    assert populate.insert_file(conn, "x.osu", {"success": True, "variant_results": {}}, {}) == (
        "skipped: parser rejected file (not osu!standard)"
    )

    # 4. Missing AR fallback + DB insert error rolls back SAVEPOINT
    osu_path = tmp_path / "Ranked" / "2024" / "map.osu"
    osu_path.parent.mkdir(parents=True)
    osu_path.write_text("")

    monkeypatch.setattr(
        populate,
        "parse_osu_file",
        lambda _p: {
            "beatmap_id": "10",
            "beatmapset_id": "20",
            "title": "T",
            "artist": "A",
            "creator": "C",
            "version": "V",
            "ar": None,
            "od": 8.0,
            "circle_size": 4.0,
            "hp_drain": 5.0,
            "bpm": 180.0,
            "min_bpm": 180.0,
            "max_bpm": 180.0,
            "length_seconds": 60.0,
            "object_count": 100,
            "preview_time": 0,
            "slider_multiplier": 1.4,
            "slider_tick": 1.0,
            "mode": 0,
        },
    )
    monkeypatch.setattr(
        populate,
        "insert_base_beatmap",
        lambda *_args, **_kwargs: (_ for _ in ()).throw(sqlite3.IntegrityError("dup")),
    )
    outcome = populate.insert_file(
        conn,
        osu_path,
        {"success": True, "variant_results": {}},
        {"beatmap_id": "10", "beatmapset_id": None, "ar": None, "md5": "abc"},
    )
    assert outcome.startswith("failed: insert IntegrityError: dup")
    conn.close()


def test_insert_tasks_empty_returns_zero():
    assert populate._insert_tasks(None, [], {}, {}, [], workers=1) == (0, 0)


def test_populate_databases_same_db_raises(tmp_path):
    db = tmp_path / "same.db"
    with pytest.raises(ValueError, match="must be separate database files"):
        populate.populate_databases(db_path=db, app_db_path=db)


def test_populate_databases_resolve_only_with_seed_and_failed_insert(tmp_path, monkeypatch):
    data_dir = tmp_path / "data" / "Ranked" / "2024"
    data_dir.mkdir(parents=True)
    ok_osu = data_dir / "ok.osu"
    ok_osu.write_text(
        "osu file format v14\n[General]\nMode: 0\n"
        "[Metadata]\nBeatmapID:101\nBeatmapSetID:201\n"
        "[Difficulty]\nOverallDifficulty:8\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n[HitObjects]\n100,100,0,1,0\n200,100,500,1,0\n"
    )
    bad_osu = data_dir / "bad.osu"
    bad_osu.write_text(
        "osu file format v14\n[General]\nMode: 0\n"
        "[Metadata]\nBeatmapID:0\nBeatmapSetID:202\n"
        "[Difficulty]\nApproachRate:9\n"
    )

    # Build a seed DB
    seed_db = tmp_path / "seed.db"
    sconn = sqlite3.connect(seed_db)
    create_catalog_tables(sconn)
    sconn.commit()
    sconn.close()

    # Mock ChecksumLookup to avoid network
    class OfflineLookup:
        def __init__(self, *_a, **_kw):
            pass

        def __call__(self, _md5):
            return {"result": "not_found"}

    monkeypatch.setattr(populate, "ChecksumLookup", OfflineLookup)

    log_dir = tmp_path / "logs"
    summary = populate.populate_databases(
        db_path=tmp_path / "cat.db",
        app_db_path=None,
        data_dir=tmp_path / "data",
        seed_db=seed_db,
        overrides_path=None,
        api_cache_path=tmp_path / "cache.json",
        resolve_only=True,
        workers=1,
        log_dir=log_dir,
    )
    assert summary == {"standard": 2, "rejected": 1, "inserted": 0, "failed": 0}
    assert not (tmp_path / "cat.db").exists()
    assert len(list(log_dir.glob("populate_*_resolve_only.csv"))) == 1

    # Now run full populate with mocked worker failing so failed branch + no-app-db branch are covered
    monkeypatch.setattr(populate, "init_worker", lambda: None)
    monkeypatch.setattr(
        populate,
        "process_difficulty",
        lambda path: {"success": False, "file_path": path, "failed_variant": "NM"},
    )
    summary2 = populate.populate_databases(
        db_path=tmp_path / "cat2.db",
        app_db_path=None,
        data_dir=tmp_path / "data",
        overrides_path=None,
        api_cache_path=tmp_path / "cache.json",
        resolve_only=False,
        workers=1,
        log_dir=log_dir,
    )
    assert summary2 == {"standard": 2, "rejected": 1, "inserted": 0, "failed": 1}
    assert (tmp_path / "cat2.db").exists()


def test_main_parses_cli_args(tmp_path, monkeypatch):
    captured = {}

    def fake_populate(**kwargs):
        captured.update(kwargs)

    monkeypatch.setattr(populate, "populate_databases", fake_populate)
    monkeypatch.setattr(
        sys,
        "argv",
        [
            "populate.py",
            "--db", str(tmp_path / "c.db"),
            "--no-app-db",
            "--data", str(tmp_path / "d"),
            "--seed-db", str(tmp_path / "s.db"),
            "--overrides", str(tmp_path / "o.csv"),
            "--api-cache", str(tmp_path / "cache.json"),
            "--resolve-only",
            "--workers", "2",
        ],
    )
    populate.main()
    assert captured["app_db_path"] is None
    assert captured["seed_db"] == tmp_path / "s.db"
    assert captured["resolve_only"] is True
    assert captured["workers"] == 2
