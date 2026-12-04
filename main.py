import logging
import os
from contextlib import asynccontextmanager
from logging.handlers import RotatingFileHandler
from pathlib import Path

from fastapi import FastAPI

from beatmap_recommender.api.osu_api_client import AppOsuAPIClient
from beatmap_recommender.auth.osu_oauth import OSU_CLIENT_ID, OSU_REDIRECT_URI
from beatmap_recommender.changelog import ChangelogEntry, read_changelog
from beatmap_recommender.core.played_maps import start_sync_worker
from beatmap_recommender.core.variant_table import load_variant_table
from beatmap_recommender.database import connect_app_db, connect_db, initialize_app_db
from beatmap_recommender.feedback import start_feedback_thread
from beatmap_recommender.routes import auth as auth_routes
from beatmap_recommender.routes import bot as bot_routes
from beatmap_recommender.routes import recommend as recommend_routes
from beatmap_recommender.routes.common import (
    API_PREFIX,
    BOT_RECOMMENDATION_PAGE_SIZE,
    MAX_BOT_RECOMMENDATION_PAGE_SIZE,
    MAX_RECOMMENDATION_PAGE_SIZE,
    RECOMMENDATION_PAGE_SIZE,
)

# The logs always go to stdout (`docker compose logs`). If you set LOG_FILE,
# the logs also go to that file. The file rotates at LOG_FILE_MAX_BYTES, and
# LOG_FILE_BACKUPS old files stay (backend.log.1, backend.log.2, ...).
LOG_FILE = os.getenv("LOG_FILE")
LOG_FILE_MAX_BYTES = 10 * 1024 * 1024
LOG_FILE_BACKUPS = 5

log_handlers = [logging.StreamHandler()]

if LOG_FILE:
    Path(LOG_FILE).parent.mkdir(parents=True, exist_ok=True)
    file_handler = RotatingFileHandler(
        LOG_FILE, maxBytes=LOG_FILE_MAX_BYTES, backupCount=LOG_FILE_BACKUPS, encoding="utf-8"
    )
    log_handlers.append(file_handler)

    # The uvicorn loggers (startup messages, one line for each request) do not
    # send their records to the root logger. Thus they need the file handler too.
    for name in ("uvicorn", "uvicorn.access"):
        logging.getLogger(name).addHandler(file_handler)

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    handlers=log_handlers,
)

logger = logging.getLogger(__name__)


def make_background_api_client():
    """Return a client-credentials client of this app, at low priority, for the workers of played_maps.py and feedback.py."""
    client = AppOsuAPIClient()
    client.low_priority = True
    return client


@asynccontextmanager
async def lifespan(app: FastAPI):
    """Prepare the app database, the variant table and the background workers before the first request."""
    logger.info("OAuth client ID: %r, redirect URI: %r", OSU_CLIENT_ID, OSU_REDIRECT_URI)
    initialize_app_db()
    load_variant_table()
    if os.getenv("PLAYED_MAPS_SYNC", "1") != "0":
        start_sync_worker(connect=connect_app_db, make_api=make_background_api_client)
    if os.getenv("FEEDBACK_CHECK", "1") != "0":
        start_feedback_thread(
            connect=connect_app_db,
            make_api=make_background_api_client,
            connect_catalog=lambda: connect_db(read_only=True),
        )
    yield


app = FastAPI(
    title="osu! Beatmap Recommender API",
    summary="Personalized osu! beatmap recommendations.",
    description=(
        "An API for generating personalized osu! beatmap recommendations "
        "using player scores, content similarity, difficulty profiles, "
        "mod preferences, and optional tournament-classifier preferences."
    ),
    version="1.0.0",
    lifespan=lifespan,
)

app.include_router(recommend_routes.router)
app.include_router(bot_routes.router)
app.include_router(auth_routes.router)


@app.get(
    f"{API_PREFIX}/changelog",
    response_model=list[ChangelogEntry],
    summary="The site's changelog, newest first",
    description="Public, like the About page. Also shown by the Discord bot's /changelog.",
    tags=["System"],
)
def changelog():
    return read_changelog()


@app.get(
    "/health",
    summary="Health check",
    description="Check whether the recommendation API is running.",
    tags=["System"],
)
def health():
    return {"status": "ok"}
