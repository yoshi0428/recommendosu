import csv
import json
import sqlite3

import pytest

from catalog.db_setup import beatmap_id_resolution as bir
from catalog.db_setup.osu_api import OsuAPINotFoundError


def _header(path, md5, file_id="100", set_id="10", has_ar=True, mode=0):
    return {
        "path": path,
        "md5": md5,
        "mode": mode,
        "file_beatmap_id": file_id,
        "file_beatmapset_id": set_id,
        "has_ar": has_ar,
    }


def test_load_overrides_none_missing_and_valid(tmp_path):
    assert bir.load_overrides(None) == {}

    with pytest.raises(FileNotFoundError):
        bir.load_overrides(tmp_path / "nope.csv")

    md5 = "a" * 32
    csv_path = tmp_path / "overrides.csv"
    csv_path.write_bytes(
        (
            "old_beatmap_id , beatmap_id , beatmapset_id , ar \n"
            f"{md5}, 555, 77, 8.5\n"
            "999, 999, , \n"
        ).encode("utf-8-sig")
    )

    overrides = bir.load_overrides(csv_path)
    assert overrides[md5] == {"beatmap_id": "555", "beatmapset_id": "77", "ar": 8.5}
    assert overrides["id:999"] == {"beatmap_id": "999", "beatmapset_id": None, "ar": None}


def test_load_seed_none_and_sqlite():
    assert bir.load_seed(None) == {}

    conn = sqlite3.connect(":memory:")
    conn.execute("CREATE TABLE beatmaps (md5 TEXT, beatmap_id TEXT, beatmapset_id TEXT, ar REAL)")
    conn.execute("INSERT INTO beatmaps VALUES ('m1', '101', '201', 9.0)")
    conn.execute("INSERT INTO beatmaps VALUES (NULL, '102', '202', 8.0)")
    conn.commit()

    seed = bir.load_seed(conn)
    conn.close()
    assert seed == {"m1": {"beatmap_id": "101", "beatmapset_id": "201", "ar": 9.0}}


def test_checksum_lookup_cache_and_api_paths(tmp_path):
    cache_path = tmp_path / "cache" / "lookup.json"
    calls = []

    class FakeClient:
        def get(self, endpoint, params=None):
            checksum = params["checksum"]
            calls.append((endpoint, checksum))
            if checksum == "found_md5":
                return {"id": 123, "beatmapset_id": 456, "mode": "osu", "ar": 9.3}
            if checksum == "missing_md5":
                raise OsuAPINotFoundError("404")
            if checksum == "err_md5":
                raise RuntimeError("boom")
            return {"id": 789, "beatmapset_id": 101, "mode": "osu", "ar": 8.0}

    factory_calls = []

    def factory():
        factory_calls.append(1)
        return FakeClient()

    # Pre-seed cache with a found entry and an error entry (error must be retried)
    cache_path.parent.mkdir(parents=True)
    cache_path.write_text(
        json.dumps({
            "cached_md5": {"result": "found", "beatmap_id": "1", "beatmapset_id": "2", "mode": "osu", "ar": 7.0},
            "retry_md5": {"result": "error", "error": "TimeoutError: old"},
        })
    )

    lookup = bir.ChecksumLookup(cache_path, factory)

    # Cache hit does NOT construct API client
    assert lookup("cached_md5")["beatmap_id"] == "1"
    assert factory_calls == []

    # Cache miss constructs client once and flushes cache
    res_found = lookup("found_md5")
    assert res_found == {"result": "found", "beatmap_id": "123", "beatmapset_id": "456", "mode": "osu", "ar": 9.3}
    assert len(factory_calls) == 1

    # Previous error is retried and updated
    res_retry = lookup("retry_md5")
    assert res_retry["result"] == "found"
    assert res_retry["beatmap_id"] == "789"

    # 404 -> not_found (cached)
    assert lookup("missing_md5") == {"result": "not_found"}
    assert lookup("missing_md5") == {"result": "not_found"}  # served from cache

    # Generic exception -> error
    err = lookup("err_md5")
    assert err["result"] == "error"
    assert "RuntimeError: boom" in err["error"]

    # Cache persisted to disk
    saved = json.loads(cache_path.read_text())
    assert "found_md5" in saved
    assert "missing_md5" in saved
    assert "err_md5" in saved
    assert calls.count(("/beatmaps/lookup", "missing_md5")) == 1


