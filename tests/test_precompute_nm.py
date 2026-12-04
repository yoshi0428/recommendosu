"""
Fast end-to-end tests for beatmap_recommender/recommender_db_setup/precompute_nm1-5.py.

Verifies bulk stats loading, parallel .osu feature extraction, batched CPU
prediction, status/clear handling for missing & unclassifiable maps, and
exact parity with single-map inference.classify().
"""

import hashlib
import importlib.util
from pathlib import Path
import sqlite3

import numpy as np
import pytest

from beatmap_classifier.classifier import features, inference

PRECOMPUTE_PATH = Path(__file__).resolve().parents[1] / "beatmap_recommender/recommender_db_setup/precompute_nm1-5.py"
_spec = importlib.util.spec_from_file_location("precompute_nm1_5", PRECOMPUTE_PATH)
precompute_mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(precompute_mod)

CLASSES = ["NM1", "NM2", "NM3", "NM4", "NM5"]


class _DeterministicStub:
    """Returns distinct probabilities per row based on feature values."""

    def predict_proba(self, X):
        X = np.asarray(X, dtype=np.float32)
        base = np.linspace(0.1, 0.5, 5, dtype=np.float32)[None, :]
        bump = (np.abs(X[:, :5]) % 0.4).astype(np.float32)
        return np.clip(base + bump, 0.01, 0.99)


def _write_osu(path, objects):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        "osu file format v14\n\n[General]\nMode: 0\n\n"
        "[Metadata]\nBeatmapID:1\nBeatmapSetID:2\n\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:8\nApproachRate:9\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n\n"
        "[HitObjects]\n" + "\n".join(objects) + "\n"
    )
    return hashlib.md5(path.read_bytes()).hexdigest()


def _create_db(db_path, beatmaps):
    conn = sqlite3.connect(db_path)
    conn.executescript(
        """
        CREATE TABLE beatmaps (beatmap_id TEXT PRIMARY KEY, md5 TEXT);
        CREATE TABLE beatmap_variants (
            variant_id INTEGER PRIMARY KEY AUTOINCREMENT,
            beatmap_id TEXT, mods TEXT,
            ar REAL, od REAL, circle_size REAL, star_rating REAL, bpm REAL,
            max_combo INTEGER, length_seconds REAL, object_count INTEGER,
            pp REAL, pp_aim REAL, pp_speed REAL, pp_acc REAL
        );
        CREATE TABLE variant_predictions (
            variant_id INTEGER PRIMARY KEY,
            nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL
        );
        CREATE TABLE classifier_prediction_status (
            variant_id INTEGER PRIMARY KEY,
            status TEXT,
            error TEXT
        );
        """
    )
    for idx, (bid, md5) in enumerate(beatmaps, start=1):
        conn.execute("INSERT INTO beatmaps (beatmap_id, md5) VALUES (?, ?)", (bid, md5))
        for m_i, mod in enumerate(inference.STAT_MODS):
            conn.execute(
                """
                INSERT INTO beatmap_variants
                    (beatmap_id, mods, ar, od, circle_size, star_rating, bpm,
                     max_combo, length_seconds, object_count, pp, pp_aim, pp_speed, pp_acc)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (bid, mod, 9.0 + 0.1 * idx, 8.0, 4.0, 5.0 + m_i, 120.0, 100, 60.0, 20, 200.0, 100.0, 50.0, 50.0),
            )
    conn.commit()
    conn.close()


def test_precompute_batched_handles_success_skipped_failed_and_matches_single(tmp_path):
    data_root = tmp_path / "data"
    circles = [f"{100 + 30 * (i % 4)},{100 + 20 * (i % 3)},{1000 + 250 * i},{5 if i == 0 else 1},0,0:0:0:0:" for i in range(15)]

    p1 = data_root / "Ranked/2024/map1.osu"
    p2 = data_root / "Ranked/2024/map2.osu"
    p_tiny = data_root / "Ranked/2024/tiny.osu"
    md5_1 = _write_osu(p1, circles)
    md5_2 = _write_osu(p2, circles + ["300,200,6500,2,0,L|400:200,1,100,0|0,0:0|0:0,0:0:0:0:"])
    md5_tiny = _write_osu(p_tiny, circles[:2])  # < 4 objects -> skipped

    db_path = tmp_path / "recommender.db"
    _create_db(db_path, [("1", md5_1), ("2", md5_2), ("3", md5_tiny), ("4", "deadbeef_missing")])

    # Pre-seed an old prediction on map 3 and map 4 to confirm it gets cleared on skipped/failed.
    with sqlite3.connect(db_path) as conn:
        nm_vids = dict(conn.execute("SELECT beatmap_id, variant_id FROM beatmap_variants WHERE mods='NM'").fetchall())
        conn.execute("INSERT INTO variant_predictions VALUES (?, 0.5, 0.1, 0.1, 0.1, 0.2)", (nm_vids["3"],))
        conn.execute("INSERT INTO variant_predictions VALUES (?, 0.5, 0.1, 0.1, 0.1, 0.2)", (nm_vids["4"],))
        conn.commit()

    clf = inference.Classifier(
        models=[_DeterministicStub()],
        mlp_models=[],
        mlp_weight=0.0,
        classes=CLASSES,
        feature_names=list(features.FEATURE_NAMES),
    )

    counts = precompute_mod.precompute(
        db_path=db_path, data_root=data_root, mode="all", batch_size=2, workers=2, classifier=clf
    )
    assert counts == {"successful": 2, "skipped": 1, "failed": 1, "total": 4}

    with sqlite3.connect(db_path) as conn:
        conn.row_factory = sqlite3.Row
        statuses = {r["variant_id"]: r["status"] for r in conn.execute("SELECT variant_id, status FROM classifier_prediction_status")}
        preds = {r["variant_id"]: [r["nm1"], r["nm2"], r["nm3"], r["nm4"], r["nm5"]]
                 for r in conn.execute("SELECT * FROM variant_predictions")}
        stats_all = precompute_mod.load_all_stats_by_mod(conn, ["1", "2"])

    assert statuses[nm_vids["1"]] == "success"
    assert statuses[nm_vids["2"]] == "success"
    assert statuses[nm_vids["3"]] == "skipped"
    assert statuses[nm_vids["4"]] == "failed"
    assert preds[nm_vids["3"]] == [None] * 5
    assert preds[nm_vids["4"]] == [None] * 5

    # Exact parity with single-map inference.classify()
    for bid, path in (("1", p1), ("2", p2)):
        expected = list(inference.classify(clf, path, stats_all[bid])["probabilities"].values())
        assert preds[nm_vids[bid]] == pytest.approx(expected, rel=1e-6)

    # Pending mode should now find 0 variants to process.
    pending_counts = precompute_mod.precompute(
        db_path=db_path, data_root=data_root, mode="pending", batch_size=2, workers=1, classifier=clf
    )
    assert pending_counts["total"] == 0
