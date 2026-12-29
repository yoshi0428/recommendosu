"""Sanitize a production ``app.db`` SQLite database for public release and offline evaluation.

Purges auth tokens, sessions, OAuth states, Discord links, and presets; deterministically
pseudonymizes ``player_id``, ``for_player_id``, ``score_id``, and ``recommendation_id`` while
preserving cross-table joins; and runs ``VACUUM`` so deleted bytes cannot remain in free pages.

Usage:
    python -m catalog.censor_app_db                       # interactive prompts
    python -m catalog.censor_app_db --input app.vps.db --output app.public.db
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import random
import shutil
import sqlite3
import sys
from typing import Callable, Iterable

DEFAULT_INPUT_DB = Path("catalog/app.vps.db")
FALLBACK_INPUT_DB = Path("catalog/app.db")
DEFAULT_OUTPUT_DB = Path("catalog/app.public.db")
DEFAULT_SEED = 42

PURGE_TABLES = ("oauth_tokens", "sessions", "oauth_states", "discord_links", "discord_presets", "player_presets")
PLAYER_ID_SINGLE_TABLES = ("scores", "played_beatmaps", "played_beatmaps_sync", "dismissed_beatmaps")


@dataclass(frozen=True)
class CensorConfig:
    input_path: Path
    output_path: Path
    seed: int = DEFAULT_SEED
    overwrite: bool = False


@dataclass(frozen=True)
class CensorReport:
    purged_rows: dict[str, int]
    unique_players: int
    scores_remapped: int
    recommendations_remapped: int
    freelist_pages: int


def _collect_feedback_player_ids(con: sqlite3.Connection) -> set[int]:
    ids: set[int] = set()
    for pid, for_pid in con.execute("SELECT DISTINCT player_id, for_player_id FROM feedback_events"):
        if pid is not None:
            ids.add(int(pid))
        if for_pid is not None:
            ids.add(int(for_pid))
    return ids


def _collect_distinct_player_ids(con: sqlite3.Connection, tables: set[str]) -> list[int]:
    ids: set[int] = set()
    for table in PLAYER_ID_SINGLE_TABLES:
        if table in tables:
            rows = con.execute(f'SELECT DISTINCT player_id FROM "{table}" WHERE player_id IS NOT NULL')
            ids.update(int(pid) for (pid,) in rows)
    if "feedback_events" in tables:
        ids.update(_collect_feedback_player_ids(con))
    return sorted(ids)


def _install_temp_map(con: sqlite3.Connection, name: str, old_type: str, new_type: str, pairs: Iterable[tuple]) -> None:
    con.execute(f"DROP TABLE IF EXISTS {name}")
    con.execute(f"CREATE TEMP TABLE {name} (old_v {old_type} PRIMARY KEY, new_v {new_type} NOT NULL)")
    con.executemany(f"INSERT INTO {name} (old_v, new_v) VALUES (?, ?)", pairs)


def _remap_feedback_events(con: sqlite3.Connection, seed: int) -> int:
    con.execute(
        "UPDATE feedback_events "
        "SET player_id = (SELECT new_v FROM _tmp_player_map WHERE old_v = feedback_events.player_id), "
        "    for_player_id = (SELECT new_v FROM _tmp_player_map WHERE old_v = feedback_events.for_player_id)"
    )
    rec_ids = [
        r[0] for r in con.execute(
            "SELECT DISTINCT recommendation_id FROM feedback_events WHERE recommendation_id IS NOT NULL ORDER BY recommendation_id"
        )
    ]
    random.Random(seed + 1).shuffle(rec_ids)
    _install_temp_map(con, "_tmp_rec_map", "TEXT", "TEXT", ((old, f"rec_{i}") for i, old in enumerate(rec_ids, 1)))
    con.execute(
        "UPDATE feedback_events SET recommendation_id = (SELECT new_v FROM _tmp_rec_map WHERE old_v = feedback_events.recommendation_id)"
    )
    con.execute("DROP TABLE _tmp_rec_map")
    return len(rec_ids)


def _verify_clean(con: sqlite3.Connection, tables: set[str]) -> int:
    for table in PURGE_TABLES:
        if table in tables and con.execute(f'SELECT COUNT(*) FROM "{table}"').fetchone()[0] != 0:
            raise RuntimeError(f"Sensitive table '{table}' is not empty after censoring.")
    integrity = con.execute("PRAGMA integrity_check").fetchone()[0]
    if integrity != "ok":
        raise RuntimeError(f"SQLite integrity check failed: {integrity}")
    return int(con.execute("PRAGMA freelist_count").fetchone()[0])


def _remap_ids(con: sqlite3.Connection, tables: set[str], seed: int) -> tuple[int, int, int]:
    player_ids = _collect_distinct_player_ids(con, tables)
    shuffled = list(player_ids)
    random.Random(seed).shuffle(shuffled)
    offset = (max(player_ids) if player_ids else 0) + len(player_ids) + 10
    _install_temp_map(con, "_tmp_player_map", "INTEGER", "INTEGER", ((real, i) for i, real in enumerate(shuffled, 1)))

    for table in PLAYER_ID_SINGLE_TABLES:
        if table in tables:
            con.execute(f'UPDATE "{table}" SET player_id = -player_id - ?', (offset,))
            con.execute(
                f'UPDATE "{table}" SET player_id = (SELECT new_v FROM _tmp_player_map WHERE old_v = -"{table}".player_id - ?)',
                (offset,),
            )

    rec_count = _remap_feedback_events(con, seed) if "feedback_events" in tables else 0
    score_rows = con.execute("SELECT rowid FROM scores ORDER BY rowid").fetchall() if "scores" in tables else []
    if score_rows:
        con.executemany("UPDATE scores SET score_id = ? WHERE rowid = ?", ((f"s_{i}", r[0]) for i, r in enumerate(score_rows, 1)))
    con.execute("DROP TABLE IF EXISTS _tmp_player_map")
    return len(player_ids), len(score_rows), rec_count


def censor_database(input_path: Path, output_path: Path, *, seed: int = DEFAULT_SEED, overwrite: bool = False) -> CensorReport:
    """Copy ``input_path`` to ``output_path``, purge secrets/PII, pseudonymize IDs, and VACUUM."""
    src, dst = input_path.resolve(), output_path.resolve()
    if not src.exists():
        raise FileNotFoundError(f"Input database does not exist: {src}")
    if src == dst:
        raise ValueError("Choose a separate output path rather than censoring in place.")
    if dst.exists() and not overwrite:
        raise FileExistsError(f"Output database already exists (pass --overwrite to replace): {dst}")

    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)

    con = sqlite3.connect(dst)
    try:
        con.execute("PRAGMA foreign_keys = OFF")
        tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}
        purged = {}
        for table in PURGE_TABLES:
            if table in tables:
                purged[table] = int(con.execute(f'SELECT COUNT(*) FROM "{table}"').fetchone()[0])
                con.execute(f'DELETE FROM "{table}"')

        n_players, n_scores, n_recs = _remap_ids(con, tables, seed)
        con.commit()
        con.execute("VACUUM")
        con.execute("PRAGMA foreign_keys = ON")
        freelist = _verify_clean(con, tables)
    finally:
        con.close()

    return CensorReport(purged, n_players, n_scores, n_recs, freelist)


def _prompt_int(label: str, default: int, input_fn: Callable[[str], str]) -> int:
    while True:
        raw = input_fn(f"{label} [{default}]: ").strip()
        if not raw:
            return default
        try:
            return int(raw)
        except ValueError:
            print(f"Invalid integer '{raw}'; please enter a whole number.")


def _prompt_bool(label: str, default: bool, input_fn: Callable[[str], str]) -> bool:
    hint = "Y/n" if default else "y/N"
    while True:
        raw = input_fn(f"{label} [{hint}]: ").strip().lower()
        if not raw:
            return default
        if raw in ("y", "yes"):
            return True
        if raw in ("n", "no"):
            return False
        print("Please answer y or n.")


def prompt_config(input_fn: Callable[[str], str] = input) -> CensorConfig:
    """Prompt interactively for censoring parameters, using defaults on blank input."""
    default_in = DEFAULT_INPUT_DB if DEFAULT_INPUT_DB.is_file() else FALLBACK_INPUT_DB
    input_path = Path(input_fn(f"Source app.db path [{default_in}]: ").strip() or str(default_in))
    output_path = Path(input_fn(f"Output sanitized DB path [{DEFAULT_OUTPUT_DB}]: ").strip() or str(DEFAULT_OUTPUT_DB))
    seed = _prompt_int("Pseudonymization shuffle seed", DEFAULT_SEED, input_fn)
    overwrite = _prompt_bool(f"Output '{output_path}' already exists. Overwrite?", False, input_fn) if output_path.exists() else False
    return CensorConfig(input_path, output_path, seed, overwrite)


def _parse_args(argv: list[str]) -> CensorConfig:
    parser = argparse.ArgumentParser(description="Sanitize a production recommendosu app.db for public analysis.")
    parser.add_argument("--input", type=Path, required=True, help="Source app.db path (read-only).")
    parser.add_argument("--output", type=Path, required=True, help="Destination path for the sanitized copy.")
    parser.add_argument("--seed", type=int, default=DEFAULT_SEED, help="Shuffle seed for ID pseudonymization.")
    parser.add_argument("--overwrite", action="store_true", help="Overwrite --output if it already exists.")
    ns = parser.parse_args(argv)
    return CensorConfig(ns.input, ns.output, ns.seed, ns.overwrite)


def main(argv: Iterable[str] | None = None, *, input_fn: Callable[[str], str] = input) -> int:
    arg_list = list(sys.argv[1:] if argv is None else argv)
    interactive = not arg_list
    cfg = _parse_args(arg_list) if arg_list else prompt_config(input_fn)
    if interactive and cfg.output_path.exists() and not cfg.overwrite:
        print(f"Aborted: '{cfg.output_path}' already exists.")
        return 1
    report = censor_database(cfg.input_path, cfg.output_path, seed=cfg.seed, overwrite=cfg.overwrite)
    purged = ", ".join(f"{k}={v}" for k, v in sorted(report.purged_rows.items())) or "none"
    print(f"Sanitized database written to: {cfg.output_path}")
    print(f"  Purged tables: {purged}")
    print(f"  Pseudonymized: {report.unique_players} players, {report.scores_remapped:,} score_ids, {report.recommendations_remapped:,} recommendation_ids")
    print(f"  Post-VACUUM freelist pages: {report.freelist_pages}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
