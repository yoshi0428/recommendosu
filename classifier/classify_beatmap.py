"""
Try the trained classifier on any beatmap. Enter a beatmap ID. The script
downloads the .osu file from osu.direct and prints the NM1-NM5 probabilities
of the XGBoost classifier.
"""

from pathlib import Path
import tempfile
import time

import httpx

from classifier.core.inference import STAT_MODS, UnclassifiableBeatmap, classify, load_classifier
from classifier.db_setup.db_insertion import build_variant_stats
from catalog.db_setup.beatmap_mods import calculate_difficulty
from catalog.db_setup.parser import parse_osu_file
from catalog.db_setup.star_calculator import VersionAwareOsuCalculator

BASE_URL = "https://osu.direct/api/osu"
HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/151.0.0.0 Safari/537.36"
    )
}


def download_beatmap(beatmap_id):
    """Return the .osu file of the beatmap from osu.direct, or None if the download fails."""
    response = httpx.get(f"{BASE_URL}/{beatmap_id}", headers=HEADERS, timeout=30, follow_redirects=True)

    if response.status_code != 200:
        print(f"Failed to download beatmap {beatmap_id}: HTTP {response.status_code}")
        return None

    return response.content


def get_stats_by_mod(file_path, star_calculator):
    """
    Return the stats of each mod that the classifier needs ({mod: stats} for
    STAT_MODS). They come from the .osu file, calculated as populate.py stores
    them in beatmap_variants (db_insertion.insert_variant()).
    """
    beatmap_data = parse_osu_file(file_path)

    if beatmap_data is None:
        return None

    if beatmap_data["ar"] is None:
        beatmap_data["ar"] = beatmap_data["od"]

    if beatmap_data["title"] or beatmap_data["artist"]:
        print(f"Title: {beatmap_data['title']} by {beatmap_data['artist']}")
        print(f"Mapper: {beatmap_data['creator']}\nDifficulty: {beatmap_data['version']}")

    stats_by_mod = {}

    for mod in STAT_MODS:
        mods = [] if mod == "NM" else [mod]
        difficulty_result = calculate_difficulty(file_path, mods=mods, star_calculator=star_calculator)

        if difficulty_result is None:
            return None

        stats_by_mod[mod] = build_variant_stats(beatmap_data, difficulty_result, mods)

    return stats_by_mod


def test_model_on_beatmap_id(beatmap_id, classifier, star_calculator):
    """Download one beatmap, classify it, and print the result."""
    print("\n" + "=" * 70)
    print(f"Testing beatmap ID: {beatmap_id}")
    print("=" * 70)

    beatmap_bytes = download_beatmap(beatmap_id)

    if beatmap_bytes is None:
        return

    with tempfile.TemporaryDirectory() as tmp_dir:
        temp_file_path = Path(tmp_dir) / f"{beatmap_id}.osu"
        temp_file_path.write_bytes(beatmap_bytes)

        stats_by_mod = get_stats_by_mod(str(temp_file_path), star_calculator)
        if stats_by_mod is None:
            print("Invalid .osu file.")
            return

        try:
            prediction = classify(classifier, temp_file_path, stats_by_mod)
        except UnclassifiableBeatmap as e:
            print(e)
            return

        print("\nPredictions (scaled to sum to 1; per-slot probability in brackets):")
        for label, probability in sorted(prediction["probabilities"].items(), key=lambda x: x[1], reverse=True):
            print(f"  {label:<8} {probability:.4f}  ({prediction['slot_probabilities'][label]:.4f})")

        print(f"\nFINAL PREDICTION: {prediction['label']}")


def main():
    start = time.perf_counter()

    classifier = load_classifier()
    star_calculator = VersionAwareOsuCalculator()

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

        test_model_on_beatmap_id(beatmap_id, classifier, star_calculator)


if __name__ == "__main__":
    main()
