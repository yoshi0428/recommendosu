"""Comprehensive unit and integration tests for the unified catalog ingestion pipeline (`catalog/ingest/`)."""

from __future__ import annotations

import hashlib
import io
import json
import math
import sqlite3
import time
import unittest
import urllib.error
from email.message import Message
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import MagicMock, patch

import requests

from catalog.ingest import api_sync, cli, fetcher, incremental_builder, osu_codec, progress
from catalog.ingest.api_sync import OsuApiV2Client, _parse_iso_ts, load_dotenv_file, sync_initial, sync_monthly
from catalog.ingest.cli import main as cli_main
from catalog.ingest.fetcher import (
    HostPacer,
    HttpResult,
    fetch_pending_beatmaps,
)
from catalog.ingest.incremental_builder import (
    MOD_VARIANTS,
    SimpleCalcResult,
    TimedDifficultyPool,
    _default_classify_batch_items,
    _validate_parsed_beatmap,
    _validate_variant_results,
    build_catalog_incremental,
    calculate_variants_rosu,
)
from catalog.ingest.shard_store import OsuShardStore
from catalog.ingest.state_db import IngestStateDB, derive_date_ymd, derive_year, normalize_status


def _make_osu_bytes(
    *,
    beatmap_id: int = 1001,
    beatmapset_id: int = 500,
    mode: int = 0,
    title: str = "Test Song",
    version: str = "Insane",
    ar: float | None = 9.0,
    num_objects: int = 8,
    include_timing: bool = True,
    encoding: str = "utf-8",
) -> bytes:
    ar_line = f"ApproachRate:{ar}\n" if ar is not None else ""
    timing = "0,333.333,4,2,1,50,1,0\n" if include_timing else ""
    hit_objects = "\n".join(
        f"{100 + (i % 5) * 40},{100 + (i // 5) * 40},{1000 + i * 333},1,0,0:0:0:0:" for i in range(num_objects)
    )
    text = (
        "osu file format v14\n\n"
        "[General]\n"
        "AudioFilename: audio.mp3\n"
        "PreviewTime: 1000\n"
        f"Mode: {mode}\n\n"
        "[Metadata]\n"
        f"Title:{title}\n"
        "Artist:Test Artist\n"
        "Creator:Mapper\n"
        f"Version:{version}\n"
        f"BeatmapID:{beatmap_id}\n"
        f"BeatmapSetID:{beatmapset_id}\n\n"
        "[Difficulty]\n"
        "HPDrainRate:6\n"
        "CircleSize:4\n"
        "OverallDifficulty:8\n"
        f"{ar_line}"
        "SliderMultiplier:1.4\n"
        "SliderTickRate:1\n\n"
        "[TimingPoints]\n"
        f"{timing}\n"
        "[HitObjects]\n"
        f"{hit_objects}\n"
    )
    return text.encode(encoding)


def _md5(raw: bytes) -> str:
    return hashlib.md5(raw, usedforsecurity=False).hexdigest()


def _fake_calc_ok(items: list[tuple[int, bytes]]) -> dict[int, dict]:
    out = {}
    for bid, _ in items:
        vmap = {
            vname: (
                mods,
                SimpleCalcResult(
                    stars=5.5,
                    max_combo=200,
                    pp=250.0,
                    pp_aim=120.0,
                    pp_speed=80.0,
                    pp_acc=50.0,
                    pp_flashlight=0.0,
                ),
            )
            for vname, mods in MOD_VARIANTS.items()
        }
        out[bid] = {"ok": True, "variant_results": vmap}
    return out


def _fake_classify_ok(items):
    preds = {bid: {"NM1": 0.4, "NM2": 0.2, "NM3": 0.2, "NM4": 0.1, "NM5": 0.1} for bid, _, _ in items}
    return preds, {}


def _make_urlopen_resp(body: bytes, *, status: int = 200, headers: dict[str, str] | None = None, url: str = "https://x"):
    resp = MagicMock()
    resp.status = status
    resp.headers = headers or {}
    resp.geturl.return_value = url
    resp.read.return_value = body
    resp.__enter__.return_value = resp
    resp.__exit__.return_value = None
    return resp


def _make_http_error(code: int, *, headers: dict[str, str] | None = None, url: str = "https://x") -> urllib.error.HTTPError:
    msg = Message()
    for k, v in (headers or {}).items():
        msg[k] = v
    return urllib.error.HTTPError(url, code, f"HTTP {code}", msg, io.BytesIO(b""))


class _FakeApiClient:
    def __init__(self, *, search_pages=None, beatmaps_by_id=None, flaky_omissions=None):
        self.search_pages = search_pages or {}
        self.beatmaps_by_id = beatmaps_by_id or {}
        self.flaky_omissions = set(flaky_omissions or ())
        self.search_calls = []
        self.batch_calls = []

    def search_beatmapsets(self, *, mode=0, status="any", sort="updated_asc", nsfw=True, cursor_string=None):
        self.search_calls.append((mode, status, sort, nsfw, cursor_string))
        key = (status, sort, cursor_string)
        return self.search_pages.get(key, {"beatmapsets": [], "cursor_string": None})

    def get_beatmaps_batch(self, beatmap_ids):
        self.batch_calls.append(list(beatmap_ids))
        out = []
        for bid in beatmap_ids:
            if bid in self.flaky_omissions:
                self.flaky_omissions.remove(bid)
                continue
            if bid in self.beatmaps_by_id:
                out.append(self.beatmaps_by_id[bid])
        return out


class _FakePacer(HostPacer):
    def __init__(
        self,
        responses: dict[str, bytes | int | tuple[int, dict[str, str]]],
        *,
        daily_caps: dict[str, int] | None = None,
    ):
        super().__init__(
            intervals={"osu.direct": 0.0, "osu.ppy.sh": 0.0},
            daily_caps=daily_caps,
        )
        self.responses = responses
        self.calls: list[tuple[str, str, dict | None]] = []

    def request(self, host, url, *, headers=None, **kwargs):
        if not self.can_call(host):
            return HttpResult(0, {}, b"", url, error=f"daily_cap_reached:{host}")
        with self._meta_lock:
            self._record_call_locked(host, time.monotonic())
            self.calls.append((host, url, headers))
        val = self.responses.get(url)
        if val is None:
            return HttpResult(404, {}, b"", url, error="HTTP 404")
        if isinstance(val, tuple):
            code, resp_hdrs = val
            if code == 429:
                delay = fetcher._parse_retry_after_delay(resp_hdrs, 1.0, self.max_cooldown)
                self.record_cooldown(host, delay)
            return HttpResult(code, resp_hdrs, b"", url, error=f"HTTP {code}")
        if isinstance(val, int):
            return HttpResult(val, {}, b"", url, error=f"HTTP {val}")

        with self._meta_lock:
            self.bytes_downloaded += len(val)
        return HttpResult(200, {}, val, url)


