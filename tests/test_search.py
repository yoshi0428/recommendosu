"""Tests for approximate string search over cached recommendation results."""

import sqlite3

import numpy as np
import pytest

from beatmap_recommender import result_cache
from beatmap_recommender.content_similarity.core_modules.variant_table import (
    VariantRows,
    VariantTable,
)
from beatmap_recommender.search import (
    damerau_within,
    filter_recommendations,
)


SAMPLE_MAPS = [
    # (beatmap_id, artist, title, version, creator, final_score)
    ("1", "GALNERYUS", "Raise My Sword", "A Thousand Flames", "Sotarks", 0.99),
    ("2", "Camellia", "Exit This Earth's Atomosphere", "Evolution", "ProfessionalBox", 0.95),
    ("3", "xi", "FREEDOM DiVE", "FOUR DIMENSIONS", "Nakagawa-Kanon", 0.91),
    ("4", "Foreground Eclipse", "Songs Compilation", "I Won't Say Farewell", "Seni", 0.88),
    ("5", "t+pazolite", "Oshama Scramble!", "Insane", "Sotarks", 0.84),
    ("6", "Ho-kago Tea Time", "GO! GO! MANIAC (K-ON!!)", "Relaxing Hard", "Monstrata", 0.80),
    ("7", "Frédéric Chopin", "Étude Op. 10, No. 4", "Extreme", "Kroytz", 0.75),
    ("8", "黒うさP", "千本桜", "桜花", "Lasse", 0.70),
]


def _make_dict_rows():
    return [
        {
            "variant_id": int(bid),
            "beatmap_id": bid,
            "artist": artist,
            "title": title,
            "version": version,
            "creator": creator,
            "final_score": score,
        }
        for bid, artist, title, version, creator, score in SAMPLE_MAPS
    ]


def _make_variant_rows():
    """Build a real VariantTable + VariantRows in memory with the same sample maps."""
    conn = sqlite3.connect(":memory:")
    conn.executescript(
        """
        CREATE TABLE beatmaps (
            beatmap_id TEXT PRIMARY KEY,
            title TEXT,
            artist TEXT,
            creator TEXT,
            version TEXT
        );
        CREATE TABLE beatmap_variants (
            variant_id INTEGER PRIMARY KEY,
            beatmap_id TEXT NOT NULL,
            beatmapset_id TEXT,
            mods TEXT NOT NULL,
            year INTEGER NOT NULL DEFAULT 2020,
            status TEXT NOT NULL,
            hp_drain REAL NOT NULL,
            circle_size REAL NOT NULL,
            od REAL NOT NULL,
            ar REAL NOT NULL,
            star_rating REAL NOT NULL,
            max_combo INTEGER,
            bpm REAL,
            length_seconds REAL NOT NULL,
            object_count INTEGER NOT NULL,
            pp REAL,
            pp_aim REAL,
            pp_speed REAL,
            pp_acc REAL,
            pp_flashlight REAL
        );
        CREATE TABLE variant_predictions (
            variant_id INTEGER PRIMARY KEY,
            nm1 REAL, nm2 REAL, nm3 REAL, nm4 REAL, nm5 REAL
        );
        """
    )

    for bid, artist, title, version, creator, _ in SAMPLE_MAPS:
        conn.execute(
            "INSERT INTO beatmaps VALUES (?, ?, ?, ?, ?)",
            (bid, title, artist, creator, version),
        )
        conn.execute(
            "INSERT INTO beatmap_variants VALUES (?, ?, 'set', 'NM', 2020, 'ranked', 5, 4, 8, 9, 6.0, 1000, 180, 120, 500, 300, 100, 100, 100, 0)",
            (int(bid), bid),
        )

    table = VariantTable.load(conn)
    conn.close()

    # Keep the exact rank order of SAMPLE_MAPS.
    scores = np.array([row[5] for row in SAMPLE_MAPS], dtype=np.float64)
    return VariantRows(
        table,
        np.arange(len(SAMPLE_MAPS), dtype=np.int64),
        extra_columns={"final_score": scores},
        with_metadata=True,
    )


