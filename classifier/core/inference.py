"""
Run the trained single-pass XGBoost + SmallMLP classifier (classifier/core/model.py)
on one beatmap.

catalog/ingest/incremental_builder.py uses it (for all NM variants in the
recommender database), and so does classifier/classify_beatmap.py (one map at a
time). Both training and prediction build features via
classifier/core/features.py:extract_features(), and inference runs on CPU with
only numpy and xgboost (no PyTorch required).
"""

from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from classifier.core import features, model as clf_model

MODEL_DIR = Path(__file__).resolve().parents[1] / "models/classifier"

# The mods of the beatmap_variants rows that classify() needs.
STAT_MODS = features.STAT_MODS


class UnclassifiableBeatmap(Exception):
    """The map is not osu!standard or has too few usable hit objects / no timing point."""


@dataclass
class Classifier:
    """Loaded XGBoost + optional pure-NumPy SmallMLP fold ensemble bundle."""

    models: list
    classes: list
    feature_names: list
    mlp_models: list = field(default_factory=list)
    mlp_weight: float = clf_model.DEFAULT_MLP_WEIGHT


def load_classifier(model_dir=MODEL_DIR):
    """Load saved XGBoost + SmallMLP fold models into a CPU `Classifier` bundle."""
    models, mlp_models, config = clf_model.load(model_dir)
    return Classifier(
        models=models,
        classes=config["classes"],
        feature_names=config["feature_names"],
        mlp_models=mlp_models,
        mlp_weight=float(config.get("mlp_weight", clf_model.DEFAULT_MLP_WEIGHT if mlp_models else 0.0)),
    )


def model_inputs_from_bytes(raw, stats_by_mod):
    """Extract the single-pass feature vector directly from raw `.osu` bytes."""
    row = features.extract_features_from_bytes(raw, stats_by_mod)
    if row is None:
        raise UnclassifiableBeatmap("Not an osu!standard map with at least 4 objects and a timing point")
    return row


def model_inputs(file_path, stats_by_mod):
    """Extract the single-pass feature vector for one `.osu` file."""
    return model_inputs_from_bytes(Path(file_path).read_bytes(), stats_by_mod)


def classify_batch(classifier, feature_rows):
    """Classify a batch of feature vectors into `{label, probabilities, slot_probabilities}` dicts."""
    arr = np.asarray(feature_rows, dtype=np.float32)
    if arr.size == 0:
        return []
    X = np.atleast_2d(arr)

    slot_probs = clf_model.predict(
        classifier.models,
        X,
        mlp_models=classifier.mlp_models,
        mlp_weight=classifier.mlp_weight,
    )
    totals = slot_probs.sum(axis=1, keepdims=True)
    # Fall back to a uniform distribution when totals == 0 so normalization never emits NaN.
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


def classify_bytes(classifier, raw, stats_by_mod):
    """Extract features from raw `.osu` bytes and classify a single beatmap."""
    row = model_inputs_from_bytes(raw, stats_by_mod)
    return classify_batch(classifier, row[None, :])[0]


def classify(classifier, file_path, stats_by_mod):
    """Extract features from `file_path` and classify a single beatmap."""
    row = model_inputs(file_path, stats_by_mod)
    return classify_batch(classifier, row[None, :])[0]