def test_resolve_beatmap_ids_missing_ar_sources():
    md5_ov, md5_seed, md5_api, md5_od = "m_ov", "m_seed", "m_api", "m_od"
    headers = [
        _header("a.osu", md5_ov, file_id="1", set_id="10", has_ar=False),
        _header("b.osu", md5_seed, file_id="2", set_id="20", has_ar=False),
        _header("c.osu", md5_api, file_id="3", set_id="30", has_ar=False),
        _header("d.osu", md5_od, file_id="4", set_id="40", has_ar=False),
    ]
    overrides = {md5_ov: {"beatmap_id": "1", "beatmapset_id": "10", "ar": 7.5}}
    seed = {md5_seed: {"beatmap_id": "2", "beatmapset_id": "20", "ar": 8.0}}

    def lookup(md5):
        if md5 == md5_api:
            return {"result": "found", "beatmap_id": "3", "beatmapset_id": "30", "mode": "osu", "ar": 8.5}
        return {"result": "not_found"}

    resolutions, log_rows = bir.resolve_beatmap_ids(headers, lookup, overrides=overrides, seed=seed)
    assert resolutions[md5_ov]["ar"] == 7.5
    assert log_rows[md5_ov]["source"] == "override"
    assert resolutions[md5_seed]["ar"] == 8.0
    assert log_rows[md5_seed]["source"] == "seed"
    assert resolutions[md5_api]["ar"] == 8.5
    assert log_rows[md5_api]["source"] == "api"
    assert resolutions[md5_od]["ar"] is None
    assert log_rows[md5_od]["source"] == "OD fallback"


