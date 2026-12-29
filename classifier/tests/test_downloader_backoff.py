import urllib.error

from classifier.dot_osu_extract import downloader_backoff as dl


def test_backoff_delay_and_retry_after(monkeypatch):
    monkeypatch.setattr(dl.random, "uniform", lambda a, b: 1.0)
    assert dl.backoff_delay(0) == dl.INITIAL_BACKOFF
    assert dl.backoff_delay(1) == dl.INITIAL_BACKOFF * 2
    assert dl.backoff_delay(100) == dl.MAX_BACKOFF

    assert dl.get_retry_delay({"Retry-After": "12.5"}, 0) == 12.5
    assert dl.get_retry_delay({"Retry-After": "9999"}, 0) == dl.MAX_BACKOFF
    assert dl.get_retry_delay({"Retry-After": "soon"}, 0) == dl.INITIAL_BACKOFF
    assert dl.get_retry_delay({"Retry-After": "-5"}, 0) == dl.INITIAL_BACKOFF
    assert dl.get_retry_delay({"Retry-After": "nan"}, 0) == dl.INITIAL_BACKOFF
    assert dl.get_retry_delay({}, 1) == dl.INITIAL_BACKOFF * 2
    assert dl.get_retry_delay(None, 1) == dl.INITIAL_BACKOFF * 2


def test_download_file_success_and_error_paths(tmp_path, monkeypatch):
    sleeps = []
    monkeypatch.setattr(dl.time, "sleep", sleeps.append)
    monkeypatch.setattr(dl, "MAX_RETRIES", 2)
    monkeypatch.setattr(dl.random, "uniform", lambda a, b: 1.0)

    # 1. Immediate 200
    dest = tmp_path / "1.osu"
    assert dl.download_file(1, dest, fetch_fn=lambda _u: (200, {}, b"osu data")) is True
    assert dest.read_bytes() == b"osu data"
    assert sleeps == []

    # 2. Non-retryable 404
    assert dl.download_file(2, tmp_path / "2.osu", fetch_fn=lambda _u: (404, {}, b"")) is False
    assert sleeps == []

    # 3. Retry 429 -> 503 -> URLError -> fails when exhausted (MAX_RETRIES=2 => 3 attempts)
    seq = iter(
        [
            (429, {"Retry-After": "1"}, b""),
            (503, {}, b""),
            urllib.error.URLError("offline"),
        ]
    )

    def flaky(_u):
        nxt = next(seq)
        if isinstance(nxt, Exception):
            raise nxt
        return nxt

    assert dl.download_file(3, tmp_path / "3.osu", fetch_fn=flaky) is False
    assert len(sleeps) == 2

    # 4. Transient network error then 200 succeeds
    sleeps.clear()
    seq2 = iter([TimeoutError("slow"), (200, {}, b"recovered")])

    def flaky2(_u):
        nxt = next(seq2)
        if isinstance(nxt, Exception):
            raise nxt
        return nxt

    dest4 = tmp_path / "4.osu"
    assert dl.download_file(4, dest4, fetch_fn=flaky2) is True
    assert dest4.read_bytes() == b"recovered"
    assert len(sleeps) == 1

    # 5. Empty HTTP 200 and Cloudflare 522 are retried without writing empty file
    sleeps.clear()
    dest5 = tmp_path / "5.osu"
    seq3 = iter([(200, {}, b""), (522, {}, b""), (200, {}, b"valid")])
    assert dl.download_file(5, dest5, fetch_fn=lambda _u: next(seq3)) is True
    assert dest5.read_bytes() == b"valid"
    assert not dest5.with_name("5.osu.tmp").exists()
    assert len(sleeps) == 2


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

    def fake_download_file(bid, file_path):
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
