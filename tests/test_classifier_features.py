"""
Training/prediction consistency for the single-pass XGBoost classifier.

beatmap_classifier/train_classifier.py trains the model from a classifier
database (beatmap_variants rows) and the .osu files in beatmap_classifier/data.
Later, beatmap_recommender/recommender_db_setup/precompute_nm1-5.py builds the
same inputs with beatmap_classifier/classifier/inference.py from the recommender
database and its own copies of the .osu files.

This test verifies that both sides produce identical feature vectors on real
beatmaps from NM1-NM5, catching any training/serving skew between the two
databases or file sets. Marked slow; run with `pytest -m slow`.
"""

import hashlib
import json
import sqlite3
from pathlib import Path

import numpy as np
import pytest

pytest.importorskip("xgboost")

from beatmap_classifier import train_classifier  # noqa: E402
from beatmap_classifier.classifier import features, inference  # noqa: E402

PROJECT_ROOT = Path(__file__).resolve().parents[1]
CLASSIFIER_DB = PROJECT_ROOT / "beatmap_classifier" / "expanded_collection.db"
CLASSIFIER_DATA = PROJECT_ROOT / "beatmap_classifier" / "data"
RECOMMENDER_DB = PROJECT_ROOT / "beatmap_recommender" / "dummy.db"
DATA = PROJECT_ROOT / "beatmap_recommender" / "data"

pytestmark = [
    pytest.mark.slow,
    pytest.mark.skipif(
        not (CLASSIFIER_DB.exists() and RECOMMENDER_DB.exists()),
        reason="beatmap_classifier/expanded_collection.db or beatmap_recommender/dummy.db not found",
    ),
]

# One tournament map for each category, with the .osu file of the recommender and its MD5.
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
def training():
    """The data that train_classifier.py reads for BEATMAPS."""
    return {
        "stats": train_classifier.variant_stats(CLASSIFIER_DB, [b for b, _, _ in BEATMAPS.values()]),
        "files": {p.stem: p for p in CLASSIFIER_DATA.rglob("*.osu")},
    }


@pytest.fixture(scope="module", params=list(BEATMAPS), ids=list(BEATMAPS))
def pair(request, training):
    """Return, for one beatmap, the feature vectors built on the training side and inference side."""
    label = request.param
    beatmap_id, md5, relative_path = BEATMAPS[label]
    path = DATA / relative_path
    if not path.exists():
        pytest.skip(f"{relative_path} not found")
    assert hashlib.md5(path.read_bytes()).hexdigest() == md5, f"{relative_path} changed on disk"
    training_file = training["files"].get(beatmap_id)
    if training_file is None:
        pytest.skip(f"{beatmap_id}.osu not in beatmap_classifier/data")

    with sqlite3.connect(f"{RECOMMENDER_DB.as_uri()}?mode=ro", uri=True) as conn:
        conn.row_factory = sqlite3.Row
        stats_by_mod = {
            row["mods"]: dict(row)
            for row in conn.execute("SELECT * FROM beatmap_variants WHERE beatmap_id = ?", (beatmap_id,))
            if row["mods"] in inference.STAT_MODS
        }

    return {
        "label": label,
        "mods": set(stats_by_mod),
        "train_features": features.extract_features(training_file, training["stats"].get(beatmap_id, {})),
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
