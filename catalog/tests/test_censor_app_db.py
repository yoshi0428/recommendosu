from __future__ import annotations

from pathlib import Path
import sqlite3

import pytest

from catalog.censor_app_db import PURGE_TABLES, censor_database, main

SCHEMA_SQL = """
CREATE TABLE sessions (session_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, created_at REAL NOT NULL, expires_at REAL NOT NULL);
CREATE TABLE oauth_tokens (session_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, access_token TEXT NOT NULL, refresh_token TEXT NOT NULL, expires_at REAL NOT NULL, created_at REAL NOT NULL, updated_at REAL NOT NULL);
CREATE TABLE oauth_states (state TEXT PRIMARY KEY, created_at REAL NOT NULL);
CREATE TABLE discord_links (discord_user_id INTEGER PRIMARY KEY, player_id INTEGER NOT NULL, username TEXT NOT NULL, linked_at TEXT NOT NULL);
CREATE TABLE discord_presets (discord_user_id INTEGER NOT NULL, name_key TEXT NOT NULL, name TEXT NOT NULL, settings_json TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, PRIMARY KEY (discord_user_id, name_key)) WITHOUT ROWID;
CREATE TABLE player_presets (player_id INTEGER NOT NULL, name_key TEXT NOT NULL, name TEXT NOT NULL, settings_json TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, PRIMARY KEY (player_id, name_key)) WITHOUT ROWID;
CREATE TABLE dismissed_beatmaps (player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, dismissed_at TEXT NOT NULL, PRIMARY KEY (player_id, beatmap_id)) WITHOUT ROWID;
CREATE TABLE played_beatmaps (player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, play_count INTEGER NOT NULL, PRIMARY KEY (player_id, beatmap_id)) WITHOUT ROWID;
CREATE TABLE played_beatmaps_sync (player_id INTEGER PRIMARY KEY, synced_at TEXT NOT NULL, beatmap_count INTEGER NOT NULL);
CREATE TABLE scores (score_id TEXT PRIMARY KEY, player_id INTEGER NOT NULL, beatmap_id TEXT NOT NULL, status TEXT, score INTEGER, max_combo INTEGER, accuracy REAL, pp REAL, rank TEXT, mods TEXT, created_at TEXT, source TEXT);
CREATE TABLE feedback_events (event_id INTEGER PRIMARY KEY, created_at REAL NOT NULL, event_type TEXT NOT NULL, player_id INTEGER NOT NULL, for_player_id INTEGER NOT NULL, recommendation_id TEXT NOT NULL, position INTEGER NOT NULL, beatmap_id TEXT NOT NULL, variant_id INTEGER NOT NULL, mods TEXT NOT NULL, final_score REAL, played_at REAL, played_mods TEXT, played_rank TEXT, checked_at REAL);
"""


def _create_sample_app_db(path: Path) -> None:
    con = sqlite3.connect(path)
    con.executescript(SCHEMA_SQL)
    con.execute("INSERT INTO sessions VALUES ('SECRET_SESSION_ABC', 10961031, 100.0, 200.0)")
    con.execute("INSERT INTO oauth_tokens VALUES ('SECRET_SESSION_ABC', 10961031, 'SECRET_ACCESS_TOKEN_XYZ', 'SECRET_REFRESH_TOKEN_999', 200.0, 100.0, 100.0)")
    con.execute("INSERT INTO oauth_states VALUES ('SECRET_OAUTH_STATE', 100.0)")
    con.execute("INSERT INTO discord_links VALUES (987654321, 10961031, 'secret_discord_user', '2026-12-01T00:00:00Z')")
    con.execute("INSERT INTO player_presets VALUES (10961031, 'secret', 'My Secret Preset', '{}', '2026-12-01', '2026-12-01')")
    con.execute("INSERT INTO dismissed_beatmaps VALUES (10961031, '42', '2026-12-01T00:00:00Z')")
    con.execute("INSERT INTO played_beatmaps VALUES (10961031, '100', 5), (2, '200', 3)")
    con.execute("INSERT INTO played_beatmaps_sync VALUES (10961031, '2026-12-01', 1), (2, '2026-12-01', 1)")
    con.execute("INSERT INTO scores VALUES ('real_score_9991', 10961031, '100', 'ranked', 1000000, 500, 0.99, 320.5, 'S', 'HD', '2026-12-01T00:00:00Z', 'top')")
    con.execute("INSERT INTO scores VALUES ('real_score_9992', 2, '200', 'ranked', 900000, 400, 0.98, 250.0, 'A', 'NM', '2026-12-02T00:00:00Z', 'top')")
    con.execute("INSERT INTO feedback_events VALUES (1, 1700000000.0, 'open', 10961031, 10961031, 'uuid-session-1', 0, '100', 11, 'HD', 0.88, 1700000100.0, 'HD', 'S', 1700080000.0)")
    con.execute("INSERT INTO feedback_events VALUES (2, 1700000005.0, 'open', 10961031, 2, 'uuid-session-1', 2, '200', 22, 'NM', 0.81, NULL, NULL, NULL, 1700080000.0)")
    con.commit()
    con.close()


