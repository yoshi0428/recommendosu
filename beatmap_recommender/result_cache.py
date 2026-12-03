import threading
import time
from collections.abc import Sequence
from dataclasses import dataclass

from beatmap_recommender.search import filter_recommendations

# A ranked result can hold millions of variants. Thus each player keeps one
# cached result at most, and the result expires after RESULT_TTL_SECONDS
# without access.
RESULT_TTL_SECONDS = 30 * 60


@dataclass
class CachedResult:
    # The owner who can read the result: the osu! player ID of the logged-in
    # user on the website, or "discord:<user ID>" for the Discord bot.
    player_id: int | str
    # Usually a VariantRows from rank_variants. It builds only the dicts of the
    # page that the user reads. Thus a result of millions of rows stays a few
    # numpy arrays, not millions of dicts.
    rows: Sequence[dict]
    last_access: float
    # Last search query run against this result, cached so scrolling through
    # multiple pages of the same search does not re-filter.
    search_query: str | None = None
    search_rows: Sequence[dict] | None = None
    search_positions: Sequence[int] | None = None


_results: dict[str, CachedResult] = {}
_results_lock = threading.Lock()


def _evict_expired(now: float) -> None:
    expired = [
        recommendation_id
        for recommendation_id, result in _results.items()
        if now - result.last_access > RESULT_TTL_SECONDS
    ]

    for recommendation_id in expired:
        del _results[recommendation_id]


def store_result(
    recommendation_id: str,
    player_id: int | str,
    recommendations: Sequence[dict],
) -> None:
    """Cache a ranked result. Delete the earlier result of the player, if there is one."""
    now = time.monotonic()

    with _results_lock:
        _evict_expired(now)

        previous = [
            existing_id
            for existing_id, result in _results.items()
            if result.player_id == player_id
        ]

        for existing_id in previous:
            del _results[existing_id]

        _results[recommendation_id] = CachedResult(
            player_id=player_id,
            rows=recommendations,
            last_access=now,
        )


def get_result_page(
    recommendation_id: str,
    player_id: int | str,
    offset: int,
    limit: int,
) -> tuple[int, list[dict]] | None:
    """
    Return (total_count, recommendations) for one page of a cached result.

    Return None if the result does not exist, if it expired, or if another
    player owns it.
    """
    page = search_result_page(recommendation_id, player_id, "", offset, limit)
    return None if page is None else (page[0], page[1])


def search_result_page(
    recommendation_id: str,
    player_id: int | str,
    query: str,
    offset: int,
    limit: int,
) -> tuple[int, list[dict], list[int] | None] | None:
    """
    Return (total_count, recommendations, positions) for one page of a cached
    result filtered by approximate string search `query`.

    `positions` holds the original 0-based rank index of each returned row in
    the unfiltered result (or None if `query` is blank). Returns None if the
    result does not exist, expired, or belongs to another player.
    """
    normalized_query = query.strip()
    now = time.monotonic()

    with _results_lock:
        _evict_expired(now)

        result = _results.get(recommendation_id)

        if result is None or result.player_id != player_id:
            return None

        result.last_access = now
        rows = result.rows

        if not normalized_query:
            return len(rows), list(rows[offset : offset + limit]), None

        if result.search_query == normalized_query and result.search_rows is not None:
            filtered_rows = result.search_rows
            filtered_positions = result.search_positions
        else:
            filtered_rows = None
            filtered_positions = None

    if filtered_rows is None:
        filtered_rows, filtered_positions = filter_recommendations(rows, normalized_query)

        with _results_lock:
            current = _results.get(recommendation_id)
            if current is result:
                current.search_query = normalized_query
                current.search_rows = filtered_rows
                current.search_positions = filtered_positions

    page_rows = list(filtered_rows[offset : offset + limit])
    page_positions = (
        [int(pos) for pos in filtered_positions[offset : offset + limit]]
        if filtered_positions is not None
        else None
    )
    return len(filtered_rows), page_rows, page_positions
