"""
Fast checks of classifier/core/{features,model,inference}.py with
synthetic .osu files and lightweight models. (classifier/tests/test_classifier_features.py
compares training and inference features against the real databases and is
marked slow.)
"""

import numpy as np
import pytest

pytest.importorskip("xgboost")

from classifier.core import features, inference, model as xgb_model  # noqa: E402

CLASSES = ["NM1", "NM2", "NM3", "NM4", "NM5"]


CIRCLES = [f"{100 + 50 * (i % 4)},{100 + 30 * (i % 3)},{1000 + 250 * i},{5 if i == 0 else 1},0,0:0:0:0:" for i in range(20)]
SLIDER = "300,200,6500,2,0,L|400:200,1,100,0|0,0:0|0:0,0:0:0:0:"


class RecordingModel:
    """A stub replacing XGBClassifier: records feature rows and returns fixed probabilities."""

    def __init__(self, probs):
        self.probs = np.asarray(probs, dtype=np.float32)
        self.inputs = []

    def predict_proba(self, X):
        X = np.asarray(X, dtype=np.float32)
        self.inputs.append(X.copy())
        return np.broadcast_to(self.probs, (len(X), len(self.probs))).copy()


def make_classifier(models, mlp_models=(), mlp_weight=0.0):
    return inference.Classifier(
        models=models,
        mlp_models=list(mlp_models),
        mlp_weight=mlp_weight,
        classes=CLASSES,
        feature_names=list(features.FEATURE_NAMES),
    )


def _train_tiny_fold(seed=0, n=30, split=22, n_estimators=4, max_depth=3, threshold=0.5):
    rng = np.random.default_rng(seed)
    X = rng.normal(size=(n, len(features.FEATURE_NAMES))).astype(np.float32)
    Y = (rng.random((n, len(CLASSES))) > threshold).astype(np.float32)
    m = xgb_model.train_fold(
        X[:split], Y[:split], X[split:], Y[split:],
        device="cpu", random_state=0, n_estimators=n_estimators, max_depth=max_depth, early_stopping_rounds=2,
    )
    return m, X, Y


def stats_by_mod() -> dict[str, dict[str, float | None]]:
    return {
        mod: {name: float(10 * m + i + 1) for i, name in enumerate(features.VARIANT_STATS)}
        for m, mod in enumerate(features.STAT_MODS)
    }


def test_feature_names_match_vector_length(tmp_path, write_osu):
    path = write_osu(tmp_path / "map.osu", CIRCLES + [SLIDER], beatmap_id=1)
    osu_vec = features.extract_osu_features(path)
    var_vec = features.extract_variant_features(stats_by_mod())
    full_vec = features.extract_features(path, stats_by_mod())

    assert osu_vec is not None
    assert full_vec is not None
    assert osu_vec.shape == (len(features.OSU_FEATURES),)
    assert var_vec.shape == (len(features.VARIANT_FEATURES),)
    assert full_vec.shape == (len(features.FEATURE_NAMES),)
    assert full_vec.dtype == np.float32
    assert np.all(np.isfinite(full_vec))


def test_osu_features_capture_slider_and_bpm(tmp_path, write_osu):
    vec = features.extract_osu_features(write_osu(tmp_path / "map.osu", CIRCLES + [SLIDER], beatmap_id=1))
    idx = {name: i for i, name in enumerate(features.OSU_FEATURES)}

    assert vec[idx["bpm_mean"]] == pytest.approx(120.0)
    assert vec[idx["sl_ratio"]] == pytest.approx(1 / 21)
    assert vec[idx["sl_type_L"]] == pytest.approx(1.0)
    assert vec[idx["snap_1_2"]] > 0.8


def test_extract_osu_features_rejects_other_modes_and_tiny_maps(tmp_path, write_osu):
    assert features.extract_osu_features(write_osu(tmp_path / "m1.osu", CIRCLES, mode=1, beatmap_id=1)) is None
    assert features.extract_osu_features(write_osu(tmp_path / "tiny.osu", CIRCLES[:3], beatmap_id=1)) is None


def test_classify_scales_probabilities_to_sum_to_one(tmp_path, write_osu):
    raw_probs = [0.1, 0.2, 0.8, 0.4, 0.1]
    path = write_osu(tmp_path / "map.osu", CIRCLES, beatmap_id=1)
    prediction = inference.classify(make_classifier([RecordingModel(raw_probs)]), path, stats_by_mod())

    arr = np.array(raw_probs, dtype=np.float32)
    assert prediction["label"] == "NM3"
    assert list(prediction["slot_probabilities"].values()) == pytest.approx(arr.tolist(), rel=1e-5)
    assert list(prediction["probabilities"].values()) == pytest.approx((arr / arr.sum()).tolist(), rel=1e-5)


def test_bagged_models_are_averaged(tmp_path, write_osu):
    models = [RecordingModel([0.2] * 5), RecordingModel([0.8] * 5)]
    path = write_osu(tmp_path / "map.osu", CIRCLES, beatmap_id=1)
    prediction = inference.classify(make_classifier(models), path, stats_by_mod())

    assert prediction["slot_probabilities"]["NM1"] == pytest.approx(0.5, rel=1e-5)


