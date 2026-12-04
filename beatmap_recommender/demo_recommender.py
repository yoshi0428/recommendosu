"""
CLI demo that runs the recommender for a single player against the local
databases and prints the top recommendations.
"""

import argparse
import logging
import os
from pathlib import Path

# osu_oauth validates these at import time; the CLI demo doesn't use web OAuth.
for _var in ("OSU_CLIENT_ID", "OSU_CLIENT_SECRET", "OSU_REDIRECT_URI"):
    os.environ.setdefault(_var, "unused")

from beatmap_recommender import database
from beatmap_recommender.api.model import RecommendationSettings
from beatmap_recommender.api.osu_api_client import AppOsuAPIClient
from beatmap_recommender.recommender import recommend_player_sync

PROJECT_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_CATALOG_DB = PROJECT_ROOT / "beatmap_recommender/recommender.local.db"
DEFAULT_APP_DB = PROJECT_ROOT / "beatmap_recommender/app.local.db"
DEFAULT_PLAYER_ID = 7562902


def main():
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(name)s: %(message)s")

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--player-id", type=int, default=DEFAULT_PLAYER_ID)
    parser.add_argument("--db", type=Path, default=DEFAULT_CATALOG_DB)
    parser.add_argument("--app-db", type=Path, default=DEFAULT_APP_DB)
    parser.add_argument("--limit", type=int, default=20)
    parser.add_argument("--update-scores", action="store_true", help="Refresh scores from osu! API first.")
    args = parser.parse_args()

    database.DB_PATH = args.db
    database.APP_DB_PATH = args.app_db if args.app_db.is_file() else args.db

    access_token = None
    if args.update_scores:
        client = AppOsuAPIClient()
        client.authenticate()
        access_token = client.access_token

    settings = RecommendationSettings(
        player_id=args.player_id,
        excluded_mods=["EZ", "HT", "FL"],
        limit=args.limit,
    )

    ranked = recommend_player_sync(settings, access_token=access_token, update_scores=args.update_scores)

    print(f"\nTop {len(ranked)} recommendations for player {args.player_id}:\n")
    for i, variant in enumerate(ranked, 1):
        print(
            f"{i:2d}. {variant['artist']} - {variant['title']} [{variant['version']}] +{variant['mods']} "
            f"({variant['star_rating']:.2f}★, {variant['bpm']:.0f} BPM, AR {variant['ar']:.1f}, OD {variant['od']:.1f}) "
            f"| final={variant['final_score']:.4f} "
            f"(content={variant['content_similarity']:.3f}, diff={variant['difficulty_score']:.3f}, "
            f"mod={variant['mod_preference']:.3f}, class={variant['classifier_score']:.3f})"
        )


if __name__ == "__main__":
    main()
