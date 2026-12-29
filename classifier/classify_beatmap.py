"""
Interactive CLI to test the trained XGBoost + SmallMLP ensemble classifier on
any osu! beatmap ID. Downloads the `.osu` file, computes NM/HD/HR/DT variant
stats with `rosu-pp-py` (`lazer=True`), and prints predicted NM1-NM5
probabilities.
"""

import time

from catalog.db_setup.beatmap_mods import build_variant_stats, calculate_variants_rosu
from catalog.db_setup.parser import parse_osu_bytes
from catalog.ingest.fetcher import download_osu_bytes
from classifier.core.inference import STAT_MODS, UnclassifiableBeatmap, classify_bytes, load_classifier

CLASSIFIER_MOD_VARIANTS = {m: ([] if m == "NM" else [m]) for m in STAT_MODS}


def download_beatmap(beatmap_id):
    """Download raw `.osu` bytes for `beatmap_id` via the shared multi-mirror fetcher."""
    raw = download_osu_bytes(beatmap_id, timeout=30.0)
    if raw is None:
        print(f"Failed to download beatmap {beatmap_id} from all sources")
    return raw


def get_stats_by_mod(raw_bytes):
    """Compute effective `STAT_MODS` variant stats for raw `.osu` bytes, or `None` on failure."""
    beatmap_data = parse_osu_bytes(raw_bytes)

    if beatmap_data is None:
        return None

    # Pre-v8 .osu formats omit ApproachRate; osu! falls back to OverallDifficulty.
    if beatmap_data["ar"] is None:
        beatmap_data["ar"] = beatmap_data["od"]

    if beatmap_data["title"] or beatmap_data["artist"]:
        print(f"Title: {beatmap_data['title']} by {beatmap_data['artist']}")
        print(f"Mapper: {beatmap_data['creator']}\nDifficulty: {beatmap_data['version']}")

    try:
        calc = calculate_variants_rosu(raw_bytes, CLASSIFIER_MOD_VARIANTS, lazer=True)
    except Exception:
        return None
    if not calc.get("ok"):
        return None

    return {
        mod: build_variant_stats(beatmap_data, calc["variant_results"][mod][1], calc["variant_results"][mod][0])
        for mod in STAT_MODS
    }


def test_model_on_beatmap_id(beatmap_id, classifier):
    """Download, classify, and print slot predictions for one beatmap ID."""
    print("\n" + "=" * 70)
    print(f"Testing beatmap ID: {beatmap_id}")
    print("=" * 70)

    beatmap_bytes = download_beatmap(beatmap_id)

    if beatmap_bytes is None:
        return

    stats_by_mod = get_stats_by_mod(beatmap_bytes)
    if stats_by_mod is None:
        print("Invalid .osu file.")
        return

    try:
        prediction = classify_bytes(classifier, beatmap_bytes, stats_by_mod)
    except UnclassifiableBeatmap as e:
        print(e)
        return

    print("\nPredictions (scaled to sum to 1; per-slot probability in brackets):")
    for label, probability in sorted(prediction["probabilities"].items(), key=lambda x: x[1], reverse=True):
        print(f"  {label:<8} {probability:.4f}  ({prediction['slot_probabilities'][label]:.4f})")

    print(f"\nFINAL PREDICTION: {prediction['label']}")


def main():
    """Load the ensemble classifier and run an interactive beatmap-ID REPL."""
    start = time.perf_counter()

    classifier = load_classifier()

    print(f"\nLoaded models in {time.perf_counter() - start:.2f}s")
    print(
        f"Loaded {len(classifier.models)} XGBoost + {len(classifier.mlp_models)} MLP fold models "
        f"({len(classifier.feature_names)} features, mlp_weight={classifier.mlp_weight:.2f})."
    )
    print(f"Classes: {classifier.classes}")

    while True:
        beatmap_id = input("\nEnter beatmap ID (or 'exit'): \n").strip()

        if beatmap_id.lower() == "exit":
            break

        try:
            beatmap_id = int(beatmap_id)
        except ValueError:
            print("Beatmap ID must be an integer.")
            continue

        test_model_on_beatmap_id(beatmap_id, classifier)


if __name__ == "__main__":
    main()