class TestOsuCodecAndShardStore(unittest.TestCase):
    def test_codec_zstd_zlib_and_invalid_codec(self):
        raw = _make_osu_bytes(beatmap_id=42)
        c1, blob1 = osu_codec.compress_osu(raw, codec=osu_codec.CODEC_ZSTD)
        self.assertEqual(c1, osu_codec.CODEC_ZSTD)
        self.assertEqual(osu_codec.decompress_osu(blob1, codec=c1), raw)

        c2, blob2 = osu_codec.compress_osu(raw, codec=osu_codec.CODEC_ZLIB)
        self.assertEqual(c2, osu_codec.CODEC_ZLIB)
        self.assertEqual(osu_codec.decompress_osu(blob2, codec=c2), raw)

        with self.assertRaises(ValueError):
            osu_codec.compress_osu(raw, codec=99)
        with self.assertRaises(ValueError):
            osu_codec.decompress_osu(blob1, codec=99)

    def test_shard_store_full_lifecycle_and_read_only(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp) / "shards"
            raw1 = _make_osu_bytes(beatmap_id=101, title="Alpha")
            raw2 = _make_osu_bytes(beatmap_id=117, title="Beta")

            with OsuShardStore(root, num_shards=4) as store:
                with self.assertRaises(ValueError):
                    store.put(101, raw1, "bad_md5", expected_md5="0" * 32)

                md5_1 = store.put(101, raw1, "official_osu", expected_md5=_md5(raw1), commit=False)
                store.commit_all()
                store.put_many([(117, raw2, "osudirect_range")])

                rec1 = store.get(101, verify_md5=True)
                self.assertIsNotNone(rec1)
                self.assertEqual(rec1.raw_bytes, raw1)
                self.assertEqual(rec1.md5, md5_1)
                self.assertIsNone(store.get(999999))
                self.assertEqual(store.stats()["count"], 2)
                self.assertEqual(len(list(store.iter_all(verify_md5=True))), 2)

                # Verify page_size = 4096
                conn = store._get_conn(store.shard_index(101))
                self.assertEqual(conn.execute("PRAGMA page_size").fetchone()[0], 4096)

                # Delete & checkpoint
                self.assertTrue(store.delete(117))
                self.assertFalse(store.delete(117))
                store.checkpoint_all()

            # Read-only access + missing shard path check
            with OsuShardStore(root, num_shards=4, read_only=True) as ro:
                rec_ro = ro.get(101, verify_md5=True)
                self.assertIsNotNone(rec_ro)
                self.assertEqual(rec_ro.md5, md5_1)
                ro.checkpoint_all()  # no-op in read_only

            # Corrupt stored md5 to ensure get() and iter_all() catch corruption
            with OsuShardStore(root, num_shards=4) as store:
                conn = store._get_conn(store.shard_index(101))
                conn.execute("UPDATE osu_files SET md5 = ? WHERE beatmap_id = 101", (b"\x00" * 16,))
                conn.commit()
                with self.assertRaises(ValueError):
                    store.get(101, verify_md5=True)
                with self.assertRaises(ValueError):
                    list(store.iter_all(verify_md5=True))

            # Read-only against non-existent shard dir
            with OsuShardStore(Path(tmp) / "empty_shards", num_shards=2, read_only=True) as ro_empty:
                self.assertIsNone(ro_empty.get(1))
                self.assertEqual(ro_empty.stats()["count"], 0)
                self.assertEqual(list(ro_empty.iter_all()), [])


class TestStateDB(unittest.TestCase):
    def test_normalization_year_and_full_state_machine(self):
        self.assertEqual(normalize_status("approved"), "ranked")
        self.assertEqual(normalize_status("LOVED"), "loved")
        self.assertEqual(normalize_status("unknown_xyz"), "graveyard")
        self.assertEqual(normalize_status(-2), "graveyard")
        self.assertEqual(normalize_status(2), "ranked")
        self.assertEqual(normalize_status(99), "graveyard")

        self.assertEqual(derive_year("2019-06-01T00:00:00Z", "2018-01-01T00:00:00Z"), 2019)
        self.assertEqual(derive_year("bad-year", "2018-01-01T00:00:00Z"), 2018)
        self.assertEqual(derive_year(None, None), 0)
        self.assertEqual(derive_date_ymd("2019-06-15T12:34:56Z", "2018-01-01T00:00:00Z"), 20190615)
        self.assertEqual(derive_date_ymd("bad-date", "2018-02-28T00:00:00Z"), 20180228)
        self.assertEqual(derive_date_ymd("2018-02-31T00:00:00Z", None), 0)

        with TemporaryDirectory() as tmp:
            with IngestStateDB(Path(tmp) / "ingest_state.db") as db:
                # Non-standard standalone beatmap ignored
                self.assertIsNone(db.upsert_api_beatmap_standalone({"id": 5, "mode_int": 3}))

                bset = {
                    "id": 500,
                    "status": "wip",
                    "last_updated": "2025-05-01T00:00:00Z",
                    "submitted_date": "2024-01-01T00:00:00Z",
                    "beatmaps": [
                        {"id": 1001, "mode_int": 0, "status": "wip", "checksum": "a" * 32, "ar": 9.0},
                        {"id": 1002, "mode_int": 3, "status": "wip", "checksum": "b" * 32, "ar": 5.0},
                    ],
                }
                c1 = db.upsert_api_beatmapset(bset, commit=True)
                self.assertEqual(c1["new"], 1)

                # Fetch failure backoff + permanent missing
                db.mark_fetch_failed(1001, "transient err", permanent_missing=False, backoff_seconds=10.0, commit=True)
                self.assertEqual(db.get_fetch_batches(limit_sets=10, now=time.time()), [])
                self.assertEqual(len(db.get_fetch_batches(limit_sets=10, now=time.time() + 1000)), 1)

                db.mark_fetch_failed(1001, "gone 404", permanent_missing=True, commit=True)
                self.assertEqual(
                    db.conn.execute("SELECT fetch_state FROM beatmaps WHERE beatmap_id=1001").fetchone()[0],
                    "missing_404",
                )

                # Fetched + computed -> status-only change -> status_dirty preserved on repeat sync
                db.mark_fetched(1001, "a" * 32, commit=True)
                db.mark_computed(1001, "a" * 32, commit=True)
                bset["status"] = "graveyard"
                bset["beatmaps"][0]["status"] = "graveyard"
                self.assertEqual(db.upsert_api_beatmapset(bset, commit=True)["status_dirty"], 1)
                self.assertEqual(db.upsert_api_beatmapset(bset, commit=True)["unchanged"], 1)
                self.assertEqual(
                    db.conn.execute("SELECT compute_state FROM beatmaps WHERE beatmap_id=1001").fetchone()[0],
                    "status_dirty",
                )
                db.mark_status_synced([])  # empty no-op
                db.mark_status_synced([1001])

                # Delete and revive
                db.mark_deleted(1001, commit=True)
                self.assertEqual(db.summary()["deleted"], 1)
                self.assertEqual(db.upsert_api_beatmapset(bset, commit=True)["revived"], 1)

                # Quarantine preserved on same MD5, cleared on MD5 change
                db.mark_quarantined(1001, "calc_failed", "boom", commit=True)
                self.assertEqual(db.upsert_api_beatmapset(bset, commit=True)["unchanged"], 1)
                self.assertEqual(db.summary()["quarantined_by_reason"], {"calc_failed": 1})

                bset["beatmaps"][0]["checksum"] = "c" * 32
                self.assertEqual(db.upsert_api_beatmapset(bset, commit=True)["stale"], 1)
                row2 = db.conn.execute(
                    "SELECT fetch_state, compute_state, quarantine_reason FROM beatmaps WHERE beatmap_id=1001"
                ).fetchone()
                self.assertEqual((row2["fetch_state"], row2["compute_state"], row2["quarantine_reason"]), ("stale", "pending", None))