def test_blend_combines_xgb_and_mlp_probabilities(tmp_path, write_osu):
    classifier = make_classifier(
        [RecordingModel([0.2, 0.4, 0.6, 0.8, 0.2])],
        mlp_models=[RecordingModel([0.6, 0.2, 0.4, 0.2, 0.8])],
        mlp_weight=0.5,
    )
    prediction = inference.classify(classifier, write_osu(tmp_path / "map.osu", CIRCLES, beatmap_id=1), stats_by_mod())

    assert list(prediction["slot_probabilities"].values()) == pytest.approx([0.4, 0.3, 0.5, 0.5, 0.5], rel=1e-5)


def test_classify_batch_matches_single_classify(tmp_path, write_osu):
    p1 = write_osu(tmp_path / "a" / "map.osu", CIRCLES, beatmap_id=1)
    p2 = write_osu(tmp_path / "b" / "map.osu", CIRCLES + [SLIDER], beatmap_id=1)
    stats = stats_by_mod()
    classifier = make_classifier(
        [RecordingModel([0.1, 0.3, 0.7, 0.2, 0.5])],
        mlp_models=[RecordingModel([0.3, 0.1, 0.5, 0.6, 0.3])],
        mlp_weight=0.5,
    )

    single = [inference.classify(classifier, p1, stats), inference.classify(classifier, p2, stats)]
    rows = np.stack([inference.model_inputs(p1, stats), inference.model_inputs(p2, stats)])
    batched = inference.classify_batch(classifier, rows)

    assert len(batched) == 2
    for s, b in zip(single, batched):
        assert b["label"] == s["label"]
        assert list(b["probabilities"].values()) == pytest.approx(list(s["probabilities"].values()), rel=1e-6)
        assert list(b["slot_probabilities"].values()) == pytest.approx(list(s["slot_probabilities"].values()), rel=1e-6)
    assert inference.classify_batch(classifier, np.zeros((0, len(features.FEATURE_NAMES)), np.float32)) == []


def test_numpy_mlp_save_load_and_blend_round_trip(tmp_path):
    rng = np.random.default_rng(1)
    d = len(features.FEATURE_NAMES)
    mlp = xgb_model.NumpyMLP(
        mean=np.zeros(d, np.float32),
        std=np.ones(d, np.float32),
        w1=rng.normal(scale=0.1, size=(16, d)).astype(np.float32),
        b1=np.zeros(16, np.float32),
        ln1_w=np.ones(16, np.float32),
        ln1_b=np.zeros(16, np.float32),
        w2=rng.normal(scale=0.1, size=(8, 16)).astype(np.float32),
        b2=np.zeros(8, np.float32),
        ln2_w=np.ones(8, np.float32),
        ln2_b=np.zeros(8, np.float32),
        w3=rng.normal(scale=0.1, size=(len(CLASSES), 8)).astype(np.float32),
        b3=np.zeros(len(CLASSES), np.float32),
    )
    m, X, _ = _train_tiny_fold(seed=1, n=30, split=22, n_estimators=4, max_depth=3)

    model_dir = tmp_path / "blend"
    xgb_model.save(model_dir, [m], CLASSES, mlp_models=[mlp], mlp_weight=0.5)
    classifier = inference.load_classifier(model_dir)

    assert len(classifier.models) == 1
    assert len(classifier.mlp_models) == 1
    assert classifier.mlp_weight == pytest.approx(0.5)

    p_before = xgb_model.predict([m], X[:3], mlp_models=[mlp], mlp_weight=0.5)
    p_after = xgb_model.predict(classifier.models, X[:3], mlp_models=classifier.mlp_models, mlp_weight=classifier.mlp_weight)
    np.testing.assert_allclose(p_before, p_after, rtol=1e-6, atol=1e-6)


def test_train_mlp_fold_matches_pytorch_forward():
    torch = pytest.importorskip("torch")
    from torch import nn

    rng = np.random.default_rng(42)
    X = rng.normal(size=(48, 12)).astype(np.float32)
    Y = (rng.random((48, 5)) > 0.5).astype(np.float32)
    mlp = xgb_model.train_mlp_fold(
        X[:36], Y[:36], X[36:], Y[36:], device="cpu", random_state=0, hidden1=16, hidden2=8, epochs=4, batch_size=16
    )

    # Reconstruct the exact PyTorch Sequential from NumpyMLP weights and verify numerical parity.
    net = nn.Sequential(
        nn.Linear(12, 16), nn.LayerNorm(16), nn.SiLU(),
        nn.Linear(16, 8), nn.LayerNorm(8), nn.SiLU(),
        nn.Linear(8, 5),
    ).eval()
    with torch.no_grad():
        for idx, w, b in (
            (0, mlp.w1, mlp.b1), (1, mlp.ln1_w, mlp.ln1_b),
            (3, mlp.w2, mlp.b2), (4, mlp.ln2_w, mlp.ln2_b), (6, mlp.w3, mlp.b3),
        ):
            layer = net[idx]
            assert isinstance(layer, (nn.Linear, nn.LayerNorm))
            layer.weight.copy_(torch.from_numpy(w))
            layer.bias.copy_(torch.from_numpy(b))
        x_norm = np.clip((X[36:] - mlp.mean) / mlp.std, -mlp.clip, mlp.clip)
        expected = torch.sigmoid(net(torch.from_numpy(x_norm))).numpy()

    np.testing.assert_allclose(mlp.predict_proba(X[36:]), expected, rtol=1e-5, atol=1e-6)


