"""Offline unit tests for catalog.colab_bootstrap with an in-memory HTTP Range fake."""

from __future__ import annotations

import io
from pathlib import Path
import struct
import zipfile

import pytest

from catalog import colab_bootstrap as cb


class _FakeRangeResponse(io.BytesIO):
    """Minimal file-like HTTP response supporting ``with urlopen(...) as resp:``."""

    def __init__(self, data: bytes, headers: dict[str, str]) -> None:
        super().__init__(data)
        self.headers = headers

    def __enter__(self) -> _FakeRangeResponse:
        return self

    def __exit__(self, *_exc) -> None:
        self.close()


def _make_urlopen(payload: bytes):
    total = len(payload)

    def _fake_urlopen(req, timeout=None):  # noqa: ARG001
        range_hdr = req.get_header("Range") if hasattr(req, "get_header") else None
        if not range_hdr or not range_hdr.startswith("bytes="):
            return _FakeRangeResponse(payload, {"Content-Length": str(total)})
        spec = range_hdr[len("bytes=") :]
        if spec.startswith("-"):
            start = max(0, total - int(spec[1:]))
            end = total - 1
        else:
            start_s, end_s = spec.split("-", 1)
            start = int(start_s)
            end = min(total - 1, int(end_s)) if end_s else total - 1
        chunk = payload[start : end + 1]
        return _FakeRangeResponse(
            chunk,
            {
                "Content-Range": f"bytes {start}-{end}/{total}",
                "Content-Length": str(len(chunk)),
            },
        )

    return _fake_urlopen


def _build_sample_zip(path: Path) -> bytes:
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr(
            "recommendosu-data/catalog/recommender.db",
            b"SQLITE_DUMMY" * 2000,
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr(
            "recommendosu-data/catalog/app.db",
            b"APP_DB_STORED" * 500,
            compress_type=zipfile.ZIP_STORED,
        )
        zf.writestr(
            "recommendosu-data/classifier/data/expanded/NM1/1001.osu",
            "osu file format v14\nTitle:Map1\n",
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr(
            "recommendosu-data/classifier/data/expanded/NM2/1002.osu",
            "osu file format v14\nTitle:Map2\n",
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr(
            "recommendosu-data/classifier/data/curated/NM1/1003.osu",
            "osu file format v14\nTitle:Map3\n",
            compress_type=zipfile.ZIP_DEFLATED,
        )
    return path.read_bytes()


def test_remote_zip_single_file_and_prefix_extraction(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    payload = _build_sample_zip(tmp_path / "sample.zip")
    monkeypatch.setattr(cb.urllib.request, "urlopen", _make_urlopen(payload))
    url = "https://example.test/archive.zip"

    entries = cb.read_remote_zip_entries(url)
    assert len(entries) == 5

    rec_dest = tmp_path / "out" / "recommender.db"
    cb.extract_remote_zip_file(url, "recommendosu-data/catalog/recommender.db", rec_dest, entries)
    assert rec_dest.read_bytes() == b"SQLITE_DUMMY" * 2000

    app_dest = tmp_path / "out" / "app.db"
    cb.extract_remote_zip_file(url, "recommendosu-data/catalog/app.db", app_dest, entries)
    assert app_dest.read_bytes() == b"APP_DB_STORED" * 500

    exp_dir = tmp_path / "out" / "expanded"
    count = cb.extract_remote_zip_prefix(
        url, "recommendosu-data/classifier/data/expanded/", exp_dir, entries
    )
    assert count == 2
    assert (exp_dir / "NM1" / "1001.osu").read_text(encoding="utf-8").endswith("Title:Map1\n")
    assert (exp_dir / "NM2" / "1002.osu").read_text(encoding="utf-8").endswith("Title:Map2\n")


def test_setup_notebook_archive_direct_and_idempotency(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    payload = _build_sample_zip(tmp_path / "sample.zip")
    monkeypatch.setattr(cb.urllib.request, "urlopen", _make_urlopen(payload))
    monkeypatch.setattr(cb, "_ensure_packages", lambda _pkgs: None)

    repo = tmp_path / "repo"
    cb.setup_notebook("catalog_analysis", repo_root=repo)
    assert (repo / "catalog" / "recommender.db").read_bytes() == b"SQLITE_DUMMY" * 2000

    cb.setup_notebook("recommender_evaluation", repo_root=repo)
    assert (repo / "catalog" / "app.db").read_bytes() == b"APP_DB_STORED" * 500

    cb.setup_notebook("dataset_analysis", repo_root=repo)
    assert (repo / "classifier" / "data" / "expanded" / "NM1" / "1001.osu").is_file()

    # Second run skips download when files already exist.
    monkeypatch.setattr(
        cb.urllib.request,
        "urlopen",
        lambda *_args, **_kwargs: pytest.fail("Should not re-download existing files"),
    )
    cb.setup_notebook("catalog_analysis", repo_root=repo)
    cb.setup_notebook("recommender_evaluation", repo_root=repo)
    cb.setup_notebook("model_evaluation", repo_root=repo)

    with pytest.raises(ValueError, match="Unknown notebook_name"):
        cb.setup_notebook("nonexistent", repo_root=repo)


def test_direct_drive_download_and_zip64_extra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(cb.urllib.request, "urlopen", _make_urlopen(b"DIRECT_BYTES"))
    dest = tmp_path / "direct.db"
    cb.download_drive_file("fake_id", dest)
    assert dest.read_bytes() == b"DIRECT_BYTES"

    extra = struct.pack("<HHQQQ", 0x0001, 24, 5_000_000_000, 4_500_000_000, 4_300_000_000)
    assert cb._resolve_zip64_extra(extra, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF) == (
        5_000_000_000,
        4_500_000_000,
        4_300_000_000,
    )


def test_safe_dest_path_rejects_traversal(tmp_path: Path) -> None:
    with pytest.raises(ValueError, match="unsafe archive path"):
        cb._safe_dest_path(tmp_path, "../escape.txt")
