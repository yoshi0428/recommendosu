"""Tests for folder-based slot scanning (`training_data.py`) and single-pass `train_classifier.py`."""

import sys
from types import SimpleNamespace

import numpy as np
import pytest

from classifier import train_classifier as tc
from classifier.core import features
from classifier.core.training_data import (
    extract_variant_stats_from_paths,
    scan_slot_directory,
    scan_slot_labels,
)


@pytest.fixture
def fake_rosu(monkeypatch):
    calls = []

    def _calc(raw_bytes, mod_variants=tc.CLASSIFIER_MOD_VARIANTS, *, lazer=True):
        calls.append((len(raw_bytes), tuple(mod_variants.keys()), lazer))
        variant_results = {
            name: (
                list(mods),
                SimpleNamespace(
                    stars=5.5 + 0.2 * len(mods),
                    max_combo=100,
                    pp=250.0,
                    pp_aim=120.0,
                    pp_speed=100.0,
                    pp_acc=30.0,
                    pp_flashlight=0.0,
                ),
            )
            for name, mods in mod_variants.items()
        }
        return {"ok": True, "variant_results": variant_results}

    monkeypatch.setattr(tc, "calculate_variants_rosu", _calc)
    return calls


def test_bce_clips_extremes():
    y_true = np.array([[1.0, 0.0], [0.0, 1.0]], dtype=np.float32)
    val = tc._bce(y_true, y_true)
    assert np.isfinite(val)
    assert val < 1e-5


def test_scan_slot_directory_multicategory_and_unknown_folders(tmp_path, write_osu):
    root = tmp_path / "slots"
    write_osu(root / "NM1" / "100.osu", beatmapset_id=1)
    write_osu(root / "NM3" / "100.osu", beatmapset_id=1)
    write_osu(root / "DT2_and_DT3" / "200.osu", beatmapset_id=2)
    write_osu(root / "HD2" / "300.osu", beatmapset_id=3)
    write_osu(root / "NM1" / "300.osu", beatmapset_id=3)
    write_osu(root / "UNKNOWN_SLOT" / "400.osu", beatmapset_id=4)

    labels_keep, paths_keep = scan_slot_directory(root, keep_multicategory=True)
    assert labels_keep == {
        "100": ("nm1", "nm3"),
        "200": ("dt2_and_dt3",),
        "300": ("nm1", "hd2"),
    }
    assert set(paths_keep.keys()) == {"100", "200", "300"}

    # Dropping multicategory filters out maps appearing in >=2 slots across all TOURNAMENT_MODS
    assert scan_slot_labels(root, keep_multicategory=False) == {"200": ("dt2_and_dt3",)}
    assert scan_slot_labels(tmp_path / "does_not_exist") == {}


def test_extract_worker_and_load_dataset_with_extra_dir(tmp_path, write_osu, fake_rosu):
    primary_dir = tmp_path / "expanded"
    extra_dir = tmp_path / "curated"

    # Primary: 101 (nm1+nm2 -> kept multi-label), 102 (hd1 -> skipped), 104 (taiko -> unparseable)
    write_osu(primary_dir / "NM1" / "101.osu", beatmapset_id=10)
    write_osu(primary_dir / "NM2" / "101.osu", beatmapset_id=10)
    write_osu(primary_dir / "HD1" / "102.osu", beatmapset_id=12)
    write_osu(primary_dir / "NM4" / "104.osu", mode=1, beatmapset_id=40)

    # Extra: 101 (duplicate of primary -> skipped), 201 (nm5 -> kept),
    # 202 (nm1+hd2 -> dropped by keep_extra_multicategory=False), 203 (hd1 -> ignored)
    write_osu(extra_dir / "NM1" / "101.osu", beatmapset_id=99)
    write_osu(extra_dir / "NM5" / "201.osu", beatmapset_id=20)
    write_osu(extra_dir / "NM1" / "202.osu", beatmapset_id=22)
    write_osu(extra_dir / "HD2" / "202.osu", beatmapset_id=22)
    write_osu(extra_dir / "HD1" / "203.osu", beatmapset_id=23)

    assert tc._extract_worker(("104", str(primary_dir / "NM4" / "104.osu"))) == ("104", None, None)

    X, Y, groups, ids = tc.load_dataset(primary_dir, workers=1, extra_osu_dir=extra_dir)
    assert ids == ["101", "201"]
    assert X.shape == (2, len(features.FEATURE_NAMES))
    assert Y.shape == (2, 5)
    assert list(Y[0]) == [1.0, 1.0, 0.0, 0.0, 0.0]
    assert list(Y[1]) == [0.0, 0.0, 0.0, 0.0, 1.0]
    assert list(groups) == ["10", "20"]
    # 101 computed once (not twice across NM1/NM2), 201 computed once, 104 rejected before rosu
    assert len(fake_rosu) == 2


