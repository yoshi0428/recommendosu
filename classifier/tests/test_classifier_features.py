"""Training/prediction consistency for the single-pass XGBoost + SmallMLP classifier.

Verifies that `train_classifier._extract_worker` (direct `.osu` + `rosu-pp-py`)
and `incremental_builder._load_variant_stats_for_beatmaps` + `inference.model_inputs`
produce identical feature vectors on real NM1-NM5 beatmaps. Marked slow; run with `pytest -m slow`.
"""

import hashlib
import json
import sqlite3
from pathlib import Path

import numpy as np
import pytest

pytest.importorskip("xgboost")

from catalog.ingest.incremental_builder import _load_variant_stats_for_beatmaps  # noqa: E402
from classifier import train_classifier  # noqa: E402
from classifier.core import features, inference  # noqa: E402

PROJECT_ROOT = Path(__file__).resolve().parents[2]
CLASSIFIER_DATA = PROJECT_ROOT / "classifier" / "data"
RECOMMENDER_DB = PROJECT_ROOT / "catalog" / "dummy.db"
DATA = PROJECT_ROOT / "catalog" / "data"

pytestmark = [
    pytest.mark.slow,
    pytest.mark.skipif(
        not (CLASSIFIER_DATA.exists() and RECOMMENDER_DB.exists()),
        reason="classifier/data or catalog/dummy.db not found",
    ),
]

BEATMAPS = {
    "NM1": ("1001573", "64ac315bc3b8764cf0408acb8b10b2a3",
            "Ranked/2016/Cocoa, Chino, Rize, Chiya, Syaro, Maya, Megu - Honjitsu wa Makoto ni Rarirurein (Momochikun) [Extrarirurein].osu"),
    "NM2": ("1008079", "26afc4f44088aa14a5f1c6e502140a1e",
            "Ranked/2016/Kalmah - Swamphell (Mazzerin) [Possession].osu"),
    "NM3": ("1049018", "84850d4ae1540266da89324e0c1abd37",
            "Ranked/2016/Meramipop - Sanae-san (EvilElvis) [Behind you!].osu"),
    "NM4": ("1137171", "f1c0e50d0e5fea0b8f8ce1c7fc26b85d",
            "Loved/2018/SYUNN - Megalara Garuda (Callionet) [fanzhen0019].osu"),
    "NM5": ("1245365", "cca7413a6a826541c28c2a13e271d947",
            "Ranked/2017/xi - Glorious Crown (Monstrata) [NiNo's Extra].osu"),
}


@pytest.fixture(scope="module")
def training_files():
    return {p.stem: p for p in CLASSIFIER_DATA.rglob("*.osu")}


@pytest.fixture(scope="module", params=list(BEATMAPS), ids=list(BEATMAPS))
def pair(request, training_files):
    label = request.param
    beatmap_id, md5, relative_path = BEATMAPS[label]
    path = DATA / relative_path
    if not path.exists():
        pytest.skip(f"{relative_path} not found")
    assert hashlib.md5(path.read_bytes()).hexdigest() == md5, f"{relative_path} changed on disk"
    training_file = training_files.get(beatmap_id)
    if training_file is None:
        pytest.skip(f"{beatmap_id}.osu not in classifier/data")

    _, _, train_vec = train_classifier._extract_worker((beatmap_id, str(training_file)))
    with sqlite3.connect(f"{RECOMMENDER_DB.as_uri()}?mode=ro", uri=True) as conn:
        stats_by_mod = _load_variant_stats_for_beatmaps(conn, [beatmap_id]).get(beatmap_id, {})

    return {
        "label": label,
        "mods": set(stats_by_mod),
        "train_features": train_vec,
        "pred_features": inference.model_inputs(str(path), stats_by_mod),
    }


def describe(names, train, pred, mismatched):
    return "\n".join(
        f"  {names[j]:30s} training={train[j]:.6g}  prediction={pred[j]:.6g}" for j in mismatched
    )


def test_saved_model_config_matches_current_features():
    config_path = inference.MODEL_DIR / "config.json"
    if not config_path.exists():
        pytest.skip("no trained model in models/classifier")
    config = json.loads(config_path.read_text())
    assert config["feature_names"] == list(features.FEATURE_NAMES)


def test_recommender_has_every_mod(pair):
    assert pair["mods"] == set(inference.STAT_MODS)


def test_features_match(pair):
    train, pred = pair["train_features"], pair["pred_features"]
    mismatched = np.flatnonzero(~np.isclose(train, pred, rtol=1e-4, atol=1e-6))
    assert not mismatched.size, "\n" + describe(features.FEATURE_NAMES, train, pred, mismatched)