@pytest.mark.parametrize(
    ("a", "b", "max_dist", "expected"),
    [
        ("sword", "sword", 0, True),
        ("sword", "swrd", 1, True),       # deletion
        ("camelia", "camellia", 1, True),  # insertion
        ("ralse", "raise", 1, True),       # substitution
        ("dvie", "dive", 1, True),         # transposition
        ("dvie", "dive", 0, False),
        ("galneryus", "galnryuz", 2, True),
        ("galneryus", "abcdefghi", 2, False),
    ],
)
def test_damerau_within(a, b, max_dist, expected):
    assert damerau_within(a, b, max_dist) is expected


@pytest.mark.parametrize("use_variant_rows", [False, True])
@pytest.mark.parametrize(
    ("query", "expected_ids"),
    [
        # Blank query returns everything unchanged in rank order.
        ("   ", ["1", "2", "3", "4", "5", "6", "7", "8"]),
        # Exact & case-insensitive matches across all four fields.
        ("galneryus", ["1"]),
        ("evolution", ["2"]),
        ("sotarks", ["1", "5"]),  # preserves rank order: #1 before #5
        # Typos: substitution, deletion, insertion, transposition.
        ("ralse my swrd", ["1"]),
        ("camelia", ["2"]),
        ("freedm dvie", ["3"]),
        ("forground eclip", ["4"]),
        # Cross-field, out-of-order tokens.
        ("sotarks galneryus", ["1"]),
        ("professionalbox evolution", ["2"]),
        # Internal punctuation preserved (does not split into 'k' and 'on').
        ("k-on", ["6"]),
        ("t+pazolite", ["5"]),
        ("t+pazolte", ["5"]),
        # Spaceless fallback.
        ("freedomdive", ["3"]),
        # Diacritic folding and non-Latin scripts.
        ("etude chopin", ["7"]),
        ("千本桜", ["8"]),
        # Short token matches prefix ('xi'), not substring inside 'Relaxing'.
        ("xi", ["3"]),
        # Non-matching query returns empty.
        ("zzznosuchmapzzz", []),
    ],
)
def test_filter_recommendations_matches_both_backends(use_variant_rows, query, expected_ids):
    rows = _make_variant_rows() if use_variant_rows else _make_dict_rows()

    matched, positions = filter_recommendations(rows, query)

    assert [row["beatmap_id"] for row in matched] == expected_ids
    if query.strip():
        expected_positions = [int(bid) - 1 for bid in expected_ids]
        assert list(positions) == expected_positions
    else:
        assert positions is None


def test_result_cache_search_pages_and_caches_filtered_result(monkeypatch):
    monkeypatch.setattr(result_cache, "_results", {})
    rows = _make_variant_rows()
    result_cache.store_result("rec-1", player_id=42, recommendations=rows)

    # First page of a search across rank #0 and #4 ("sotarks").
    first = result_cache.search_result_page("rec-1", player_id=42, query="sotarks", offset=0, limit=1)
    assert first is not None
    total, page, positions = first
    assert total == 2
    assert [r["beatmap_id"] for r in page] == ["1"]
    assert positions == [0]

    # Second page reuses the cached filtered result.
    second = result_cache.search_result_page("rec-1", player_id=42, query="sotarks", offset=1, limit=1)
    assert second is not None
    total2, page2, positions2 = second
    assert total2 == 2
    assert [r["beatmap_id"] for r in page2] == ["5"]
    assert positions2 == [4]

    # Switching query replaces the cached search.
    other = result_cache.search_result_page("rec-1", player_id=42, query="camelia", offset=0, limit=10)
    assert other is not None
    total3, page3, positions3 = other
    assert total3 == 1
    assert [r["beatmap_id"] for r in page3] == ["2"]
    assert positions3 == [1]

    # Another player cannot search this result.
    assert result_cache.search_result_page("rec-1", player_id=999, query="sotarks", offset=0, limit=10) is None
