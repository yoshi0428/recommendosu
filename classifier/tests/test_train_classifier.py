import sqlite3
import sys
from types import SimpleNamespace

import numpy as np
import pytest

from classifier import train_classifier as tc
from classifier.core import features
from classifier.db_setup.db_table_creation import create_tables


def _populate_min_db(db_path, rows):
    """Create a minimal classifier SQLite DB with beatmaps, beatmap_variants, and tournament_predictions.

    rows: list of (beatmap_id, slot_labels)
    """
    conn = sqlite3.connect(db_path)
    create_tables(conn)
    vid = 1
    for bid, slots in rows:
        conn.execute(
            "INSERT INTO beatmaps (beatmap_id, hp_drain, circle_size, od, ar, "
            "slider_multiplier, slider_tick, bpm, min_bpm, max_bpm, length_seconds, object_count) "
            "VALUES (?, 5.0, 4.0, 8.0, 9.0, 1.4, 1.0, 180.0, 180.0, 180.0, 60.0, 100)",
            (str(bid),),
        )
        for mod in ("NM", "HD", "HR", "DT", "EZ"):  # EZ should be ignored by variant_stats
            conn.execute(
                "INSERT INTO beatmap_variants (variant_id, beatmap_id, mods, hp_drain, circle_size, od, ar, "
                "star_rating, max_combo, bpm, min_bpm, max_bpm, length_seconds, object_count, "
                "pp, pp_aim, pp_speed, pp_acc, pp_flashlight) "
                "VALUES (?, ?, ?, 5.0, 4.0, 8.0, 9.0, 5.5, 100, 180.0, 180.0, 180.0, 60.0, 100, 250.0, 120.0, 100.0, 30.0, 0.0)",
                (vid, str(bid), mod),
            )
            if mod == "NM":
                cols = {c: 0 for c in tc.CLASSES}
                other = 0
                for s in slots:
                    if s in cols:
                        cols[s] = 1
                    else:
                        other = 1
                conn.execute(
                    "INSERT INTO tournament_predictions (variant_id, nm1, nm2, nm3, nm4, nm5, hd1) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    (vid, cols["nm1"], cols["nm2"], cols["nm3"], cols["nm4"], cols["nm5"], other),
                )
            vid += 1
    conn.commit()
    conn.close()


def test_bce_clips_extremes():
    y_true = np.array([[1.0, 0.0], [0.0, 1.0]], dtype=np.float32)
    y_perfect = np.array([[1.0, 0.0], [0.0, 1.0]], dtype=np.float32)
    val = tc._bce(y_true, y_perfect)
    assert np.isfinite(val)
    assert val < 1e-5


def test_variant_stats_and_index_osu_paths(tmp_path, write_osu):
    db = tmp_path / "c.db"
    _populate_min_db(db, [("101", ["nm1"]), ("102", ["nm2"])])

    stats = tc.variant_stats(db, ["101"])
    assert list(stats.keys()) == ["101"]
    assert set(stats["101"].keys()) == set(features.STAT_MODS)

    osu_dir = tmp_path / "primary"
    extra_dir = tmp_path / "extra"
    p1 = write_osu(osu_dir / "NM1" / "101.osu", beatmapset_id=1)
    write_osu(extra_dir / "NM1" / "101.osu", beatmapset_id=99)  # shadowed by primary
    p2 = write_osu(extra_dir / "NM2" / "102.osu", beatmapset_id=2)

    indexed = tc._index_osu_paths(osu_dir, extra_dir)
    assert indexed["101"] == str(p1)
    assert indexed["102"] == str(p2)
    assert tc._index_osu_paths(osu_dir, tmp_path / "missing") == {"101": str(p1)}


def test_extract_worker_and_load_dataset_with_extra_db(tmp_path, write_osu):
    primary_db = tmp_path / "primary.db"
    extra_db = tmp_path / "extra.db"
    primary_dir = tmp_path / "primary_osu"
    extra_dir = tmp_path / "extra_osu"

    # Primary has: 101 (nm1+nm2), 102 (no nm slot -> skipped), 103 (missing .osu -> skipped), 104 (taiko -> unparseable)
    _populate_min_db(
        primary_db,
        [
            ("101", ["nm1", "nm2"]),
            ("102", ["hd1"]),
            ("103", ["nm3"]),
            ("104", ["nm4"]),
        ],
    )
    # Extra has: 101 (duplicate of primary -> skipped), 201 (nm5 -> kept), 202 (hd1 -> ignored silently)
    _populate_min_db(extra_db, [("101", ["nm1"]), ("201", ["nm5"]), ("202", ["hd1"])])

    write_osu(primary_dir / "NM1" / "101.osu", beatmapset_id=10)
    write_osu(primary_dir / "NM4" / "104.osu", mode=1, beatmapset_id=40)
    write_osu(extra_dir / "NM5" / "201.osu", beatmapset_id=20)

    # Direct check of _extract_worker on non-standard map
    assert tc._extract_worker(("104", str(primary_dir / "NM4" / "104.osu"))) == ("104", None, None)

    X, Y, groups, ids = tc.load_dataset(
        primary_db, primary_dir, workers=1, extra_db=extra_db, extra_osu_dir=extra_dir
    )
    assert ids == ["101", "201"]
    assert X.shape == (2, len(features.FEATURE_NAMES))
    assert Y.shape == (2, 5)
    assert list(Y[0]) == [1.0, 1.0, 0.0, 0.0, 0.0]
    assert list(Y[1]) == [0.0, 0.0, 0.0, 0.0, 1.0]
    assert list(groups) == ["10", "20"]


def test_load_dataset_empty(tmp_path):
    empty_db = tmp_path / "empty.db"
    _populate_min_db(empty_db, [])
    osu_dir = tmp_path / "osu"
    osu_dir.mkdir()
    X, Y, groups, ids = tc.load_dataset(empty_db, osu_dir, workers=1, extra_db=empty_db)
    assert X.shape == (0, len(features.FEATURE_NAMES))
    assert Y.shape == (0, 5)
    assert ids == []


@pytest.mark.parametrize("mlp_weight", [0.5, 0.0])
def test_main_end_to_end_with_mocked_models(tmp_path, write_osu, monkeypatch, mlp_weight):
    db_path = tmp_path / "train.db"
    osu_dir = tmp_path / "osu"
    out_dir = tmp_path / "out"

    # Create 10 maps across 10 beatmapsets (2 per class) so 5-fold GroupKFold has all classes in Y
    rows = []
    for i in range(10):
        bid = str(1000 + i)
        slot = tc.CLASSES[i % len(tc.CLASSES)]
        rows.append((bid, [slot]))
        write_osu(osu_dir / slot.upper() / f"{bid}.osu", beatmapset_id=500 + i, seed=i)
    _populate_min_db(db_path, rows)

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
            "--db", str(db_path),
            "--osu-dir", str(osu_dir),
            "--no-extra-db",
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