def test_resolve_beatmap_ids_problems_backfill_and_dedup():
    legacy_md5_id = "f" * 32
    headers = [
        # 1. Valid file with AR -> no log row
        _header("01_ok.osu", "m_ok", file_id="1001", set_id="501", has_ar=True),
        # Duplicate identical MD5 -> ignored in indexing
        _header("01_ok_dup.osu", "m_ok", file_id="1001", set_id="501", has_ar=True),
        # 2. Missing BeatmapID -> resolved by override
        _header("02_no_id.osu", "m_noid", file_id=None, set_id="502", has_ar=False),
        # 3. BeatmapID:0 -> resolved by seed
        _header("03_zero.osu", "m_zero", file_id="0", set_id="503", has_ar=True),
        # 4. Shared BeatmapID across 2 files -> one gets API, one skipped (not found)
        _header("04_shared_a.osu", "m_sh_a", file_id="2000", set_id="504", has_ar=True),
        _header("05_shared_b.osu", "m_sh_b", file_id="2000", set_id="504", has_ar=True),
        # 5. Valid file ID contradicted by override
        _header("06_contra.osu", "m_contra", file_id="3000", set_id="506", has_ar=True),
        # 6. Bad ID with seed having legacy MD5 id -> falls through to API non-osu mode -> skipped
        _header("07_taiko_api.osu", "m_taiko", file_id="-1", set_id="-1", has_ar=True),
        # 7. Backfill set_id via id-override (+ AR), seed, api, and unresolved
        _header("08_bf_ov.osu", "m_bf_ov", file_id="4001", set_id="-1", has_ar=False),
        _header("09_bf_seed.osu", "m_bf_seed", file_id="4002", set_id=None, has_ar=True),
        _header("10_bf_api.osu", "m_bf_api", file_id="4003", set_id="0", has_ar=True),
        _header("11_bf_unres.osu", "m_bf_unres", file_id="4004", set_id="-1", has_ar=True),
        # 8. Deduplication: m_dedup_file has file_id 5000, m_dedup_api resolves via API to 5000 -> API wins!
        _header("12_dedup_file.osu", "m_dedup_file", file_id="5000", set_id="512", has_ar=True),
        _header("13_dedup_api.osu", "m_dedup_api", file_id="0", set_id="512", has_ar=True),
    ]

    overrides = {
        "m_noid": {"beatmap_id": "1002", "beatmapset_id": "502", "ar": 8.2},
        "m_contra": {"beatmap_id": "3001", "beatmapset_id": "506", "ar": None},
        "id:4001": {"beatmap_id": "4001", "beatmapset_id": "9001", "ar": 7.7},
    }
    seed = {
        "m_zero": {"beatmap_id": "1003", "beatmapset_id": "503", "ar": 9.0},
        "m_taiko": {"beatmap_id": legacy_md5_id, "beatmapset_id": "507", "ar": 5.0},
        "m_bf_seed": {"beatmap_id": "4002", "beatmapset_id": "9002", "ar": 9.0},
    }

    def lookup(md5):
        table = {
            "m_sh_a": {"result": "found", "beatmap_id": "2001", "beatmapset_id": "504", "mode": "osu", "ar": 9.0},
            "m_sh_b": {"result": "not_found"},
            "m_taiko": {"result": "found", "beatmap_id": "7000", "beatmapset_id": "507", "mode": "taiko", "ar": 5.0},
            "m_bf_ov": {"result": "not_found"},
            "m_bf_api": {"result": "found", "beatmap_id": "4003", "beatmapset_id": "9003", "mode": "osu", "ar": 9.0},
            "m_bf_unres": {"result": "not_found"},
            "m_dedup_api": {"result": "found", "beatmap_id": "5000", "beatmapset_id": "512", "mode": "osu", "ar": 9.0},
        }
        return table[md5]

    resolutions, log_rows = bir.resolve_beatmap_ids(headers, lookup, overrides=overrides, seed=seed)

    assert "m_ok" in resolutions
    assert "m_ok" not in log_rows
    assert resolutions["m_noid"] == {"beatmap_id": "1002", "beatmapset_id": "502", "ar": 8.2}
    assert resolutions["m_zero"]["beatmap_id"] == "1003"
    assert resolutions["m_sh_a"]["beatmap_id"] == "2001"
    assert "m_sh_b" not in resolutions
    assert log_rows["m_sh_b"]["outcome"] == "skipped"
    assert resolutions["m_contra"]["beatmap_id"] == "3001"
    assert log_rows["m_contra"]["problem"] == "file BeatmapID contradicted by override"
    assert "m_taiko" not in resolutions
    assert "mode=taiko" in log_rows["m_taiko"]["note"]

    # Backfill checks
    assert resolutions["m_bf_ov"]["beatmapset_id"] == "9001"
    assert resolutions["m_bf_ov"]["ar"] == 7.7
    assert resolutions["m_bf_seed"]["beatmapset_id"] == "9002"
    assert resolutions["m_bf_api"]["beatmapset_id"] == "9003"
    assert resolutions["m_bf_unres"]["beatmapset_id"] is None
    assert "set ID from unresolved" in log_rows["m_bf_unres"]["note"]

    # Deduplication: API-confirmed m_dedup_api wins over m_dedup_file
    assert "m_dedup_api" in resolutions
    assert "m_dedup_file" not in resolutions
    assert log_rows["m_dedup_file"]["outcome"] == "skipped"
    assert "already taken by 13_dedup_api.osu" in log_rows["m_dedup_file"]["note"]


def test_write_log_sorts_by_file(tmp_path):
    log_path = tmp_path / "logs" / "out.csv"
    rows = [
        bir.new_log_row(_header("b.osu", "m2"), outcome="inserted"),
        bir.new_log_row(_header("a.osu", "m1"), outcome="skipped"),
    ]
    bir.write_log(rows, log_path)

    with open(log_path, newline="", encoding="utf-8") as f:
        parsed = list(csv.DictReader(f))
    assert [r["file"] for r in parsed] == ["a.osu", "b.osu"]
    assert list(parsed[0].keys()) == bir.LOG_FIELDS
