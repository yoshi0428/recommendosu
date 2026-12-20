from catalog.db_setup.parser import decode_osu_bytes, parse_osu_file


def test_decode_osu_bytes_encodings():
    text = "osu file format v14\nTitle: Café"
    assert decode_osu_bytes(text.encode("utf-16")) == text
    assert decode_osu_bytes(b"\xfe\xff" + text.encode("utf-16-be")) == text
    assert decode_osu_bytes(text.encode("utf-8-sig")) == text
    # Invalid UTF-8 bytes fall back to latin-1
    latin_raw = b"Title: Caf\xe9"
    assert decode_osu_bytes(latin_raw) == "Title: Café"


def test_parse_osu_file_non_standard_mode_returns_none(tmp_path):
    p = tmp_path / "taiko.osu"
    p.write_text("[General]\nMode: 1\n[HitObjects]\n100,100,0,1,0\n")
    assert parse_osu_file(p) is None


def test_parse_osu_file_utf16_and_malformed_lines(tmp_path):
    content = (
        "osu file format v14\n\n"
        "[General]\n"
        "MalformedLineWithoutColon\n"
        "PreviewTime: not_an_int\n"
        "Mode: bad_mode\n\n"
        "[Metadata]\n"
        "NoColonHere\n"
        "Title: Test Song\n"
        "Artist: Test Artist\n"
        "Creator: Mapper\n"
        "Version: Insane\n"
        "BeatmapID: not_numeric\n"
        "BeatmapSetID: also_bad\n\n"
        "[Difficulty]\n"
        "NoColonInDifficulty\n"
        "UnknownKey: 5\n"
        "HPDrainRate: 6\n"
        "CircleSize: 4\n"
        "OverallDifficulty: bad_float\n"
        "ApproachRate: 9.2\n"
        "SliderMultiplier: 1.6\n"
        "SliderTickRate: 2\n\n"
        "[TimingPoints]\n"
        "only_one_field\n"
        "bad_time,500\n"
        "0,500,4,2,0,50,1,0\n"
        "1000,-100,4,2,0,50,0,0\n"
        "2000,300,4,2,0,50,1,0\n\n"
        "[HitObjects]\n"
        "short,line\n"
        "bad_x,100,500,1,0\n"
        "100,100,1000,1,0,0:0:0:0:\n"  # circle
        "200,100,2000,2,0,L|250:100,1\n"  # slider WITHOUT length field (len == 7) -> skipped
        "200,100,2500,2,0,L|250:100,1,100\n"  # valid slider (len == 8)
        "256,192,4000,8,0,5000\n"  # spinner -> skipped
    )
    p = tmp_path / "utf16_map.osu"
    p.write_bytes(content.encode("utf-16"))

    data = parse_osu_file(p)
    assert data is not None
    assert data["preview_time"] == 0
    assert data["mode"] == 0
    assert data["title"] == "Test Song"
    assert data["artist"] == "Test Artist"
    assert data["creator"] == "Mapper"
    assert data["version"] == "Insane"
    assert data["beatmap_id"] is None
    assert data["beatmapset_id"] is None
    assert data["hp_drain"] == 6.0
    assert data["circle_size"] == 4.0
    assert data["od"] is None
    assert data["ar"] == 9.2
    assert data["slider_multiplier"] == 1.6
    assert data["slider_tick"] == 2.0
    # Primary BPM is first uninherited (60000 / 500 = 120), max is 60000 / 300 = 200
    assert data["bpm"] == 120.0
    assert data["min_bpm"] == 120.0
    assert data["max_bpm"] == 200.0
    # Only the circle (1000ms) and valid slider (2500ms) count
    assert data["object_count"] == 2
    assert data["length_seconds"] == 1.5


def test_parse_osu_file_single_object_has_zero_length(tmp_path):
    p = tmp_path / "one_obj.osu"
    p.write_text("[General]\nMode: 0\n[HitObjects]\n100,100,1500,1,0\n")
    data = parse_osu_file(p)
    assert data is not None
    assert data["object_count"] == 1
    assert data["length_seconds"] == 0.0
    assert data["bpm"] is None
