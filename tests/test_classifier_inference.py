"""
Fast checks of beatmap_classifier/classifier/{features,model,inference}.py with
synthetic .osu files and lightweight models. (tests/test_classifier_features.py
compares training and inference features against the real databases and is
marked slow.)
"""

import numpy as np
import pytest

pytest.importorskip("xgboost")

from beatmap_classifier.classifier import features, inference, model as xgb_model  # noqa: E402

CLASSES = ["NM1", "NM2", "NM3", "NM4", "NM5"]


def osu_file(tmp_path, objects, mode=0):
    """A minimal .osu file: 120 BPM, SV 1.4, the given [HitObjects] lines."""
    tmp_path.mkdir(parents=True, exist_ok=True)
    path = tmp_path / "map.osu"
    path.write_text(
        "osu file format v14\n\n[General]\nMode: " + str(mode) + "\n\n"
        "[Metadata]\nBeatmapID:1\nBeatmapSetID:2\n\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:8\nApproachRate:9\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n\n"
        "[HitObjects]\n" + "\n".join(objects) + "\n"
    )
    return path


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


def make_classifier(models):
    return inference.Classifier(
        models=models,
        classes=CLASSES,
        feature_names=list(features.FEATURE_NAMES),
    )


def stats_by_mod():
    return {
        mod: {name: float(10 * m + i + 1) for i, name in enumerate(features.VARIANT_STATS)}
        for m, mod in enumerate(features.STAT_MODS)
    }


def test_feature_names_match_vector_length(tmp_path):
    osu_vec = features.extract_osu_features(osu_file(tmp_path, CIRCLES + [SLIDER]))
    var_vec = features.extract_variant_features(stats_by_mod())
    full_vec = features.extract_features(osu_file(tmp_path, CIRCLES + [SLIDER]), stats_by_mod())

    assert osu_vec.shape == (len(features.OSU_FEATURES),)
    assert var_vec.shape == (len(features.VARIANT_FEATURES),)
    assert full_vec.shape == (len(features.FEATURE_NAMES),)
    assert full_vec.dtype == np.float32
    assert np.all(np.isfinite(full_vec))


def test_osu_features_capture_slider_and_bpm(tmp_path):
    vec = features.extract_osu_features(osu_file(tmp_path, CIRCLES + [SLIDER]))
    idx = {name: i for i, name in enumerate(features.OSU_FEATURES)}

    assert vec[idx["bpm_mean"]] == pytest.approx(120.0)
    assert vec[idx["sl_ratio"]] == pytest.approx(1 / 21)
    assert vec[idx["sl_type_L"]] == pytest.approx(1.0)
    assert vec[idx["snap_1_2"]] > 0.8


def test_extract_osu_features_rejects_other_modes_and_tiny_maps(tmp_path):
    assert features.extract_osu_features(osu_file(tmp_path, CIRCLES, mode=1)) is None
    assert features.extract_osu_features(osu_file(tmp_path, CIRCLES[:3])) is None


def test_classify_scales_probabilities_to_sum_to_one(tmp_path):
    raw_probs = [0.1, 0.2, 0.8, 0.4, 0.1]
    prediction = inference.classify(make_classifier([RecordingModel(raw_probs)]), osu_file(tmp_path, CIRCLES), stats_by_mod())

    arr = np.array(raw_probs, dtype=np.float32)
    assert prediction["label"] == "NM3"
    assert list(prediction["slot_probabilities"].values()) == pytest.approx(arr.tolist(), rel=1e-5)
    assert list(prediction["probabilities"].values()) == pytest.approx((arr / arr.sum()).tolist(), rel=1e-5)


def test_bagged_models_are_averaged(tmp_path):
    models = [RecordingModel([0.2] * 5), RecordingModel([0.8] * 5)]
    prediction = inference.classify(make_classifier(models), osu_file(tmp_path, CIRCLES), stats_by_mod())

    assert prediction["slot_probabilities"]["NM1"] == pytest.approx(0.5, rel=1e-5)


def test_blend_combines_xgb_and_mlp_probabilities(tmp_path):
    classifier = inference.Classifier(
        models=[RecordingModel([0.2, 0.4, 0.6, 0.8, 0.2])],
        mlp_models=[RecordingModel([0.6, 0.2, 0.4, 0.2, 0.8])],
        mlp_weight=0.5,
        classes=CLASSES,
        feature_names=list(features.FEATURE_NAMES),
    )
    prediction = inference.classify(classifier, osu_file(tmp_path, CIRCLES), stats_by_mod())

    expected = [0.4, 0.3, 0.5, 0.5, 0.5]
    assert list(prediction["slot_probabilities"].values()) == pytest.approx(expected, rel=1e-5)


