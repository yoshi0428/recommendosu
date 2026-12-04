import asyncio

from fastapi import HTTPException

from beatmap_recommender.api.model import RecommendationSettings
from beatmap_recommender.auth.osu_oauth import OsuAuthorizationRevoked
from beatmap_recommender.auth.store import get_current_player
from beatmap_recommender.core.score_collector import PlayerNotFoundError
from beatmap_recommender.recommender import recommend_player
from beatmap_recommender.result_cache import get_result_page, store_result

API_PREFIX = "/api/v1"

# The number of rows that POST /recommend and the page endpoint return for
# each request. A full result can have millions of rows, which is too large
# for one response.
RECOMMENDATION_PAGE_SIZE = 1000
MAX_RECOMMENDATION_PAGE_SIZE = 5000

# The bot shows a few recommendations on each Discord page. Thus it fetches
# the result in small chunks, not RECOMMENDATION_PAGE_SIZE rows at a time.
BOT_RECOMMENDATION_PAGE_SIZE = 50
MAX_BOT_RECOMMENDATION_PAGE_SIZE = 100


def require_player(session_id: str | None) -> int:
    """Return the player ID of the session, or raise 401 if there is no valid session."""
    try:
        return get_current_player(session_id)
    except ValueError as exc:
        raise HTTPException(status_code=401, detail=str(exc))


async def run_recommender(settings: RecommendationSettings, **kwargs):
    """Call recommend_player(). Change the errors that a request can cause into HTTP errors."""
    try:
        return await recommend_player(settings, **kwargs)
    except PlayerNotFoundError as exc:
        raise HTTPException(status_code=404, detail=str(exc))
    except OsuAuthorizationRevoked as exc:
        # The session is deleted, so the next page load shows the login screen.
        raise HTTPException(status_code=401, detail=str(exc))
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


async def cache_and_first_page(
    recommendation_id: str,
    owner: int | str,
    settings: RecommendationSettings,
    recommendations,
    page_size: int,
) -> dict:
    """
    Cache a full result for owner (see result_cache.py), and return its first
    page_size recommendations. The owner reads the other pages later.
    """
    await asyncio.to_thread(store_result, recommendation_id, owner, recommendations)

    return {
        "recommendation_id": recommendation_id,
        "player_id": settings.player_id,
        "total_count": len(recommendations),
        "offset": 0,
        "recommendations": recommendations[:page_size],
    }


def result_page(recommendation_id: str, owner: int | str, offset: int, limit: int, expired_detail: str) -> dict:
    """Return one page of a cached result. Raise 404 if the result expired or another owner has it."""
    page = get_result_page(recommendation_id, owner, offset, limit)

    if page is None:
        raise HTTPException(status_code=404, detail=expired_detail)

    total_count, recommendations = page

    return {
        "recommendation_id": recommendation_id,
        "total_count": total_count,
        "offset": offset,
        "recommendations": recommendations,
    }
