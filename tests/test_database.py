"""
Tests for database.py and the variant table cache that depends on it.

Requests query the database file at DB_PATH directly. Only the variant table
(all the beatmap variants as numpy columns) stays in memory, and only for
DB_PATH, because tests and scripts use other files that can change.
"""

import sqlite3

import pytest

from beatmap_recommender import database
from beatmap_recommender.content_similarity.core_modules import variant_table
from beatmap_recommender.content_similarity.core_modules.variant_table import get_variant_table


@pytest.fixture
def db_path(recommender_db, monkeypatch):
    """Point DB_PATH at the test database, with no cached variant table."""
    recommender_db.add_beatmap(1)
    monkeypatch.setattr(database, "DB_PATH", recommender_db.path)
    monkeypatch.setattr(variant_table, "_shared_table", None)
    return recommender_db


def test_read_only_connection_cannot_write(db_path):
    conn = database.connect_db(read_only=True)

    try:
        with pytest.raises(sqlite3.OperationalError):
            conn.execute("DELETE FROM scores")
    finally:
        conn.close()


def test_connection_uses_wal_and_foreign_keys(db_path):
    conn = database.connect_db()

    try:
        assert conn.execute("PRAGMA journal_mode").fetchone() == ("wal",)
        assert conn.execute("PRAGMA foreign_keys").fetchone() == (1,)
    finally:
        conn.close()


def test_is_db_path(db_path, tmp_path):
    other = sqlite3.connect(tmp_path / "other.db")

    try:
        assert database.is_db_path(db_path.conn)
        assert not database.is_db_path(other)
        assert not database.is_db_path(sqlite3.connect(":memory:"))
    finally:
        other.close()


def test_variant_table_is_cached_for_db_path_only(db_path, tmp_path):
    assert get_variant_table(db_path.conn) is get_variant_table(db_path.conn)

    other = sqlite3.connect(tmp_path / "other.db")
    try:
        other.executescript("\n".join(db_path.conn.iterdump()))
        assert get_variant_table(other) is not get_variant_table(other)
    finally:
        other.close()


def test_variant_table_reloads_when_db_path_changes(db_path, monkeypatch, tmp_path):
    table = get_variant_table(db_path.conn)

    other_path = tmp_path / "other.db"
    other = sqlite3.connect(other_path)
    try:
        other.executescript("\n".join(db_path.conn.iterdump()))
        monkeypatch.setattr(database, "DB_PATH", other_path)

        assert get_variant_table(other) is not table
        assert get_variant_table(other) is get_variant_table(other)
    finally:
        other.close()


def test_variant_table_disk_cache_round_trip_and_invalidation(db_path, monkeypatch):
    # First load builds and writes the sidecar cache directory.
    first = get_variant_table(db_path.conn)
    assert first.loaded_from_cache is False
    cache_dir = variant_table.cache_dir_for(db_path.path)
    assert (cache_dir / "meta.json").is_file()

    # Clear the in-memory table; the next load should hit the disk cache.
    monkeypatch.setattr(variant_table, "_shared_table", None)
    cached = get_variant_table(db_path.conn)
    assert cached.loaded_from_cache is True
    assert cached.row_count == first.row_count
    assert cached.categories == first.categories
    assert cached.search_index().match_mask("Song 1").any()

    # Modifying the catalog DB invalidates the cache and forces a rebuild.
    db_path.add_beatmap(2, title="Brand New Song")
    monkeypatch.setattr(variant_table, "_shared_table", None)
    rebuilt = get_variant_table(db_path.conn)
    assert rebuilt.loaded_from_cache is False
    assert rebuilt.row_count > first.row_count
    assert rebuilt.search_index().match_mask("Brand New").any()


def test_split_catalog_and_app_db_end_to_end(seeded_db, tmp_path, monkeypatch):
    """
    Verify the recommender works cleanly when catalog tables live in a
    read-only DB with NO scores table, and scores/played_beatmaps live in a
    separate app.db with NO beatmaps table.
    """
    from beatmap_recommender.api.model import RecommendationSettings
    from beatmap_recommender.migrate_to_app_db import migrate_to_app_db
    from beatmap_recommender.recommender import recommend_player_sync
    from tests.conftest import PLAYER_ID

    catalog_path = tmp_path / "catalog.db"
    app_path = tmp_path / "app.db"

    # Copy only catalog tables into catalog.db (no scores table).
    cat_conn = sqlite3.connect(catalog_path)
    try:
        cat_conn.executescript("\n".join(seeded_db.conn.iterdump()))
        cat_conn.execute("DROP TABLE scores")
        cat_conn.commit()
    finally:
        cat_conn.close()

    # Migrate scores from seeded_db into app.db (which has no beatmaps table).
    copied = migrate_to_app_db(target_path=app_path, recommender_path=seeded_db.path)
    assert copied["scores"] == 4
    # Re-running migration is idempotent.
    copied_again = migrate_to_app_db(target_path=app_path, recommender_path=seeded_db.path)
    assert copied_again["scores"] == 0

    monkeypatch.setattr(database, "DB_PATH", catalog_path)
    monkeypatch.setattr(database, "APP_DB_PATH", app_path)
    monkeypatch.setattr(variant_table, "_shared_table", None)

    ranked = recommend_player_sync(RecommendationSettings(player_id=PLAYER_ID), update_scores=False)
    assert len(ranked) > 0
    recommended_ids = {row["beatmap_id"] for row in ranked}
    assert recommended_ids.isdisjoint({"1", "2", "3", "4"})
    assert "10" in recommended_ids


def test_recommend_player_queries_scores_once(seeded_db, monkeypatch):
    from beatmap_recommender import recommender
    from beatmap_recommender.api.model import RecommendationSettings
    from tests.conftest import PLAYER_ID

    score_queries = []

    def traced_app_db(read_only=False):
        conn = sqlite3.connect(seeded_db.path)
        conn.set_trace_callback(lambda sql: score_queries.append(sql) if "FROM scores" in sql else None)
        return conn

    monkeypatch.setattr(recommender, "connect_db", lambda read_only=False: sqlite3.connect(seeded_db.path))
    monkeypatch.setattr(recommender, "connect_app_db", traced_app_db)

    ranked = recommender.recommend_player_sync(RecommendationSettings(player_id=PLAYER_ID), update_scores=False)
    assert len(ranked) > 0
    assert len(score_queries) == 1