def test_model_inputs_matches_extract_features(tmp_path, write_osu):
    path = write_osu(tmp_path / "map.osu", CIRCLES + [SLIDER], beatmap_id=1)
    raw = path.read_bytes()
    stub = RecordingModel([0.2] * 5)
    inference.classify(make_classifier([stub]), path, stats_by_mod())

    expected = features.extract_features(path, stats_by_mod())
    assert expected is not None
    np.testing.assert_allclose(stub.inputs[0][0], expected, rtol=1e-6)
    np.testing.assert_allclose(inference.model_inputs_from_bytes(raw, stats_by_mod()), expected, rtol=1e-6)
    bytes_pred = inference.classify_bytes(make_classifier([RecordingModel([0.2] * 5)]), raw, stats_by_mod())
    assert bytes_pred["label"] == "NM1"
    names = features.FEATURE_NAMES
    assert stub.inputs[0][0, names.index("nm_ar")] == pytest.approx(1.0)
    assert stub.inputs[0][0, names.index("hd_sr")] == pytest.approx(14.0)
    assert stub.inputs[0][0, names.index("dt_sr")] == pytest.approx(34.0)


def test_missing_mod_stats_are_zero(tmp_path, write_osu):
    path = write_osu(tmp_path / "map.osu", CIRCLES, beatmap_id=1)
    stats = stats_by_mod()
    del stats["DT"]
    stats["HR"]["star_rating"] = None
    stub = RecordingModel([0.2] * 5)
    inference.classify(make_classifier([stub]), path, stats)

    row = stub.inputs[0][0]
    names = features.FEATURE_NAMES
    assert row[names.index("dt_sr")] == 0.0
    assert row[names.index("hr_sr")] == 0.0
    assert np.all(np.isfinite(row))


def test_map_without_objects_is_unclassifiable(tmp_path, write_osu):
    classifier = make_classifier([RecordingModel([0.2] * 5)])
    path = write_osu(tmp_path / "empty.osu", [], beatmap_id=1)
    stats = stats_by_mod()
    with pytest.raises(inference.UnclassifiableBeatmap):
        inference.classify(classifier, path, stats)


def test_real_xgboost_save_load_and_cpu_inference(tmp_path, write_osu):
    m, _, _ = _train_tiny_fold(seed=0, n=40, split=30, n_estimators=5, max_depth=3, threshold=0.6)

    model_dir = tmp_path / "model"
    xgb_model.save(model_dir, [m], CLASSES)
    classifier = inference.load_classifier(model_dir)

    assert classifier.classes == CLASSES
    assert classifier.feature_names == list(features.FEATURE_NAMES)
    assert len(classifier.models) == 1

    path = write_osu(tmp_path / "map.osu", CIRCLES + [SLIDER], beatmap_id=1)
    prediction = inference.classify(classifier, path, stats_by_mod())
    assert sum(prediction["probabilities"].values()) == pytest.approx(1.0)
    assert prediction["label"] in CLASSES
    for p in prediction["slot_probabilities"].values():
        assert 0.0 <= p <= 1.0


def test_load_rejects_a_model_with_other_inputs(tmp_path):
    m, _, _ = _train_tiny_fold(seed=0, n=20, split=15, n_estimators=2, max_depth=2)
    xgb_model.save(tmp_path, [m], CLASSES)
    cfg = (tmp_path / "config.json").read_text().replace('"nm_ar"', '"nm_hp"')
    (tmp_path / "config.json").write_text(cfg)

    with pytest.raises(ValueError, match="different inputs"):
        inference.load_classifier(tmp_path)


def test_classify_batch_empty_list_and_missing_mlp_rejected(tmp_path):
    classifier = make_classifier([RecordingModel([0.2] * 5)])
    assert inference.classify_batch(classifier, []) == []

    m, _, _ = _train_tiny_fold(seed=0, n=20, split=15, n_estimators=2, max_depth=2)
    xgb_model.save(tmp_path, [m], CLASSES)
    cfg = (tmp_path / "config.json").read_text().replace('"mlp_weight": 0.0', '"mlp_weight": 0.5')
    (tmp_path / "config.json").write_text(cfg)
    with pytest.raises(FileNotFoundError, match="mlp_\\*\\.npz"):
        inference.load_classifier(tmp_path)
