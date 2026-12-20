from types import SimpleNamespace
from unittest.mock import MagicMock

import httpx

from classifier import classify_beatmap
from classifier.core.inference import STAT_MODS, UnclassifiableBeatmap


def test_download_beatmap_success_and_failure(monkeypatch):
    def fake_get(url, headers=None, timeout=None, follow_redirects=None):
        if url.endswith("/123"):
            return httpx.Response(200, content=b"osu file format v14")
        return httpx.Response(404, content=b"not found")

    monkeypatch.setattr(classify_beatmap.httpx, "get", fake_get)
    assert classify_beatmap.download_beatmap(123) == b"osu file format v14"
    assert classify_beatmap.download_beatmap(999) is None


def test_get_stats_by_mod_paths(tmp_path, monkeypatch):
    # 1. Non-standard file -> None
    non_std = tmp_path / "taiko.osu"
    non_std.write_text("[General]\nMode: 1\n")
    assert classify_beatmap.get_stats_by_mod(non_std, MagicMock()) is None

    # 2. Valid file without AR (falls back to OD) + title/artist printed
    osu = tmp_path / "std.osu"
    osu.write_text(
        "osu file format v14\n[General]\nMode: 0\n"
        "[Metadata]\nTitle: Song\nArtist: Art\nCreator: Map\nVersion: Hard\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:7.5\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n"
        "[HitObjects]\n100,100,0,1,0\n200,100,500,1,0\n"
    )

    fake_diff = SimpleNamespace(
        stars=5.5,
        max_combo=120,
        pp=250.0,
        pp_aim=120.0,
        pp_speed=100.0,
        pp_acc=30.0,
        pp_flashlight=0.0,
    )
    monkeypatch.setattr(classify_beatmap, "calculate_difficulty", lambda *_a, **_kw: fake_diff)

    stats = classify_beatmap.get_stats_by_mod(osu, MagicMock())
    assert stats is not None
    assert set(stats.keys()) == set(STAT_MODS)
    assert stats["NM"]["ar"] == 7.5

    # 3. calculate_difficulty returns None -> returns None
    monkeypatch.setattr(classify_beatmap, "calculate_difficulty", lambda *_a, **_kw: None)
    assert classify_beatmap.get_stats_by_mod(osu, MagicMock()) is None


def test_test_model_on_beatmap_id_paths(monkeypatch, capsys):
    clf = MagicMock()
    calc = MagicMock()

    # 1. Download returns None
    monkeypatch.setattr(classify_beatmap, "download_beatmap", lambda _bid: None)
    classify_beatmap.test_model_on_beatmap_id(1, clf, calc)

    # 2. get_stats_by_mod returns None
    monkeypatch.setattr(classify_beatmap, "download_beatmap", lambda _bid: b"raw")
    monkeypatch.setattr(classify_beatmap, "get_stats_by_mod", lambda *_a: None)
    classify_beatmap.test_model_on_beatmap_id(2, clf, calc)
    assert "Invalid .osu file." in capsys.readouterr().out

    # 3. classify raises UnclassifiableBeatmap
    monkeypatch.setattr(classify_beatmap, "get_stats_by_mod", lambda *_a: {"NM": {}})
    monkeypatch.setattr(
        classify_beatmap,
        "classify",
        lambda *_a: (_ for _ in ()).throw(UnclassifiableBeatmap("too few objects")),
    )
    classify_beatmap.test_model_on_beatmap_id(3, clf, calc)
    assert "too few objects" in capsys.readouterr().out

    # 4. Happy path prints predictions
    monkeypatch.setattr(
        classify_beatmap,
        "classify",
        lambda *_a: {
            "label": "NM1",
            "probabilities": {"NM1": 0.7, "NM2": 0.3},
            "slot_probabilities": {"NM1": 0.8, "NM2": 0.2},
        },
    )
    classify_beatmap.test_model_on_beatmap_id(4, clf, calc)
    out = capsys.readouterr().out
    assert "FINAL PREDICTION: NM1" in out
    assert "0.7000" in out


def test_main_repl_loop(monkeypatch, capsys):
    fake_clf = SimpleNamespace(
        models=[1, 2],
        mlp_models=[1, 2],
        feature_names=["f1", "f2"],
        mlp_weight=0.5,
        classes=["NM1", "NM2"],
    )
    monkeypatch.setattr(classify_beatmap, "load_classifier", lambda: fake_clf)
    monkeypatch.setattr(classify_beatmap, "VersionAwareOsuCalculator", lambda: MagicMock())

    tested_ids = []
    monkeypatch.setattr(
        classify_beatmap,
        "test_model_on_beatmap_id",
        lambda bid, _clf, _calc: tested_ids.append(bid),
    )

    inputs = iter(["not_a_number", "12345", "exit"])
    monkeypatch.setattr("builtins.input", lambda _prompt="": next(inputs))

    classify_beatmap.main()
    assert tested_ids == [12345]
    out = capsys.readouterr().out
    assert "Beatmap ID must be an integer." in out
