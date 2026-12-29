import csv
import io
import json
import sys
import urllib.error

import pytest

from classifier.dot_osu_extract import osucollector_scraper as scraper


class _FakeResponse:
    def __init__(self, body: bytes):
        self._body = body

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def _http_error(code, headers=None):
    return urllib.error.HTTPError("https://example.com", code, "err", headers or {}, io.BytesIO(b""))


def test_http_retry_wait():
    err_400 = _http_error(400)
    with pytest.raises(urllib.error.HTTPError):
        scraper._http_retry_wait(err_400, 2.0)

    assert scraper._http_retry_wait(_http_error(429, {"Retry-After": "7"}), 2.0) == 7.0
    assert scraper._http_retry_wait(_http_error(429, {"Retry-After": "9999"}), 2.0) == 120.0
    assert scraper._http_retry_wait(_http_error(429, {"Retry-After": "abc"}), 2.0) == 2.0
    assert scraper._http_retry_wait(_http_error(502), 4.0) == 4.0


def test_http_get_paths(monkeypatch):
    sleeps = []
    monkeypatch.setattr(scraper.time, "sleep", sleeps.append)

    # 1. Success
    monkeypatch.setattr(scraper.urllib.request, "urlopen", lambda req, timeout=30: _FakeResponse(b"ok"))
    assert scraper.http_get("https://example.com") == b"ok"

    # 2. 404 -> None
    def raise_404(req, timeout=30):
        raise _http_error(404)

    monkeypatch.setattr(scraper.urllib.request, "urlopen", raise_404)
    assert scraper.http_get("https://example.com") is None

    # 3. 403 -> re-raised immediately
    def raise_403(req, timeout=30):
        raise _http_error(403)

    monkeypatch.setattr(scraper.urllib.request, "urlopen", raise_403)
    with pytest.raises(urllib.error.HTTPError):
        scraper.http_get("https://example.com")

    # 4. Retry on 429 and URLError, then succeed
    outcomes = iter([
        _http_error(429, {"Retry-After": "3"}),
        urllib.error.URLError("down"),
        _FakeResponse(b"done"),
    ])

    def flaky(req, timeout=30):
        item = next(outcomes)
        if isinstance(item, Exception):
            raise item
        return item

    monkeypatch.setattr(scraper.urllib.request, "urlopen", flaky)
    assert scraper.http_get("https://example.com", retries=4) == b"done"
    assert sleeps == [3.0, 4.0]

    # 5. Exhausted retries -> RuntimeError
    def always_timeout(req, timeout=30):
        raise TimeoutError("timed out")

    monkeypatch.setattr(scraper.urllib.request, "urlopen", always_timeout)
    with pytest.raises(RuntimeError, match="giving up on"):
        scraper.http_get("https://example.com", retries=2)


def test_get_json_retries_invalid_and_none(monkeypatch):
    sleeps = []
    monkeypatch.setattr(scraper.time, "sleep", sleeps.append)

    responses = iter([None, b"<html>rate limited</html>", b'{"ok": 1}'])
    monkeypatch.setattr(scraper, "http_get", lambda _url: next(responses))
    assert scraper.get_json("https://example.com/api", tries=5) == {"ok": 1}
    assert sleeps == [3.0, 6.0]

    sleeps.clear()
    monkeypatch.setattr(scraper, "http_get", lambda _url: b"not json")
    with pytest.raises(RuntimeError, match="no JSON from"):
        scraper.get_json("https://example.com/api", tries=2)
    # Should sleep only between attempts (1 sleep for 2 tries, not after final failure)
    assert len(sleeps) == 1

    monkeypatch.setattr(scraper, "http_get", lambda _url: None)
    with pytest.raises(RuntimeError, match="404"):
        scraper.user_collection_ids("missing")


def test_user_collection_ids_and_split_name(monkeypatch):
    html = b'<a href="/collections/200">A</a><a href="/collections/100">B</a><a href="/collections/200">Dup</a>'
    monkeypatch.setattr(scraper, "http_get", lambda _url: html)
    assert scraper.user_collection_ids("123") == [100, 200]

    assert scraper.split_name("HR2 · Precision") == ("HR2", "Precision")
    assert scraper.split_name("NM 1 · Consistency") == ("NM1", "Consistency")
    assert scraper.split_name("TB") == ("TB", "")


def test_scrape_caching_refresh_and_write_outputs(tmp_path, monkeypatch):
    monkeypatch.setattr(scraper.time, "sleep", lambda _: None)
    work_dir = tmp_path / "work"
    ids_dir = tmp_path / "ids"
    ids_dir.mkdir()
    stale = ids_dir / "STALE.txt"
    stale.write_text("999\n")

    payload = {
        "name": "NM1 · Aim",
        "beatmapCount": 3,  # mismatch with actual 2 triggers site-says note
        "beatmapsets": [
            {
                "id": 10,
                "beatmaps": [
                    {"id": 101, "checksum": "abc"},
                    {"id": 102, "checksum": None},
                ],
            }
        ],
    }
    fetch_calls = []

    def fake_get_json(url):
        fetch_calls.append(url)
        return payload

    monkeypatch.setattr(scraper, "get_json", fake_get_json)

    # First scrape fetches live and caches JSON
    rows = scraper.scrape([55], work_dir, refresh=False)
    assert len(rows) == 2
    assert len(fetch_calls) == 1
    assert (work_dir / "json" / "55.json").exists()

    # Second scrape uses cache (no new fetch)
    rows_cached = scraper.scrape([55], work_dir, refresh=False)
    assert rows_cached == rows
    assert len(fetch_calls) == 1

    # Third scrape with refresh=True re-fetches
    scraper.scrape([55], work_dir, refresh=True)
    assert len(fetch_calls) == 2

    # Write outputs removes STALE.txt and writes NM1.txt + manifest.csv
    scraper.write_outputs(rows, ids_dir, work_dir)
    assert not stale.exists()
    assert (ids_dir / "NM1.txt").read_text() == "101\n102\n"
    with open(work_dir / "manifest.csv", newline="", encoding="utf-8") as f:
        manifest = list(csv.DictReader(f))
    assert len(manifest) == 2
    assert manifest[0]["slot"] == "NM1"
    assert manifest[1]["checksum"] == ""


def test_main_cli_collections_and_user(tmp_path, monkeypatch):
    monkeypatch.setattr(scraper.time, "sleep", lambda _: None)
    work_dir = tmp_path / "work"
    ids_dir = tmp_path / "ids"

    sample_collection = {
        "name": "NM2 · Streams",
        "beatmapCount": 1,
        "beatmapsets": [{"id": 20, "beatmaps": [{"id": 201, "checksum": "xyz"}]}],
    }
    monkeypatch.setattr(scraper, "get_json", lambda _url: sample_collection)

    # 1. Explicit --collections
    monkeypatch.setattr(
        sys,
        "argv",
        ["scraper.py", "--collections", "77", "--ids-dir", str(ids_dir), "--work-dir", str(work_dir)],
    )
    scraper.main()
    assert (ids_dir / "NM2.txt").read_text() == "201\n"

    # 2. --user fallback
    monkeypatch.setattr(scraper, "user_collection_ids", lambda u: [77])
    monkeypatch.setattr(
        sys,
        "argv",
        ["scraper.py", "--user", "42", "--ids-dir", str(ids_dir), "--work-dir", str(work_dir)],
    )
    scraper.main()
    assert json.loads((work_dir / "json" / "77.json").read_text())["name"] == "NM2 · Streams"
