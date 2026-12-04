"""
Auth storage backed by the unified runtime database (database.APP_DB_PATH).
session.py, token_store.py and oauth_state.py import auth_db from here.
"""

from beatmap_recommender.database import app_db as auth_db
from beatmap_recommender.database import initialize_app_db as initialize_auth_db

__all__ = ["auth_db", "initialize_auth_db"]