class TestApiSyncAndClient(unittest.TestCase):
    def test_dotenv_and_iso_parsing(self):
        with TemporaryDirectory() as tmp:
            p = Path(tmp) / ".env"
            self.assertEqual(load_dotenv_file(p), {})
            p.write_text("# comment\nOSU_CLIENT_ID='123'\nOSU_CLIENT_SECRET=\"abc\"\nBADLINE\n", encoding="utf-8")
            self.assertEqual(load_dotenv_file(p), {"OSU_CLIENT_ID": "123", "OSU_CLIENT_SECRET": "abc"})
        self.assertIsNone(_parse_iso_ts(None))
        self.assertIsNone(_parse_iso_ts("not-a-date"))
        self.assertEqual(_parse_iso_ts("2026-05-01T12:00:00Z").year, 2026)

    def test_osu_api_client_auth_retries_and_batching(self):
        with patch.dict("os.environ", {}, clear=True):
            with self.assertRaises(ValueError):
                OsuApiV2Client(env_path=None)

        client = OsuApiV2Client(client_id="1", client_secret="sec", env_path=None, request_interval=0.0)
        tok_resp = _make_urlopen_resp(json.dumps({"access_token": "tok1", "expires_in": 3600}).encode())
        ok_resp = _make_urlopen_resp(json.dumps({"beatmaps": [{"id": 1}, {"id": 2}]}).encode())

        # Test authenticate + 401 refresh + 429 Retry-After + 503 + URLError + success
        side_effects = [
            tok_resp,  # initial auth
            _make_http_error(401),  # triggers reauth
            tok_resp,  # reauth
            _make_http_error(429, headers={"Retry-After": "0"}),
            _make_http_error(503),
            urllib.error.URLError("temp net glitch"),
            ok_resp,
        ]
        with patch.object(api_sync.urllib.request, "urlopen", side_effect=side_effects), patch.object(api_sync.time, "sleep"):
            got = client.get_beatmaps_batch([1, 2])
            self.assertEqual([b["id"] for b in got], [1, 2])

        # Search helper & retry exhaustion
        search_resp = _make_urlopen_resp(json.dumps({"beatmapsets": [], "cursor_string": None}).encode())
        with patch.object(api_sync.urllib.request, "urlopen", return_value=search_resp) as mock_open, patch.object(api_sync.time, "sleep"):
            res = client.search_beatmapsets(cursor_string="abc")
            self.assertEqual(res["beatmapsets"], [])
            self.assertIn("nsfw=true", mock_open.call_args.args[0].full_url)
            client.search_beatmapsets(nsfw=False)
            self.assertIn("nsfw=false", mock_open.call_args.args[0].full_url)

        with (
            patch.object(api_sync.urllib.request, "urlopen", side_effect=_make_http_error(502)),
            patch.object(api_sync.time, "sleep"),
        ):
            with self.assertRaises(urllib.error.HTTPError):
                client.get("/beatmaps")

    def test_sync_initial_and_monthly_all_passes(self):
        with TemporaryDirectory() as tmp:
            with IngestStateDB(Path(tmp) / "ingest_state.db") as db:
                bset_p1 = {
                    "id": 700,
                    "status": "pending",
                    "last_updated": "2026-10-01T00:00:00Z",
                    "beatmaps": [{"id": 7001, "mode_int": 0, "status": "pending", "checksum": "1" * 32, "ar": 9.0}],
                }
                bset_p2 = {
                    "id": 701,
                    "status": "graveyard",
                    "last_updated": "2026-10-02T00:00:00Z",
                    "beatmaps": [
                        {"id": 7002, "mode_int": 0, "status": "graveyard", "checksum": "2" * 32, "ar": 8.0},
                        {"id": 7003, "mode_int": 0, "status": "graveyard", "checksum": "3" * 32, "ar": 8.5},
                    ],
                }
                api = _FakeApiClient(
                    search_pages={
                        ("any", "updated_asc", None): {"beatmapsets": [bset_p1], "cursor_string": "cur_1"},
                        ("any", "updated_asc", "cur_1"): {"beatmapsets": [bset_p2], "cursor_string": "cur_2"},
                        ("any", "updated_asc", "cur_2"): {"beatmapsets": [], "cursor_string": None},
                    }
                )
                seen_cb = []
                r1 = sync_initial(db, api, max_pages=1, progress_cb=lambda p, s, t: seen_cb.append((p, s)))
                self.assertEqual(r1["pages"], 1)
                self.assertEqual(seen_cb, [(1, 1)])
                r2 = sync_initial(db, api, max_pages=5)
                self.assertEqual(r2["pages"], 1)  # page 2 + empty page 3 completes checkpoint

                for bid, h in ((7001, "1" * 32), (7002, "2" * 32), (7003, "3" * 32)):
                    db.mark_fetched(bid, h, commit=True)
                    db.mark_computed(bid, h, commit=True)

                # Monthly sync:
                # - Pass 1 returns a new map and an older map triggering cutoff_dt stop
                # - Pass 2 catches 7001 pending -> graveyard
                # - Pass 4 catches 7002 confirmed deleted while 7003 survives transient 1st-pass omission!
                bset_new = {
                    "id": 705,
                    "status": "wip",
                    "last_updated": "2026-11-01T00:00:00Z",
                    "beatmaps": [{"id": 7005, "mode_int": 0, "status": "wip", "checksum": "5" * 32, "ar": 9.2}],
                }
                bset_old_cutoff = {
                    "id": 699,
                    "status": "ranked",
                    "last_updated": "2026-09-01T00:00:00Z",
                    "beatmaps": [{"id": 6999, "mode_int": 0, "status": "ranked", "checksum": "9" * 32, "ar": 9.0}],
                }
                api_monthly = _FakeApiClient(
                    search_pages={
                        ("any", "updated_desc", None): {
                            "beatmapsets": [bset_new, bset_old_cutoff],
                            "cursor_string": "more",
                        },
                    },
                    beatmaps_by_id={
                        7001: {
                            "id": 7001,
                            "beatmapset_id": 700,
                            "mode_int": 0,
                            "status": "graveyard",
                            "checksum": "1" * 32,
                            "ar": 9.0,
                            "beatmapset": {"id": 700, "status": "graveyard", "last_updated": "2026-10-01T00:00:00Z"},
                        },
                        7003: {
                            "id": 7003,
                            "beatmapset_id": 701,
                            "mode_int": 0,
                            "status": "graveyard",
                            "checksum": "3" * 32,
                            "ar": 8.5,
                            "beatmapset": {"id": 701, "status": "graveyard", "last_updated": "2026-10-02T00:00:00Z"},
                        },
                    },
                    flaky_omissions={7003},
                )
                res = sync_monthly(db, api_monthly, graveyard_sweep_fraction=1.0, max_graveyard_sweep=10)
                self.assertEqual(res["pass1_updated_desc"]["pages"], 1)  # stopped at cutoff_dt!
                self.assertEqual(res["pass2_volatile_batch"]["status_dirty"], 1)
                self.assertEqual(res["pass4_graveyard_sweep"]["deleted"], 1)  # only 7002 deleted; 7003 survived re-check!
                self.assertIsNone(db.conn.execute("SELECT deleted_at FROM beatmaps WHERE beatmap_id=7003").fetchone()[0])
                self.assertIsNotNone(db.conn.execute("SELECT deleted_at FROM beatmaps WHERE beatmap_id=7002").fetchone()[0])


