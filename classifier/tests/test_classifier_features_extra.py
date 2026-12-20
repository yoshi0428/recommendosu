from classifier.core import features


def test_beatmapset_id_positive_and_fallback(tmp_path):
    p_pos = tmp_path / "123.osu"
    p_pos.write_text("[Metadata]\nBeatmapSetID: 4567\n")
    assert features.beatmapset_id(p_pos) == "4567"

    p_neg = tmp_path / "789.osu"
    p_neg.write_text("[Metadata]\nBeatmapSetID: -1\n")
    assert features.beatmapset_id(p_neg) == "map-789"


def test_parse_osu_text_edge_cases(tmp_path):
    # Includes: non-colon lines, bad Mode, bad Difficulty float, short timing line, bad timing floats,
    # invalid kiai flag, kiai toggle, inherited SV, slider with invalid slides/length,
    # slider with straight > length clamping, even slides returning to head, spinner with valid & invalid end_t,
    # short/malformed hitobject lines.
    osu_text = (
        "osu file format v14\n"
        "[General]\n"
        "NoColonHere\n"
        "Mode: bad_mode\n"
        "[Difficulty]\n"
        "CircleSize: bad_float\n"
        "SliderMultiplier: 1.4\n"
        "[TimingPoints]\n"
        "short_line\n"
        "bad_t,500\n"
        "0,500,4,2,0,50,1,bad_kiai\n"
        "500,-50,4,2,0,50,0,1\n"
        "1000,-200,4,2,0,50,0,0\n"
        "[HitObjects]\n"
        "short,line\n"
        "bad,100,0,1,0\n"
        "100,100,0,1,0\n"
        "100,100,250,2,0,L|300:100,bad_slides,bad_len\n"
        "100,100,500,2,0,L|400:100,1,50\n"
        "100,100,750,2,0,L|200:100,2,100\n"
        "256,192,1000,8,0,1500\n"
        "256,192,1600,8,0,bad_end\n"
    )
    p = tmp_path / "edge.osu"
    p.write_text(osu_text)

    status, vec = features.extract_osu_features_safe(p)
    assert status == "ok"
    assert len(vec) == len(features.OSU_FEATURES)

    # Non-standard mode -> skipped
    p_taiko = tmp_path / "taiko.osu"
    p_taiko.write_text("[General]\nMode: 1\n[TimingPoints]\n0,500,4,2,0,50,1,0\n[HitObjects]\n100,100,0,1,0\n")
    status_skip, reason = features.extract_osu_features_safe(p_taiko)
    assert status_skip == "skipped"
    assert "Not an osu!standard map" in reason

    # Missing file -> failed
    status_fail, err = features.extract_osu_features_safe(tmp_path / "nonexistent.osu")
    assert status_fail == "failed"
    assert "FileNotFoundError" in err
