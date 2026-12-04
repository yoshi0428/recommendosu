"""
Migrate existing runtime data from the legacy 3-database layout into the
unified mutable app database (APP_DB_PATH):

    auth.db        -> sessions, oauth_tokens, oauth_states
    feedback.db    -> feedback_events
    recommender.db -> scores, played_beatmaps, played_beatmaps_sync

The source files are opened read-only and never modified. Safe to re-run
(uses INSERT OR IGNORE).

Example (local):
    PYTHONPATH=. python -m beatmap_recommender.migrate_to_app_db \
        --recommender beatmap_recommender/recommender.local.db \
        --auth beatmap_recommender/auth.local.db \
        --feedback beatmap_recommender/feedback.local.db \
        --target beatmap_recommender/app.local.db

Example (VPS):
    PYTHONPATH=. python -m beatmap_recommender.migrate_to_app_db \
        --recommender beatmap_recommender/recommender.db \
        --auth beatmap_recommender/auth.db \
        --feedback beatmap_recommender/feedback.db \
        --target beatmap_recommender/app.db
"""

import argparse
import sqlite3
from pathlib import Path

from beatmap_recommender import database


def _table_exists(conn: sqlite3.Connection, table: str) -> bool:
    row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
        (table,),
    ).fetchone()
    return row is not None


def _copy_table(src: sqlite3.Connection, dst: sqlite3.Connection, src_table: str, dst_table: str | None = None) -> int:
    dst_table = dst_table or src_table
    if not _table_exists(src, src_table):
        return 0

    src_cols = [row[1] for row in src.execute(f'PRAGMA table_info("{src_table}")')]
    dst_cols = {row[1] for row in dst.execute(f'PRAGMA table_info("{dst_table}")')}
    cols = [col for col in src_cols if col in dst_cols]
    if not cols:
        return 0

    col_list = ", ".join(f'"{col}"' for col in cols)
    placeholders = ", ".join("?" for _ in cols)
    rows = src.execute(f'SELECT {col_list} FROM "{src_table}"').fetchall()
    if not rows:
        return 0

    before = dst.total_changes
    dst.executemany(
        f'INSERT OR IGNORE INTO "{dst_table}" ({col_list}) VALUES ({placeholders})',
        rows,
    )
    return dst.total_changes - before


def migrate_to_app_db(
    target_path: Path,
    recommender_path: Path | None = None,
    auth_path: Path | None = None,
    feedback_path: Path | None = None,
    links_path: Path | None = None,
) -> dict[str, int]:
    """Copy legacy tables into target_path (creating its schema if needed). Return inserted row counts."""
    target_path = Path(target_path).resolve()
    target_path.parent.mkdir(parents=True, exist_ok=True)

    dst = sqlite3.connect(target_path, timeout=database.CONNECTION_TIMEOUT)
    dst.execute("PRAGMA journal_mode=WAL")
    dst.execute("PRAGMA foreign_keys=ON")
    dst.executescript(database.APP_DB_SCHEMA)

    sources = [
        (auth_path, (("sessions", "sessions"), ("oauth_tokens", "oauth_tokens"), ("oauth_states", "oauth_states"))),
        (feedback_path, (("feedback_events", "feedback_events"),)),
        (
            recommender_path,
            (
                ("scores", "scores"),
                ("played_beatmaps", "played_beatmaps"),
                ("played_beatmaps_sync", "played_beatmaps_sync"),
            ),
        ),
        (links_path, (("links", "discord_links"),)),
    ]
    copied: dict[str, int] = {}

    try:
        with dst:
            for src_path, table_pairs in sources:
                if src_path is None or not Path(src_path).is_file():
                    continue
                resolved_src = Path(src_path).resolve()
                if resolved_src == target_path:
                    continue

                src = sqlite3.connect(f"{resolved_src.as_uri()}?mode=ro", uri=True)
                try:
                    for src_table, dst_table in table_pairs:
                        copied[dst_table] = _copy_table(src, dst, src_table, dst_table)
                finally:
                    src.close()
    finally:
        dst.close()

    return copied


def main():
    root = database.PROJECT_ROOT / "beatmap_recommender"
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--recommender", type=Path, default=root / "recommender.db")
    parser.add_argument("--auth", type=Path, default=root / "auth.db")
    parser.add_argument("--feedback", type=Path, default=root / "feedback.db")
    parser.add_argument("--links", type=Path, default=database.PROJECT_ROOT / "bot/data/links.db")
    parser.add_argument("--target", type=Path, default=database.APP_DB_PATH)
    args = parser.parse_args()

    copied = migrate_to_app_db(
        target_path=args.target,
        recommender_path=args.recommender,
        auth_path=args.auth,
        feedback_path=args.feedback,
        links_path=args.links,
    )
    print(f"Migrated into {Path(args.target).resolve()}:")
    for table, count in copied.items():
        print(f"  {table}: +{count} rows")


if __name__ == "__main__":
    main()