class TestFetcherAndHostPacer(unittest.TestCase):
    def test_session_pool_http_get_and_redirects(self):
        pacer = HostPacer(intervals={"osu.direct": 0.0}, timeout=10.0)
        sess = pacer._session()
        self.assertEqual(sess.max_redirects, fetcher.MAX_REDIRECTS)
        self.assertIs(pacer._session(), sess)

        fake_resp = MagicMock()
        fake_resp.status_code = 200
        fake_resp.headers = {"Content-Type": "text/plain", "Content-Length": "9"}
        fake_resp.content = b"hello-osu"
        fake_resp.url = "https://osu.direct/api/osu/2"

        with patch.object(sess, "get", return_value=fake_resp) as m_get:
            res = pacer._http_get("https://osu.direct/api/osu/1", {"User-Agent": "ua"})
            self.assertEqual((res.status, res.body, res.wire_bytes), (200, b"hello-osu", 9))
            self.assertEqual(res.final_url, "https://osu.direct/api/osu/2")
            m_get.assert_called_once()

        with patch.object(sess, "get", side_effect=requests.TooManyRedirects("loop")):
            res_redir = pacer._http_get("https://osu.direct/api/osu/3", {"User-Agent": "ua"})
            self.assertEqual((res_redir.status, res_redir.error), (-1, "too_many_redirects"))

        pacer.close()

    def test_host_pacer_retries_caps_and_adaptive_backoff(self):
        pacer = HostPacer(intervals={"osu.direct": 0.0, "osu.ppy.sh": 0.52}, daily_caps={"osu.ppy.sh": 2}, max_retries=2, initial_backoff=0.0)
        # 429 + 502 retry then 200
        with (
            patch.object(
                pacer,
                "_http_get",
                side_effect=[
                    HttpResult(429, {"retry-after": "0"}, b"", "https://osu.direct/ok"),
                    HttpResult(502, {}, b"", "https://osu.direct/ok"),
                    HttpResult(200, {}, b"ok", "https://osu.direct/ok", wire_bytes=2),
                ],
            ),
            patch.object(fetcher.time, "sleep"),
        ):
            res = pacer.request("osu.direct", "https://osu.direct/ok")
            self.assertEqual((res.status, res.body), (200, b"ok"))

        # Official 429 relaxes interval adaptively + daily cap enforcement
        with (
            patch.object(
                pacer,
                "_http_get",
                side_effect=[
                    HttpResult(429, {"retry-after": "10"}, b"", "https://osu.ppy.sh/osu/1"),
                    HttpResult(200, {}, b"one", "https://osu.ppy.sh/osu/1", wire_bytes=3),
                ],
            ),
            patch.object(fetcher.time, "sleep"),
        ):
            r429 = pacer.request("osu.ppy.sh", "https://osu.ppy.sh/osu/1", max_retries=0, fail_fast_429=True)
            self.assertEqual(r429.status, 429)
            self.assertGreater(pacer.intervals["osu.ppy.sh"], 0.52)
            # Clear cooldown to test 2nd call + daily cap on 3rd
            pacer._cooldown_until["osu.ppy.sh"] = 0.0
            self.assertEqual(pacer.request("osu.ppy.sh", "https://osu.ppy.sh/osu/1", max_retries=0).status, 200)
            capped = pacer.request("osu.ppy.sh", "https://osu.ppy.sh/osu/2")
            self.assertEqual(capped.status, 0)
            self.assertIn("daily_cap_reached", capped.error)

        # Network error exhaustion
        with patch.object(pacer, "_http_get", side_effect=OSError("down")), patch.object(fetcher.time, "sleep"):
            res = pacer.request("osu.direct", "https://osu.direct/fail")
            self.assertEqual(res.status, -1)

    def test_fetcher_full_fallback_ladder(self):
        raw_d1 = _make_osu_bytes(beatmap_id=9001, beatmapset_id=900, version="D1")
        raw_d2 = _make_osu_bytes(beatmap_id=9002, beatmapset_id=900, version="D2")
        raw_d3 = _make_osu_bytes(beatmap_id=9003, beatmapset_id=901, version="D3")
        raw_d5 = _make_osu_bytes(beatmap_id=9005, beatmapset_id=903, version="D5")
        stale = _make_osu_bytes(beatmap_id=9002, beatmapset_id=900, version="STALE")

        pacer = _FakePacer(
            {
                # Set 900: d1 via official_osu, d2 stale on official -> resolved by osudirect_osu
                "https://osu.ppy.sh/osu/9001": raw_d1,
                "https://osu.ppy.sh/osu/9002": stale,
                "https://osu.direct/api/osu/9002": raw_d2,
                # Set 901: single diff via osudirect_osu (404 on official)
                "https://osu.direct/api/osu/9003": raw_d3,
                # Set 903: all mirrors stale -> recorded as stale_unresolved
                "https://osu.ppy.sh/osu/9005": stale,
                "https://osu.direct/api/osu/9005": stale,
                # Set 904: 404 everywhere -> missing_404
                # Set 905: 500 everywhere -> transient_mirror_failure
                "https://osu.ppy.sh/osu/9007": 500,
                "https://osu.direct/api/osu/9007": 500,
            },
        )

        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                for sid, diffs in (
                    (900, [(9001, _md5(raw_d1)), (9002, _md5(raw_d2))]),
                    (901, [(9003, _md5(raw_d3))]),
                    (903, [(9005, _md5(raw_d5))]),
                    (904, [(9006, "a" * 32)]),
                    (905, [(9007, "b" * 32)]),
                ):
                    db.upsert_api_beatmapset(
                        {
                            "id": sid,
                            "status": "wip",
                            "last_updated": "2026-12-01T00:00:00Z",
                            "beatmaps": [
                                {"id": bid, "mode_int": 0, "status": "wip", "checksum": h, "ar": 9.0} for bid, h in diffs
                            ],
                        },
                        commit=True,
                    )

                progress_ticks = []
                summary = fetch_pending_beatmaps(
                    db,
                    shards,
                    pacer=pacer,
                    progress_cb=lambda s: progress_ticks.append(s.sets_processed),
                )
                self.assertEqual(summary.diffs_stored, 3)
                self.assertEqual(summary.stored_by_source["official_osu"], 1)
                self.assertEqual(summary.stored_by_source["osudirect_osu"], 2)
                self.assertEqual(summary.diffs_stale_unresolved, 1)
                self.assertEqual(summary.diffs_missing_404, 1)
                self.assertEqual(summary.diffs_failed, 1)
                self.assertEqual(progress_ticks, [5])

    def test_concurrent_direct_fetch_failover_and_rate_limit_headers(self):
        # Verify reset header parsing (seconds, epoch, HTTP-date, invalid)
        now_wall = 1_800_000_000.0
        self.assertEqual(fetcher._parse_reset_delay("45", now_wall=now_wall), 45.0)
        self.assertEqual(fetcher._parse_reset_delay(str(now_wall + 120), now_wall=now_wall), 120.0)
        self.assertIsNone(fetcher._parse_reset_delay("not-a-date", now_wall=now_wall))
        self.assertIsNotNone(fetcher._parse_reset_delay("Sun, 27 Dec 2026 23:25:07 GMT", now_wall=1_798_413_800.0))

        # Proactive cooldown when x-ratelimit-remaining hits floor on 200 response
        p_hdr = HostPacer(intervals={"osu.direct": 0.0, "osu.ppy.sh": 0.0}, max_retries=0)
        r_low = HttpResult(200, {"x-ratelimit-remaining": "2", "x-ratelimit-reset": "15"}, b"data", "https://osu.direct/api/osu/1", wire_bytes=4)
        with patch.object(p_hdr, "_http_get", return_value=r_low):
            self.assertEqual(p_hdr.request("osu.direct", "https://osu.direct/api/osu/1").status, 200)
        self.assertGreater(p_hdr.host_cooldown_remaining("osu.direct"), 10.0)

        # Fail-fast 429 sets per-host cooldown without sleeping inline, and fail-fast 500 does not retry
        r_429 = HttpResult(429, {"retry-after": "900"}, b"", "https://osu.direct/api/osu/1")
        p_hdr._cooldown_until["osu.direct"] = 0.0
        with patch.object(p_hdr, "_http_get", return_value=r_429), patch.object(fetcher.time, "sleep") as m_sleep:
            res_429 = p_hdr.request("osu.direct", "https://osu.direct/api/osu/1", max_retries=0, fail_fast_429=True, retry_5xx=False)
            self.assertEqual(res_429.status, 429)
            self.assertGreater(p_hdr.host_cooldown_remaining("osu.direct"), 800.0)
            m_sleep.assert_not_called()

        # Concurrent 2-host primary fetch (osu.ppy.sh + osu.direct):
        # - 9101: osu.ppy.sh 404 (DMCA) -> relegated to osu.direct immediately
        # - 9102: osu.ppy.sh 200 empty body (DMCA) + osu.direct 500 -> transient_mirror_failure
        # - 9103: osu.ppy.sh serves directly (official_osu)
        raw_1 = _make_osu_bytes(beatmap_id=9101, beatmapset_id=910, version="One")
        raw_3 = _make_osu_bytes(beatmap_id=9103, beatmapset_id=910, version="Three")
        pacer = _FakePacer(
            {
                "https://osu.ppy.sh/osu/9101": 404,
                "https://osu.direct/api/osu/9101": raw_1,
                "https://osu.ppy.sh/osu/9102": b"",
                "https://osu.direct/api/osu/9102": 500,
                "https://osu.ppy.sh/osu/9103": raw_3,
                "https://osu.direct/api/osu/9103": 404,
            }
        )
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                db.upsert_api_beatmapset(
                    {
                        "id": 910,
                        "status": "graveyard",
                        "last_updated": "2026-12-01T00:00:00Z",
                        "beatmaps": [
                            {"id": 9101, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_1), "ar": 9.0},
                            {"id": 9102, "mode_int": 0, "status": "graveyard", "checksum": "e" * 32, "ar": 9.0},
                            {"id": 9103, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_3), "ar": 9.0},
                        ],
                    },
                    commit=True,
                )
                self.assertEqual(db.count_fetch_diffs(limit_sets=1), 3)
                summary = fetch_pending_beatmaps(db, shards, max_sets=1, pacer=pacer)
                self.assertEqual(summary.diffs_stored, 2)
                self.assertEqual(summary.stored_by_source["osudirect_osu"], 1)
                self.assertEqual(summary.stored_by_source["official_osu"], 1)
                self.assertEqual(summary.diffs_failed, 1)

    def test_streaming_multi_batch_refills(self):
        raw_a = _make_osu_bytes(beatmap_id=9201, beatmapset_id=920, version="A")
        raw_b = _make_osu_bytes(beatmap_id=9202, beatmapset_id=920, version="B")
        raw_c = _make_osu_bytes(beatmap_id=9203, beatmapset_id=920, version="C")
        raw_d = _make_osu_bytes(beatmap_id=9211, beatmapset_id=921, version="D")
        raw_e = _make_osu_bytes(beatmap_id=9221, beatmapset_id=922, version="E")

        pacer = _FakePacer(
            {
                "https://osu.ppy.sh/osu/9201": raw_a,
                "https://osu.ppy.sh/osu/9202": raw_b,
                "https://osu.ppy.sh/osu/9203": raw_c,
                "https://osu.direct/api/osu/9201": raw_a,
                "https://osu.direct/api/osu/9202": raw_b,
                "https://osu.direct/api/osu/9203": raw_c,
                "https://osu.ppy.sh/osu/9211": raw_d,
                "https://osu.direct/api/osu/9211": raw_d,
                "https://osu.ppy.sh/osu/9221": raw_e,
                "https://osu.direct/api/osu/9221": raw_e,
            }
        )
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                for sid, diffs in (
                    (920, [(9201, _md5(raw_a)), (9202, _md5(raw_b)), (9203, _md5(raw_c))]),
                    (921, [(9211, _md5(raw_d))]),
                    (922, [(9221, _md5(raw_e))]),
                ):
                    db.upsert_api_beatmapset(
                        {
                            "id": sid,
                            "status": "graveyard",
                            "last_updated": "2026-12-01T00:00:00Z",
                            "beatmaps": [
                                {"id": bid, "mode_int": 0, "status": "graveyard", "checksum": h, "ar": 9.0} for bid, h in diffs
                            ],
                        },
                        commit=True,
                    )
                summary = fetch_pending_beatmaps(
                    db,
                    shards,
                    batch_sets=1,
                    workers_per_host={"osu.ppy.sh": 2, "osu.direct": 1},
                    pacer=pacer,
                )
                self.assertEqual(summary.sets_processed, 3)
                self.assertEqual(summary.diffs_stored, 5)


