import sqlite3
from unittest.mock import MagicMock

from classifier.db_setup import populate


def test_process_beatmap_error_and_ar_fallback_branches(tmp_path, monkeypatch):
    # 1. Parse error
    monkeypatch.setattr(populate, "parse_osu_file", lambda _p: (_ for _ in ()).throw(RuntimeError("corrupt")))
    res = populate.process_beatmap("bad.osu")
    assert res["success"] is False
    assert "parse error" in res["reason"]

    # 2. Non-standard mode
    monkeypatch.setattr(populate, "parse_osu_file", lambda _p: None)
    assert populate.process_beatmap("taiko.osu")["reason"] == "not osu!standard"

    # 3. Missing AR falls back to OD + difficulty failure
    monkeypatch.setattr(
        populate,
        "parse_osu_file",
        lambda _p: {
            "beatmap_id": "1",
            "title": "T",
            "artist": "A",
            "creator": "C",
            "version": "V",
            "ar": None,
            "od": 7.0,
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
        },
    )
    monkeypatch.setattr(populate, "calculate_difficulty", lambda *_a: None)
    assert populate.process_beatmap("fail.osu")["reason"] == "difficulty failed"


def test_scan_targets_missing_dir(tmp_path):
    target = populate.CollectionTarget("missing", tmp_path / "m.db", tmp_path / "does_not_exist", True)
    unique, refs, counts = populate._scan_targets([target])
    assert unique == []
    assert dict(refs) == {}
    assert counts == [0]


def test_record_worker_result_failures_and_insert_rollback(tmp_path, monkeypatch):
    stats = [{"skipped": 0, "failed_variants": 0, "inserted": 0}]
    refs = [(0, "101", "NM1")]

    # Difficulty failed increments both skipped and failed_variants
    populate._record_worker_result(
        {"success": False, "reason": "difficulty failed"}, refs, [], [], stats
    )
    assert stats[0]["skipped"] == 1
    assert stats[0]["failed_variants"] == 1

    # Non-difficulty failure increments skipped only
    populate._record_worker_result(
        {"success": False, "reason": "not osu!standard"}, refs, [], [], stats
    )
    assert stats[0]["skipped"] == 2
    assert stats[0]["failed_variants"] == 1

    # Insert error rolls back SAVEPOINT and increments skipped
    conn = populate._open_target_db(tmp_path / "err.db")
    monkeypatch.setattr(
        populate,
        "insert_base_beatmap",
        lambda *_a: (_ for _ in ()).throw(sqlite3.OperationalError("locked")),
    )
    populate._insert_map_into_target(conn, "test", "101", {}, {}, ["NM1", "NM2"], stats[0])
    assert stats[0]["skipped"] == 4
    conn.close()


def test_main_single_target_mode(tmp_path, monkeypatch):
    captured = {}

    def fake_populate_targets(targets, num_workers=1):
        captured["targets"] = targets
        captured["num_workers"] = num_workers
        return []

    monkeypatch.setattr(populate, "populate_targets", fake_populate_targets)
    populate.main(
        database_path=tmp_path / "custom.db",
        root_dir=tmp_path / "custom_dir",
        keep_multicategory=True,
        num_workers=1,
    )
    assert len(captured["targets"]) == 1
    assert captured["targets"][0].name == "custom"
    assert captured["targets"][0].keep_multicategory is True
    assert captured["num_workers"] == 1