def test_extract_worker_handles_ar_fallback_and_rosu_failure(tmp_path, monkeypatch):
    osu = tmp_path / "777.osu"
    osu.write_text(
        "osu file format v14\n[General]\nMode: 0\n[Metadata]\nBeatmapSetID: 77\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:7.5\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n[HitObjects]\n"
        + "\n".join(f"{100 + 20 * i},100,{250 * i},1,0" for i in range(6))
        + "\n"
    )

    monkeypatch.setattr(tc, "calculate_variants_rosu", lambda *_a, **_kw: {"ok": False, "reason": "suspicious"})
    assert tc._extract_worker(("777", str(osu))) == ("777", None, None)

    monkeypatch.setattr(
        tc, "calculate_variants_rosu", lambda *_a, **_kw: (_ for _ in ()).throw(RuntimeError("boom"))
    )
    assert tc._extract_worker(("777", str(osu))) == ("777", None, None)


def test_load_dataset_empty(tmp_path):
    osu_dir = tmp_path / "osu"
    osu_dir.mkdir()
    X, Y, groups, ids = tc.load_dataset(osu_dir, workers=1, extra_osu_dir=osu_dir)
    assert X.shape == (0, len(features.FEATURE_NAMES))
    assert Y.shape == (0, 5)
    assert ids == []


@pytest.mark.parametrize("mlp_weight", [0.5, 0.0])
def test_main_end_to_end_with_mocked_models(tmp_path, write_osu, monkeypatch, fake_rosu, mlp_weight):
    osu_dir = tmp_path / "osu"
    out_dir = tmp_path / "out"

    for i in range(10):
        bid = str(1000 + i)
        slot = tc.CLASSES[i % len(tc.CLASSES)]
        write_osu(osu_dir / slot.upper() / f"{bid}.osu", beatmapset_id=500 + i, seed=i)

    class FakeXGB:
        best_iteration = 4

    class FakeMLP:
        def predict_proba(self, x):
            rng = np.random.default_rng(0)
            return rng.uniform(0.1, 0.9, size=(len(x), len(tc.CLASSES))).astype(np.float32)

    monkeypatch.setattr(tc.clf_model, "resolve_device", lambda dev=None: "cpu")
    monkeypatch.setattr(tc.clf_model, "train_fold", lambda *a, **kw: FakeXGB())
    monkeypatch.setattr(
        tc.clf_model,
        "predict",
        lambda models, x: np.full((len(x), len(tc.CLASSES)), 0.25, dtype=np.float32),
    )
    monkeypatch.setattr(tc.clf_model, "train_mlp_fold", lambda *a, **kw: FakeMLP())

    saved_calls = []

    def fake_save(out, xgb_models, classes, feature_names, mlp_models=None, mlp_weight=0.5, info=None):
        out.mkdir(parents=True, exist_ok=True)
        saved_calls.append((len(xgb_models), len(mlp_models or []), mlp_weight, info))

    monkeypatch.setattr(tc.clf_model, "save", fake_save)

    monkeypatch.setattr(
        sys,
        "argv",
        [
            "train_classifier.py",
            "--osu-dir", str(osu_dir),
            "--no-extra-osu-dir",
            "--out", str(out_dir),
            "--device", "cpu",
            "--mlp-weight", str(mlp_weight),
            "--workers", "1",
        ],
    )

    tc.main()

    assert len(saved_calls) == 1
    n_xgb, n_mlp, w, info = saved_calls[0]
    assert n_xgb == tc.FOLDS
    assert n_mlp == (tc.FOLDS if mlp_weight > 0 else 0)
    assert w == mlp_weight
    assert info["maps"] == 10
    assert (out_dir / "oof_predictions.npz").exists()


def test_extract_variant_stats_from_paths(tmp_path, write_osu):
    assert extract_variant_stats_from_paths({}, mods=("NM",), workers=1) == ([], [])

    good = tmp_path / "101.osu"
    write_osu(good, beatmapset_id=10)
    bad = tmp_path / "102.osu"
    bad.write_text("not an osu file")

    bm_rows, var_rows = extract_variant_stats_from_paths(
        {"101": good, "102": bad}, mods=("NM", "DT"), workers=1
    )
    assert len(bm_rows) == 1
    assert bm_rows[0]["beatmap_id"] == "101"
    assert [r["mods"] for r in var_rows] == ["NM", "DT"]
    assert all(r["star_rating"] > 0 for r in var_rows)