class TestIncrementalBuilderRosuAndCLI(unittest.TestCase):
    def test_rosu_pp_direct_and_timed_pool_and_validators(self):
        raw_valid = _make_osu_bytes(beatmap_id=4001, num_objects=12)
        res = calculate_variants_rosu(raw_valid, lazer=True)
        self.assertTrue(res["ok"])
        self.assertEqual(len(res["variant_results"]), 20)

        raw_mania = _make_osu_bytes(beatmap_id=4002, mode=3)
        res_m = calculate_variants_rosu(raw_mania, lazer=True)
        self.assertFalse(res_m["ok"])
        self.assertEqual(res_m["reason"], "non_standard_mode")

        # Real TimedDifficultyPool across 2 workers
        with TimedDifficultyPool(workers=2, timeout_sec=15.0) as pool:
            self.assertEqual(pool.compute_batch([]), {})
            out = pool.compute_batch([(4001, raw_valid), (4002, raw_mania)])
            self.assertTrue(out[4001]["ok"])
            self.assertFalse(out[4002]["ok"])

        # Validator edge cases
        self.assertEqual(_validate_parsed_beatmap(None)[0], "non_standard_mode")
        self.assertEqual(_validate_parsed_beatmap({"object_count": 0})[0], "empty_or_zero_objects")
        self.assertEqual(_validate_parsed_beatmap({"object_count": 5, "hp_drain": None, "circle_size": 4, "od": 8})[0], "parse_error")
        self.assertEqual(
            _validate_parsed_beatmap({"object_count": 5, "hp_drain": 5, "circle_size": 4, "od": 8, "length_seconds": -1})[0],
            "invalid_stats",
        )
        bad_sr = {"NM": ([], SimpleCalcResult(math.nan, 10, 100.0, 50.0, 30.0, 20.0, 0.0))}
        self.assertEqual(_validate_variant_results({"bpm": 180.0}, bad_sr)[0], "invalid_stats")
        bad_pp = {"NM": ([], SimpleCalcResult(5.0, 10, math.inf, 50.0, 30.0, 20.0, 0.0))}
        self.assertEqual(_validate_variant_results({"bpm": 180.0}, bad_pp)[0], "invalid_stats")
        ok_vr = {"NM": ([], SimpleCalcResult(5.0, 10, 100.0, 50.0, 30.0, 20.0, 0.0))}
        self.assertEqual(_validate_variant_results({"bpm": -10.0}, ok_vr)[0], "invalid_stats")

    def test_default_classify_batch_items_error_and_nonfinite(self):
        raw_bad = _make_osu_bytes(beatmap_id=5001, num_objects=2, include_timing=False)
        raw_good = _make_osu_bytes(beatmap_id=5002, num_objects=12)
        stats_mod = {
            m: {
                "ar": 9.0, "od": 8.0, "circle_size": 4.0, "star_rating": 5.0,
                "bpm": 180.0, "max_combo": 20, "length_seconds": 10.0, "object_count": 12,
                "pp": 100.0, "pp_aim": 50.0, "pp_speed": 30.0, "pp_acc": 20.0,
            }
            for m in ("NM", "HD", "HR", "DT")
        }
        with patch("classifier.core.inference.classify_batch", return_value=[{"probabilities": {"NM1": math.nan, "NM2": 0.2, "NM3": 0.2, "NM4": 0.2, "NM5": 0.2}}]):
            preds, errs = _default_classify_batch_items([(5001, raw_bad, stats_mod), (5002, raw_good, stats_mod)], object())
            self.assertEqual(preds, {})
            self.assertIn(5001, errs)
            self.assertIn(5002, errs)

    def test_incremental_builder_quarantine_prune_and_cli_commands(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            cat_db = root / "recommender.db"
            raw_good = _make_osu_bytes(beatmap_id=3001, beatmapset_id=300, num_objects=10, ar=None)
            raw_empty = _make_osu_bytes(beatmap_id=3002, beatmapset_id=300, num_objects=0)
            raw_clf_fail = _make_osu_bytes(beatmap_id=3003, beatmapset_id=300, num_objects=10)
            raw_calc_timeout = _make_osu_bytes(beatmap_id=3004, beatmapset_id=300, num_objects=10)
            raw_missing_shard = _make_osu_bytes(beatmap_id=3005, beatmapset_id=300, num_objects=10)

            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                db.upsert_api_beatmapset(
                    {
                        "id": 300,
                        "status": "pending",
                        "last_updated": "2025-03-01T00:00:00Z",
                        "beatmaps": [
                            {"id": 3001, "mode_int": 0, "status": "pending", "checksum": _md5(raw_good), "ar": 8.7},
                            {"id": 3002, "mode_int": 0, "status": "pending", "checksum": _md5(raw_empty), "ar": 9.0},
                            {"id": 3003, "mode_int": 0, "status": "pending", "checksum": _md5(raw_clf_fail), "ar": 9.0},
                            {"id": 3004, "mode_int": 0, "status": "pending", "checksum": _md5(raw_calc_timeout), "ar": 9.0},
                            {"id": 3005, "mode_int": 0, "status": "pending", "checksum": _md5(raw_missing_shard), "ar": 9.0},
                        ],
                    },
                    commit=True,
                )
                for bid, raw in ((3001, raw_good), (3002, raw_empty), (3003, raw_clf_fail), (3004, raw_calc_timeout)):
                    shards.put(bid, raw, "test")
                    db.mark_fetched(bid, _md5(raw), commit=True)
                # Mark 3005 stored in state_db without writing to shard -> triggers missing_from_shard recovery
                db.mark_fetched(3005, _md5(raw_missing_shard), commit=True)

                def _calc_with_timeout(items):
                    out = _fake_calc_ok([(b, r) for b, r in items if b != 3004])
                    if any(b == 3004 for b, _ in items):
                        out[3004] = {"ok": False, "reason": "calc_timeout", "detail": "exceeded 30s"}
                    return out

                def _clf_fail_3003(items):
                    preds, errs = {}, {}
                    for bid, _, _ in items:
                        if bid == 3003:
                            errs[bid] = "UnclassifiableBeatmap: synthetic failure"
                        else:
                            preds[bid] = {"NM1": 0.5, "NM2": 0.2, "NM3": 0.1, "NM4": 0.1, "NM5": 0.1}
                    return preds, errs

                res1 = build_catalog_incremental(
                    db, shards, cat_db, calc_batch_fn=_calc_with_timeout, classify_batch_fn=_clf_fail_3003
                )
                self.assertEqual(res1["computed"], 1)
                self.assertEqual(res1["quarantined"], 3)
                self.assertEqual(res1["missing_from_shard"], 1)

                conn = sqlite3.connect(cat_db)
                self.assertEqual(
                    conn.execute("SELECT beatmap_id, status, ar, last_updated_date FROM beatmaps").fetchall(),
                    [("3001", "pending", 8.7, 20250301)],
                )
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM beatmap_variants").fetchone()[0], 20)
                synced_row = conn.execute("SELECT value FROM catalog_metadata WHERE key = 'status_synced_at'").fetchone()
                self.assertIsNotNone(synced_row)
                self.assertTrue(synced_row[0].endswith("Z"))
                conn.close()

                # Status-only change fast path (zero calc calls)
                db.upsert_api_beatmapset(
                    {
                        "id": 300,
                        "status": "graveyard",
                        "last_updated": "2026-01-01T00:00:00Z",
                        "beatmaps": [{"id": 3001, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_good), "ar": 8.7}],
                    },
                    commit=True,
                )
                res2 = build_catalog_incremental(
                    db, shards, cat_db, calc_batch_fn=lambda _: self.fail("should not calc"), classify_batch_fn=_fake_classify_ok
                )
                self.assertEqual(res2["status_updated"], 1)
                with sqlite3.connect(cat_db) as conn_after:
                    self.assertEqual(
                        conn_after.execute("SELECT status, year, last_updated_date FROM beatmaps WHERE beatmap_id = '3001'").fetchone(),
                        ("graveyard", 2026, 20260101),
                    )

                # Prune deleted map from recommender.db
                db.mark_deleted(3001, commit=True)
                res3 = build_catalog_incremental(
                    db, shards, cat_db, calc_batch_fn=_fake_calc_ok, classify_batch_fn=_fake_classify_ok
                )
                self.assertGreaterEqual(res3["pruned"], 1)

                # Legacy recommender.db without beatmaps.last_updated_date gets auto-migrated
                legacy_cat = root / "legacy_recommender.db"
                with sqlite3.connect(legacy_cat) as lconn:
                    lconn.execute(
                        "CREATE TABLE beatmaps (beatmap_id TEXT PRIMARY KEY, beatmapset_id TEXT, md5 TEXT, "
                        "title TEXT NOT NULL, artist TEXT NOT NULL, creator TEXT NOT NULL, version TEXT NOT NULL, "
                        "preview_time REAL NOT NULL, year INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, "
                        "hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL, "
                        "slider_multiplier REAL, slider_tick REAL, bpm REAL, min_bpm REAL, max_bpm REAL, "
                        "length_seconds REAL NOT NULL, object_count INTEGER NOT NULL)"
                    )
                build_catalog_incremental(
                    db, shards, legacy_cat, calc_batch_fn=_fake_calc_ok, classify_batch_fn=_fake_classify_ok
                )
                with sqlite3.connect(legacy_cat) as lconn:
                    cols = {r[1] for r in lconn.execute("PRAGMA table_info(beatmaps)").fetchall()}
                    self.assertIn("last_updated_date", cols)
                conn = sqlite3.connect(cat_db)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM beatmaps").fetchone()[0], 0)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM beatmap_variants").fetchone()[0], 0)
                conn.close()

            # Test CLI subcommands: status, quarantine inspect, quarantine requeue (specific + all)
            cli_main(["--store-dir", str(root), "--shards", "4", "status"])
            cli_main(["--store-dir", str(root), "--shards", "4", "quarantine", "--reason", "classifier_failed", "--limit", "5"])
            cli_main(["--store-dir", str(root), "--shards", "4", "quarantine", "--reason", "classifier_failed", "--requeue"])
            cli_main(["--store-dir", str(root), "--shards", "4", "quarantine", "--requeue"])

            with IngestStateDB(root / "ingest_state.db") as db:
                self.assertEqual(
                    db.conn.execute("SELECT COUNT(*) FROM beatmaps WHERE compute_state='quarantined'").fetchone()[0],
                    0,
                )

            # Test CLI wiring for sync (initial/monthly), fetch, build, reclassify with mocked stage runners
            with (
                patch.object(cli, "OsuApiV2Client", return_value=MagicMock()),
                patch.object(cli, "sync_initial", return_value={"pages": 1}) as m_si,
                patch.object(cli, "sync_monthly", return_value={"new_watermark": "2026"}) as m_sm,
            ):
                cli_main(["--store-dir", str(root), "sync", "--mode", "initial", "--max-pages", "1"])
                cli_main(["--store-dir", str(root), "sync", "--mode", "monthly"])
                m_si.assert_called_once()
                m_sm.assert_called_once()

            with (
                patch.object(cli, "fetch_pending_beatmaps", return_value=fetcher.FetchSummary()) as m_fetch,
                patch.object(cli, "build_catalog_incremental", return_value={"computed": 0}) as m_build,
                patch.object(cli, "reclassify_catalog", return_value={"classified": 1}) as m_reclf,
            ):
                cli_main(["--store-dir", str(root), "--shards", "4", "fetch", "--max-sets", "2"])
                cli_main(["--store-dir", str(root), "--shards", "4", "build", "--db", str(cat_db)])
                cli_main(["--store-dir", str(root), "--shards", "4", "reclassify", "--db", str(cat_db), "--only-missing"])
                m_fetch.assert_called_once()
                m_build.assert_called_once()
                m_reclf.assert_called_once()

    def test_reclassify_catalog_and_download_osu_bytes(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            cat_db = root / "rec.db"
            raw_a = _make_osu_bytes(beatmap_id=7101, beatmapset_id=710, num_objects=10)
            raw_b = _make_osu_bytes(beatmap_id=7102, beatmapset_id=710, num_objects=10)

            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                db.upsert_api_beatmapset(
                    {
                        "id": 710,
                        "status": "ranked",
                        "last_updated": "2025-01-01T00:00:00Z",
                        "beatmaps": [
                            {"id": 7101, "mode_int": 0, "status": "ranked", "checksum": _md5(raw_a), "ar": 9.0},
                            {"id": 7102, "mode_int": 0, "status": "ranked", "checksum": _md5(raw_b), "ar": 9.0},
                        ],
                    },
                    commit=True,
                )
                for bid, raw in ((7101, raw_a), (7102, raw_b)):
                    shards.put(bid, raw, "test")
                    db.mark_fetched(bid, _md5(raw), commit=True)

                build_catalog_incremental(db, shards, cat_db, calc_batch_fn=_fake_calc_ok, classify_batch_fn=_fake_classify_ok)

                def _new_clf(items):
                    preds, errs = {}, {}
                    for bid, _raw, stats in items:
                        self.assertIn("NM", stats)
                        self.assertIn("DT", stats)
                        # Verify JOIN + mod scaling supplies DT BPM (1.5x) & max_combo from normalized beatmaps table
                        self.assertAlmostEqual(stats["DT"]["bpm"], stats["NM"]["bpm"] * 1.5, places=3)
                        self.assertEqual(stats["NM"]["max_combo"], 200)
                        if bid == 7101:
                            preds[bid] = {"NM1": 0.9, "NM2": 0.025, "NM3": 0.025, "NM4": 0.025, "NM5": 0.025}
                        else:
                            errs[bid] = "synthetic failure"
                    return preds, errs

                res = incremental_builder.reclassify_catalog(shards, cat_db, classify_batch_fn=_new_clf)
                self.assertEqual(res["classified"], 1)
                self.assertEqual(res["failed"], 1)

                # --only-missing only retries the failed map (7102)
                seen: list[int] = []

                def _retry_clf(items):
                    seen.extend(bid for bid, _, _ in items)
                    return ({bid: {"NM1": 0.2, "NM2": 0.2, "NM3": 0.2, "NM4": 0.2, "NM5": 0.2} for bid, _, _ in items}, {})

                res2 = incremental_builder.reclassify_catalog(
                    shards, cat_db, only_missing=True, classify_batch_fn=_retry_clf
                )
                self.assertEqual(seen, [7102])
                self.assertEqual(res2["classified"], 1)

        # Verify download_osu_bytes falls back to second mirror on first failure
        calls = []

        def _fake_get(url, headers=None, timeout=20.0):
            calls.append(url)
            resp = MagicMock()
            if len(calls) == 1:
                resp.status_code = 404
                resp.content = b""
            else:
                resp.status_code = 200
                resp.content = b"osu file format v14"
            return resp

        with patch.object(fetcher.requests, "get", side_effect=_fake_get):
            self.assertEqual(fetcher.download_osu_bytes(999), b"osu file format v14")
            self.assertEqual(len(calls), 2)

    def test_timed_worker_loop_inprocess_and_builder_error_quarantines(self):
        # Exercise _timed_worker_loop directly in-process via multiprocessing.Pipe so coverage tracks every branch
        import multiprocessing

        parent_conn, child_conn = multiprocessing.Pipe()
        raw_ok = _make_osu_bytes(beatmap_id=6001, num_objects=10)
        parent_conn.send((6001, raw_ok))
        parent_conn.send((6002, b""))  # triggers error or empty calc
        parent_conn.send(None)
        incremental_builder._timed_worker_loop(child_conn)
        self.assertTrue(parent_conn.recv()["ready"])
        self.assertTrue(parent_conn.recv()["ok"])
        _ = parent_conn.recv()
        parent_conn.close()

        # Exercise builder error quarantines: shard corrupt, invalid variant stats, missing prediction, db_insert_error
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            cat_db = root / "rec.db"
            raw_a = _make_osu_bytes(beatmap_id=6101, beatmapset_id=610, num_objects=10)
            raw_b = _make_osu_bytes(beatmap_id=6102, beatmapset_id=610, num_objects=10)
            raw_c = _make_osu_bytes(beatmap_id=6103, beatmapset_id=610, num_objects=10)
            raw_d = _make_osu_bytes(beatmap_id=6104, beatmapset_id=610, num_objects=10)

            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                db.upsert_api_beatmapset(
                    {
                        "id": 610,
                        "status": "graveyard",
                        "last_updated": "2024-01-01T00:00:00Z",
                        "beatmaps": [
                            {"id": 6101, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_a), "ar": 9.0},
                            {"id": 6102, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_b), "ar": 9.0},
                            {"id": 6103, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_c), "ar": 9.0},
                            {"id": 6104, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw_d), "ar": 9.0},
                        ],
                    },
                    commit=True,
                )
                for bid, raw in ((6101, raw_a), (6102, raw_b), (6103, raw_c), (6104, raw_d)):
                    shards.put(bid, raw, "test")
                    db.mark_fetched(bid, _md5(raw), commit=True)

                # Corrupt 6101 in shard so shard_store.get raises ValueError
                c_sh = shards._get_conn(shards.shard_index(6101))
                c_sh.execute("UPDATE osu_files SET md5 = ? WHERE beatmap_id = 6101", (b"\x00" * 16,))
                c_sh.commit()

                def _calc_special(items):
                    out = _fake_calc_ok(items)
                    if 6102 in out:
                        # Inject NaN star rating -> invalid_stats quarantine
                        out[6102]["variant_results"]["NM"] = ([], SimpleCalcResult(math.nan, 10, 100.0, 50.0, 30.0, 20.0, 0.0))
                    return out

                def _clf_drop_6103(items):
                    # Omit 6103 from preds without explicit error -> missing prediction quarantine
                    preds = {bid: {"NM1": 0.4, "NM2": 0.2, "NM3": 0.2, "NM4": 0.1, "NM5": 0.1} for bid, _, _ in items if bid != 6103}
                    return preds, {}

                with patch.object(incremental_builder, "insert_variant", side_effect=RuntimeError("db boom")):
                    res = build_catalog_incremental(
                        db,
                        shards,
                        cat_db,
                        limit=10,
                        calc_batch_fn=_calc_special,
                        classify_batch_fn=_clf_drop_6103,
                    )
                self.assertEqual(res["quarantined"], 4)
                reasons = dict(
                    db.conn.execute("SELECT beatmap_id, quarantine_reason FROM beatmaps ORDER BY beatmap_id").fetchall()
                )
                self.assertEqual(
                    reasons,
                    {
                        6101: "parse_error",
                        6102: "invalid_stats",
                        6103: "classifier_failed",
                        6104: "db_insert_error",
                    },
                )


