import zipfile

from catalog.data import extract_osu


def test_unique_output_path_handles_collisions(tmp_path):
    first = extract_osu._unique_output_path(tmp_path, "map.osu")
    assert first == str(tmp_path / "map.osu")
    (tmp_path / "map.osu").write_text("a")

    second = extract_osu._unique_output_path(tmp_path, "map.osu")
    assert second == str(tmp_path / "map_1.osu")
    (tmp_path / "map_1.osu").write_text("b")

    third = extract_osu._unique_output_path(tmp_path, "map.osu")
    assert third == str(tmp_path / "map_2.osu")


def test_extract_archive_valid_and_errors(tmp_path, monkeypatch):
    out_dir = tmp_path / "out"
    out_dir.mkdir()

    osz = tmp_path / "pack.osz"
    with zipfile.ZipFile(osz, "w") as zf:
        zf.writestr("sub/diff1.osu", b"osu1")
        zf.writestr("diff2.OSU", b"osu2")
        zf.writestr("audio.mp3", b"not osu")
        zf.writestr("weird_dir.osu/", b"")  # directory entry with empty basename

    count = extract_osu._extract_archive(osz, out_dir)
    assert count == 2
    assert (out_dir / "diff1.osu").read_bytes() == b"osu1"
    assert (out_dir / "diff2.OSU").read_bytes() == b"osu2"
    assert not (out_dir / "audio.mp3").exists()

    # BadZipFile returns 0 without raising
    bad = tmp_path / "corrupt.osz"
    bad.write_bytes(b"not a zip")
    assert extract_osu._extract_archive(bad, out_dir) == 0

    # Generic OSError / RuntimeError returns 0 without raising
    assert extract_osu._extract_archive(tmp_path / "missing.osz", out_dir) == 0

    def boom(*_args, **_kwargs):
        raise RuntimeError("zip failure")

    monkeypatch.setattr(extract_osu.zipfile, "ZipFile", boom)
    assert extract_osu._extract_archive(osz, out_dir) == 0


def test_extract_osu_files_recursive_and_dedup_names(tmp_path):
    root = tmp_path / "packs"
    (root / "2024").mkdir(parents=True)
    (root / "2025").mkdir(parents=True)

    with zipfile.ZipFile(root / "2024" / "a.osz", "w") as zf:
        zf.writestr("shared.osu", b"from_a")
    with zipfile.ZipFile(root / "2025" / "b.OSZ", "w") as zf:
        zf.writestr("shared.osu", b"from_b")
    (root / "2025" / "ignore.txt").write_text("hi")

    out_dir = tmp_path / "extracted"
    extract_osu.extract_osu_files(root, out_dir)

    extracted_files = sorted(out_dir.glob("*.osu"))
    assert len(extracted_files) == 2
    contents = {p.read_bytes() for p in extracted_files}
    assert contents == {b"from_a", b"from_b"}
