"""
Run the trained single-pass XGBoost + SmallMLP classifier (classifier/model.py)
on one beatmap.

beatmap_recommender/recommender_db_setup/precompute_nm1-5.py uses it (for all
NM variants in the recommender database), and so does
beatmap_classifier/classify_beatmap.py (one map at a time). Both training and
prediction build features via classifier/features.py:extract_features(), and
inference runs on CPU with only numpy and xgboost (no PyTorch required).
"""

from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from beatmap_classifier.classifier import features, model as clf_model

MODEL_DIR = Path(__file__).resolve().parents[1] / "models/classifier"

# The mods of the beatmap_variants rows that classify() needs.
STAT_MODS = features.STAT_MODS


class UnclassifiableBeatmap(Exception):
    """The map is not osu!standard or has too few usable hit objects / no timing point."""


@dataclass
class Classifier:
    models: list  # One multi-output XGBoost model per training fold.
    classes: list  # ["NM1", ..., "NM5"] in output order
    feature_names: list  # features.FEATURE_NAMES
    mlp_models: list = field(default_factory=list)  # Optional pure-NumPy SmallMLP per fold
    mlp_weight: float = clf_model.DEFAULT_MLP_WEIGHT


def load_classifier(model_dir=MODEL_DIR):
    """Load the fold models saved by train_classifier.py."""
    models, mlp_models, config = clf_model.load(model_dir)
    return Classifier(
        models=models,
        classes=config["classes"],
        feature_names=config["feature_names"],
        mlp_models=mlp_models,
        mlp_weight=float(config.get("mlp_weight", clf_model.DEFAULT_MLP_WEIGHT if mlp_models else 0.0)),
    )


def model_inputs(file_path, stats_by_mod):
    """Return the single-pass feature vector [F] for one map, matching train_classifier.py."""
    row = features.extract_features(file_path, stats_by_mod)
    if row is None:
        raise UnclassifiableBeatmap("Not an osu!standard map with at least 4 objects and a timing point")
    return row


def classify_batch(classifier, feature_rows):
    """
    Classify a batch of feature vectors [N, F] in one model call.

    Return a list of dicts in the same format as classify():
    {"label": ..., "probabilities": {...}, "slot_probabilities": {...}}.
    """
    X = np.asarray(feature_rows, dtype=np.float32)
    if X.ndim == 1:
        X = X[None, :]
    if len(X) == 0:
        return []

    slot_probs = clf_model.predict(
        classifier.models,
        X,
        mlp_models=classifier.mlp_models,
        mlp_weight=classifier.mlp_weight,
    )
    totals = slot_probs.sum(axis=1, keepdims=True)
    uniform = np.full_like(slot_probs, 1.0 / slot_probs.shape[1])
    probs = np.divide(slot_probs, totals, out=uniform, where=totals > 0)

    classes = classifier.classes
    top_indices = np.argmax(slot_probs, axis=1)
    return [
        {
            "label": classes[int(top_idx)],
            "probabilities": {label: float(p) for label, p in zip(classes, row_p)},
            "slot_probabilities": {label: float(p) for label, p in zip(classes, row_sp)},
        }
        for top_idx, row_p, row_sp in zip(top_indices, probs, slot_probs)
    ]


def classify(classifier, file_path, stats_by_mod):
    """
    Classify one beatmap.

    file_path: its .osu file.
    stats_by_mod: {"NM": {stat: value}, "HD": ..., "HR": ..., "DT": ...},
        e.g. its beatmap_variants rows for STAT_MODS.

    Return {"label": "NM3", "probabilities": {"NM1": ..., ...},
    "slot_probabilities": {"NM1": ..., ...}}. Each slot gets an independent
    probability (slot_probabilities, because a map can fit several slots).
    probabilities are scaled to sum to 1, as the recommender expects.
    """
    row = model_inputs(file_path, stats_by_mod)
    return classify_batch(classifier, row[None, :])[0]