class TestHybridProgressAndLogging(unittest.TestCase):
    def test_should_use_tqdm_and_format_duration(self):
        tty_stream = MagicMock()
        tty_stream.isatty.return_value = True
        non_tty_stream = MagicMock()
        non_tty_stream.isatty.return_value = False

        self.assertTrue(progress.should_use_tqdm(no_progress=False, stream=tty_stream))
        self.assertFalse(progress.should_use_tqdm(no_progress=True, stream=tty_stream))
        self.assertFalse(progress.should_use_tqdm(no_progress=False, stream=non_tty_stream))

        self.assertEqual(progress._format_duration(42), "42s")
        self.assertEqual(progress._format_duration(125), "2m05s")
        self.assertEqual(progress._format_duration(3661), "1h01m01s")

    def test_setup_logging_and_progress_tracker_modes(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)

            # 1. Non-TTY mode: INFO heartbeats go to both rotating log file and stderr
            logger, log_path = progress.setup_ingest_logging(root, "fetch", use_tqdm=False)
            self.assertEqual(log_path.name, "ingest_fetch.log")
            with progress.ProgressTracker(
                "fetch",
                total=4,
                unit="set",
                use_tqdm=False,
                heartbeat_seconds=0.0,
                heartbeat_items=2,
                logger=logger,
            ) as bar:
                bar.update(2, stored=5, MB="0.2")
                bar.update(2, stored=10, MB="0.4")

            text = log_path.read_text(encoding="utf-8")
            self.assertIn("[fetch] started (total=4 set)", text)
            self.assertIn("[fetch] progress: 2/4 (50.0%)", text)
            self.assertIn("[fetch] done: 4/4 (100.0%)", text)
            self.assertIn("stored=10", text)

            # 2. TTY tqdm mode: warnings route via tqdm.write, unknown total & abort path logged cleanly
            logger2, log_path2 = progress.setup_ingest_logging(root, "sync", use_tqdm=True)

            def _run_aborting_tracker() -> None:
                with progress.ProgressTracker(
                    "sync:any",
                    total=None,
                    unit="set",
                    use_tqdm=True,
                    heartbeat_items=1,
                    logger=logger2,
                ) as bar2:
                    bar2.update(1, cursor="2020-05")
                    logger2.warning("synthetic 429 backoff")
                    raise RuntimeError("boom")

            with patch.object(progress, "_tqdm") as mock_tqdm_cls:
                mock_bar = MagicMock()
                mock_tqdm_cls.return_value = mock_bar
                with self.assertRaises(RuntimeError):
                    _run_aborting_tracker()
                mock_bar.update.assert_called_once_with(1)
                mock_bar.set_postfix.assert_called_once()
                mock_bar.close.assert_called_once()
                mock_tqdm_cls.write.assert_called()

            text2 = log_path2.read_text(encoding="utf-8")
            self.assertIn("synthetic 429 backoff", text2)
            self.assertIn("[sync:any] aborted at 1 set: RuntimeError: boom", text2)

            # Cleanly close handlers before tempdir cleanup
            for h in list(logger2.handlers):
                logger2.removeHandler(h)
                h.close()

    def test_third_party_mirror_4xx_disables_host_and_transient_4xx_pauses(self):
        raw_1 = _make_osu_bytes(beatmap_id=9301, beatmapset_id=930, version="One")
        raw_2 = _make_osu_bytes(beatmap_id=9302, beatmapset_id=931, version="Two")
        raw_3 = _make_osu_bytes(beatmap_id=9303, beatmapset_id=932, version="Three")
        raw_4 = _make_osu_bytes(beatmap_id=9304, beatmapset_id=933, version="Four")

        pacer = _FakePacer(
            {
                "https://osu.direct/api/osu/9301": 403,
                "https://osu.direct/api/osu/9302": 403,
                "https://osu.direct/api/osu/9303": 403,
                "https://osu.direct/api/osu/9304": 403,
                "https://osu.ppy.sh/osu/9301": raw_1,
                "https://osu.ppy.sh/osu/9302": raw_2,
                "https://osu.ppy.sh/osu/9303": raw_3,
                "https://osu.ppy.sh/osu/9304": 404,
            }
        )
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with IngestStateDB(root / "ingest_state.db") as db, OsuShardStore(root / "shards", num_shards=4) as shards:
                for sid, bid, raw in [(930, 9301, raw_1), (931, 9302, raw_2), (932, 9303, raw_3), (933, 9304, raw_4)]:
                    db.upsert_api_beatmapset(
                        {
                            "id": sid,
                            "status": "graveyard",
                            "last_updated": "2026-12-01T00:00:00Z",
                            "beatmaps": [
                                {"id": bid, "mode_int": 0, "status": "graveyard", "checksum": _md5(raw), "ar": 9.0}
                            ],
                        },
                        commit=True,
                    )
                summary = fetch_pending_beatmaps(
                    db,
                    shards,
                    batch_sets=1,
                    workers_per_host={fetcher.HOST_OFFICIAL: 1, fetcher.HOST_OSU_DIRECT: 1},
                    pacer=pacer,
                )
                self.assertEqual(summary.diffs_stored, 3)
                self.assertEqual(summary.diffs_failed, 1)
                self.assertTrue(pacer.is_host_disabled(fetcher.HOST_OSU_DIRECT))
                self.assertFalse(pacer.can_call(fetcher.HOST_OSU_DIRECT))
                direct_calls = [url for host, url, _ in pacer.calls if host == fetcher.HOST_OSU_DIRECT]
                # Once osu.direct returns 403, its worker exits and subsequent diffs skip it.
                self.assertLessEqual(len(direct_calls), 1)

        # Transient 4xx (424 Failed Dependency / 408 Request Timeout) pauses instead of permanently disabling.
        p_424 = HostPacer(intervals={"osu.direct": 0.0})
        fetcher._handle_4xx_response(
            p_424,
            fetcher.HOST_OSU_DIRECT,
            HttpResult(424, {}, b'{"error":"upstream timeout"}', "https://osu.direct/api/osu/1"),
        )
        self.assertFalse(p_424.is_host_disabled(fetcher.HOST_OSU_DIRECT))
        self.assertGreater(p_424.host_cooldown_remaining(fetcher.HOST_OSU_DIRECT), 20.0)

    def test_rolling_daily_cap_and_ratelimit_headers(self):
        # Rolling 24h cap (tested with short window): allows N calls, pauses with positive cooldown, then re-opens.
        p_cap = HostPacer(
            intervals={"osu.direct": 0.0},
            daily_caps={"osu.direct": 2},
            daily_window_seconds=0.05,
            max_retries=0,
        )
        ok_res = HttpResult(200, {}, b"ok", "https://osu.direct/api/osu/1", wire_bytes=2)
        with patch.object(p_cap, "_http_get", return_value=ok_res):
            self.assertEqual(p_cap.request("osu.direct", "https://osu.direct/api/osu/1", fail_fast_429=True).status, 200)
            self.assertEqual(p_cap.request("osu.direct", "https://osu.direct/api/osu/2", fail_fast_429=True).status, 200)
            capped = p_cap.request("osu.direct", "https://osu.direct/api/osu/3", fail_fast_429=True)
            self.assertEqual(capped.status, 0)
            self.assertIn("daily_cap_reached", capped.error)
            self.assertGreater(p_cap.host_cooldown_remaining("osu.direct"), 0.0)
            time.sleep(0.06)
            self.assertTrue(p_cap.can_call("osu.direct"))
            self.assertEqual(p_cap.request("osu.direct", "https://osu.direct/api/osu/4", fail_fast_429=True).status, 200)

        # Standard ratelimit-remaining/ratelimit-reset (without x- prefix) triggers proactive cooldown
        p_hdr = HostPacer(intervals={"osu.direct": 0.0}, max_retries=0)
        r_proactive = HttpResult(200, {"ratelimit-remaining": "2", "ratelimit-reset": "20"}, b"ok", "https://osu.direct/api/osu/1", wire_bytes=2)
        with patch.object(p_hdr, "_http_get", return_value=r_proactive):
            self.assertEqual(p_hdr.request("osu.direct", "https://osu.direct/api/osu/1").status, 200)
        self.assertGreater(p_hdr.host_cooldown_remaining("osu.direct"), 15.0)

    def test_open_catalog_db_migrates_legacy_variants_and_preserves_predictions(self):
        from catalog.ingest.incremental_builder import _open_catalog_db

        with TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "legacy_recommender.db"
            conn = sqlite3.connect(db_path)
            conn.executescript("""
                CREATE TABLE beatmaps (
                    beatmap_id TEXT PRIMARY KEY, beatmapset_id TEXT, md5 TEXT,
                    title TEXT NOT NULL, artist TEXT NOT NULL, creator TEXT NOT NULL,
                    version TEXT NOT NULL, preview_time REAL NOT NULL,
                    year INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL,
                    hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL,
                    slider_multiplier REAL, slider_tick REAL, bpm REAL, min_bpm REAL, max_bpm REAL,
                    length_seconds REAL NOT NULL, object_count INTEGER NOT NULL
                );
                CREATE TABLE beatmap_variants (
                    variant_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    beatmap_id TEXT NOT NULL, beatmapset_id TEXT, mods TEXT NOT NULL,
                    year INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL,
                    hp_drain REAL NOT NULL, circle_size REAL NOT NULL, od REAL NOT NULL, ar REAL NOT NULL,
                    star_rating REAL NOT NULL, max_combo INTEGER, bpm REAL, min_bpm REAL, max_bpm REAL,
                    length_seconds REAL NOT NULL, object_count INTEGER NOT NULL,
                    pp REAL, pp_aim REAL, pp_speed REAL, pp_acc REAL, pp_flashlight REAL,
                    UNIQUE (beatmap_id, mods)
                );
                CREATE TABLE variant_predictions (
                    variant_id INTEGER PRIMARY KEY, nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL,
                    FOREIGN KEY (variant_id) REFERENCES beatmap_variants(variant_id) ON DELETE CASCADE
                );
                INSERT INTO beatmaps VALUES ('100', '10', 'abc', 'Song', 'Art', 'Map', 'Diff', 0, 2024, 'ranked', 5, 4, 8, 9, 1.4, 1, 180, 180, 180, 120, 400);
                INSERT INTO beatmap_variants VALUES (42, '100', '10', 'NM', 2024, 'ranked', 5, 4, 8, 9, 5.5, 650, 180, 180, 180, 120, 400, 250, 110, 80, 60, NULL);
                INSERT INTO variant_predictions VALUES (42, 0.5, 0.2, 0.1, 0.1, 0.1);
            """)
            conn.commit()
            conn.close()

            migrated = _open_catalog_db(db_path)
            try:
                var_cols = {r[1] for r in migrated.execute("PRAGMA table_info(beatmap_variants)").fetchall()}
                self.assertNotIn("hp_drain", var_cols)
                self.assertEqual(migrated.execute("SELECT max_combo FROM beatmaps WHERE beatmap_id = '100'").fetchone()[0], 650)
                self.assertEqual(migrated.execute("SELECT variant_id, star_rating FROM beatmap_variants WHERE beatmap_id = '100'").fetchone(), (42, 5.5))
                self.assertEqual(migrated.execute("SELECT nm1 FROM variant_predictions WHERE variant_id = 42").fetchone()[0], 0.5)
            finally:
                migrated.close()


if __name__ == "__main__":
    unittest.main()
