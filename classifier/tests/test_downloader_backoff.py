from unittest.mock import MagicMock

import httpx

from classifier.dot_osu_extract import downloader_backoff as dl


def test_backoff_delay_and_retry_after(monkeypatch):
    monkeypatch.setattr(dl.random, "uniform", lambda a, b: 1.0)
    assert dl.backoff_delay(0) == dl.INITIAL_BACKOFF
    assert dl.backoff_delay(1) == dl.INITIAL_BACKOFF * 2
    assert dl.backoff_delay(100) == dl.MAX_BACKOFF

    resp_ok = httpx.Response(429, headers={"Retry-After": "12.5"})
    assert dl.get_retry_delay(resp_ok, 0) == 12.5

    resp_cap = httpx.Response(429, headers={"Retry-After": "9999"})
    assert dl.get_retry_delay(resp_cap, 0) == dl.MAX_BACKOFF

    resp_bad = httpx.Response(429, headers={"Retry-After": "soon"})
    assert dl.get_retry_delay(resp_bad, 0) == dl.INITIAL_BACKOFF

    resp_missing = httpx.Response(429)
    assert dl.get_retry_delay(resp_missing, 1) == dl.INITIAL_BACKOFF * 2


def test_download_file_success_and_error_paths(tmp_path, monkeypatch):
    sleeps = []
    monkeypatch.setattr(dl.time, "sleep", sleeps.append)
    monkeypatch.setattr(dl, "MAX_RETRIES", 2)
    monkeypatch.setattr(dl.random, "uniform", lambda a, b: 1.0)

    # 1. Immediate 200
    session = MagicMock()
    session.get.return_value = httpx.Response(200, content=b"osu data")
    dest = tmp_path / "1.osu"
    assert dl.download_file(session, 1, dest) is True
    assert dest.read_bytes() == b"osu data"
    assert sleeps == []

    # 2. Non-retryable 404
    session.get.return_value = httpx.Response(404)
    assert dl.download_file(session, 2, tmp_path / "2.osu") is False
    assert sleeps == []

    # 3. Retry 429 -> 503 -> HTTPError -> fails when exhausted (MAX_RETRIES=2 => 3 attempts)
    session.get.side_effect = [
        httpx.Response(429, headers={"Retry-After": "1"}),
        httpx.Response(503),
        httpx.ConnectError("offline"),
    ]
    assert dl.download_file(session, 3, tmp_path / "3.osu") is False
    assert len(sleeps) == 2

    # 4. Transient network error then 200 succeeds
    sleeps.clear()
    session.get.side_effect = [
        httpx.ReadTimeout("slow"),
        httpx.Response(200, content=b"recovered"),
    ]
    dest4 = tmp_path / "4.osu"
    assert dl.download_file(session, 4, dest4) is True
    assert dest4.read_bytes() == b"recovered"
    assert len(sleeps) == 1


def test_download_beatmaps_skips_existing_and_paces(tmp_path, monkeypatch):
    sleeps = []
    monkeypatch.setattr(dl.time, "sleep", sleeps.append)
    monkeypatch.setattr(dl.random, "uniform", lambda a, b: 1.0)

    in_txt = tmp_path / "NM1.txt"
    in_txt.write_text("100\n\n200\n300\n")
    out_dir = tmp_path / "out"
    out_dir.mkdir()
    (out_dir / "100.osu").write_bytes(b"already here")

    downloaded = []

    def fake_download_file(session, bid, file_path):
        downloaded.append(bid)
        return bid == "200"

    monkeypatch.setattr(dl, "download_file", fake_download_file)

    dl.download_beatmaps(in_txt, out_dir)
    assert downloaded == ["200", "300"]
    # Sleeps after index 2 (200), not after index 1 (skipped) and not after index 3 (last)
    assert sleeps == [dl.REQUEST_DELAY]


def test_output_folder(tmp_path):
    txt = tmp_path / "expanded_collection" / "NM1.txt"
    txt.parent.mkdir()
    txt.write_text("")
    assert dl.output_folder(txt) == dl.OUTPUTS / "expanded_collection" / "NM1"