def test_censor_database_purges_secrets_and_preserves_joins(tmp_path: Path) -> None:
    src, dst = tmp_path / "app.vps.db", tmp_path / "app.public.db"
    _create_sample_app_db(src)

    report = censor_database(src, dst, seed=42)
    assert (report.unique_players, report.scores_remapped, report.recommendations_remapped, report.freelist_pages) == (2, 2, 1, 0)
    assert report.purged_rows["oauth_tokens"] == 1
    assert report.purged_rows["sessions"] == 1
    assert report.purged_rows["discord_links"] == 1

    raw_bytes = dst.read_bytes()
    for secret in (
        b"SECRET_ACCESS_TOKEN_XYZ", b"SECRET_REFRESH_TOKEN_999", b"SECRET_SESSION_ABC",
        b"SECRET_OAUTH_STATE", b"secret_discord_user", b"My Secret Preset",
        b"real_score_9991", b"uuid-session-1",
    ):
        assert secret not in raw_bytes

    con = sqlite3.connect(dst)
    try:
        for tbl in PURGE_TABLES:
            assert con.execute(f'SELECT COUNT(*) FROM "{tbl}"').fetchone()[0] == 0
        assert {r[0] for r in con.execute("SELECT player_id FROM scores")} == {1, 2}
        assert {r[0] for r in con.execute("SELECT score_id FROM scores")} == {"s_1", "s_2"}

        row1 = con.execute("SELECT player_id, for_player_id, recommendation_id FROM feedback_events WHERE event_id = 1").fetchone()
        row2 = con.execute("SELECT player_id, for_player_id, recommendation_id FROM feedback_events WHERE event_id = 2").fetchone()
        assert row1[0] == row1[1]
        assert row2[0] == row1[0]
        assert row2[1] != row2[0]
        assert row1[2] == row2[2] == "rec_1"
        assert con.execute("SELECT player_id FROM scores WHERE beatmap_id = '100'").fetchone()[0] == row1[0]
        assert con.execute("SELECT player_id FROM played_beatmaps WHERE beatmap_id = '100'").fetchone()[0] == row1[0]
        assert con.execute("SELECT player_id FROM dismissed_beatmaps WHERE beatmap_id = '42'").fetchone()[0] == row1[0]
    finally:
        con.close()


def test_censor_database_guards_against_accidental_overwrite(tmp_path: Path) -> None:
    src, dst = tmp_path / "app.db", tmp_path / "out.db"
    _create_sample_app_db(src)

    with pytest.raises(ValueError):
        censor_database(src, src)
    assert main(["--input", str(src), "--output", str(dst)]) == 0
    with pytest.raises(FileExistsError):
        censor_database(src, dst)
    assert main(["--input", str(src), "--output", str(dst), "--overwrite"]) == 0


def test_interactive_prompt_flow(tmp_path: Path) -> None:
    src, dst = tmp_path / "app.vps.db", tmp_path / "app.public.db"
    _create_sample_app_db(src)

    answers = iter([str(src), str(dst), "bad_int", "99"])
    assert main([], input_fn=lambda _: next(answers)) == 0
    assert dst.is_file()

    decline = iter([str(src), str(dst), "", "n"])
    assert main([], input_fn=lambda _: next(decline)) == 1

    overwrite = iter([str(src), str(dst), "", "maybe", "y"])
    assert main([], input_fn=lambda _: next(overwrite)) == 0