def test_classify_batch_matches_single_classify(tmp_path):
    p1 = osu_file(tmp_path / "a", CIRCLES)
    p2 = osu_file(tmp_path / "b", CIRCLES + [SLIDER])
    stats = stats_by_mod()
    classifier = inference.Classifier(
        models=[RecordingModel([0.1, 0.3, 0.7, 0.2, 0.5])],
        mlp_models=[RecordingModel([0.3, 0.1, 0.5, 0.6, 0.3])],
        mlp_weight=0.5,
        classes=CLASSES,
        feature_names=list(features.FEATURE_NAMES),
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
    X = rng.normal(size=(30, d)).astype(np.float32)
    Y = (rng.random((30, len(CLASSES))) > 0.5).astype(np.float32)
    m = xgb_model.train_fold(
        X[:22], Y[:22], X[22:], Y[22:], device="cpu", random_state=0, n_estimators=4, max_depth=3, early_stopping_rounds=2
    )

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
        net[0].weight.copy_(torch.from_numpy(mlp.w1))
        net[0].bias.copy_(torch.from_numpy(mlp.b1))
        net[1].weight.copy_(torch.from_numpy(mlp.ln1_w))
        net[1].bias.copy_(torch.from_numpy(mlp.ln1_b))
        net[3].weight.copy_(torch.from_numpy(mlp.w2))
        net[3].bias.copy_(torch.from_numpy(mlp.b2))
        net[4].weight.copy_(torch.from_numpy(mlp.ln2_w))
        net[4].bias.copy_(torch.from_numpy(mlp.ln2_b))
        net[6].weight.copy_(torch.from_numpy(mlp.w3))
        net[6].bias.copy_(torch.from_numpy(mlp.b3))
        x_norm = np.clip((X[36:] - mlp.mean) / mlp.std, -mlp.clip, mlp.clip)
        expected = torch.sigmoid(net(torch.from_numpy(x_norm))).numpy()

    np.testing.assert_allclose(mlp.predict_proba(X[36:]), expected, rtol=1e-5, atol=1e-6)


def test_model_inputs_matches_extract_features(tmp_path):
    path = osu_file(tmp_path, CIRCLES + [SLIDER])
    stub = RecordingModel([0.2] * 5)
    inference.classify(make_classifier([stub]), path, stats_by_mod())

    expected = features.extract_features(path, stats_by_mod())
    np.testing.assert_allclose(stub.inputs[0][0], expected, rtol=1e-6)
    names = features.FEATURE_NAMES
    assert stub.inputs[0][0, names.index("nm_ar")] == pytest.approx(1.0)
    assert stub.inputs[0][0, names.index("hd_sr")] == pytest.approx(14.0)
    assert stub.inputs[0][0, names.index("dt_sr")] == pytest.approx(34.0)


def test_missing_mod_stats_are_zero(tmp_path):
    path = osu_file(tmp_path, CIRCLES)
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


def test_map_without_objects_is_unclassifiable(tmp_path):
    with pytest.raises(inference.UnclassifiableBeatmap):
        inference.classify(make_classifier([RecordingModel([0.2] * 5)]), osu_file(tmp_path, []), stats_by_mod())


def test_real_xgboost_save_load_and_cpu_inference(tmp_path):
    rng = np.random.default_rng(0)
    X = rng.normal(size=(40, len(features.FEATURE_NAMES))).astype(np.float32)
    Y = (rng.random((40, len(CLASSES))) > 0.6).astype(np.float32)
    m = xgb_model.train_fold(
        X[:30], Y[:30], X[30:], Y[30:], device="cpu", random_state=0, n_estimators=5, max_depth=3, early_stopping_rounds=3
    )

    model_dir = tmp_path / "model"
    xgb_model.save(model_dir, [m], CLASSES)
    classifier = inference.load_classifier(model_dir)

    assert classifier.classes == CLASSES
    assert classifier.feature_names == list(features.FEATURE_NAMES)
    assert len(classifier.models) == 1

    path = osu_file(tmp_path, CIRCLES + [SLIDER])
    prediction = inference.classify(classifier, path, stats_by_mod())
    assert sum(prediction["probabilities"].values()) == pytest.approx(1.0)
    assert prediction["label"] in CLASSES
    for p in prediction["slot_probabilities"].values():
        assert 0.0 <= p <= 1.0


def test_load_rejects_a_model_with_other_inputs(tmp_path):
    rng = np.random.default_rng(0)
    X = rng.normal(size=(20, len(features.FEATURE_NAMES))).astype(np.float32)
    Y = (rng.random((20, len(CLASSES))) > 0.5).astype(np.float32)
    m = xgb_model.train_fold(
        X[:15], Y[:15], X[15:], Y[15:], device="cpu", random_state=0, n_estimators=2, max_depth=2, early_stopping_rounds=2
    )
    xgb_model.save(tmp_path, [m], CLASSES)
    cfg = (tmp_path / "config.json").read_text().replace('"nm_ar"', '"nm_hp"')
    (tmp_path / "config.json").write_text(cfg)

    with pytest.raises(ValueError, match="different inputs"):
        inference.load_classifier(tmp_path)
