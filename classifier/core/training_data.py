"""
Tournament slot definitions and label loader for a classifier database
(built by classifier/db_setup/populate.py).
"""

from collections import defaultdict

# Tournament label (a tournament_predictions column, named after a data/<SLOT>/
# folder) -> the variant that the slot uses, in the order of the label sets.
# The freemod and tiebreaker slots are labels on the NM variant.
TOURNAMENT_MODS = {
    **{f"nm{i}": "NM" for i in range(1, 9)},
    **{f"dt{i}": "DT" for i in range(1, 6)},
    **{f"hr{i}": "HR" for i in range(1, 5)},
    **{f"hd{i}": "HD" for i in range(1, 5)},
    **{f"fm{i}": "NM" for i in range(1, 5)},
    "tb": "NM",
    # The columns of databases from before the osu!collector slots (curated_collection.db).
    "dt2_and_dt3": "DT",
    "tiebreaker": "NM",
}


def get_tournament_label_sets(cursor):
    """
    Return str(beatmap_id) -> all tournament labels of the map across its
    variants, in TOURNAMENT_MODS order.

        {"123": ("nm1",), "456": ("nm3", "nm4"), "789": ("nm1", "hd2")}
    """
    existing = {row[1] for row in cursor.execute("PRAGMA table_info(tournament_predictions)")}
    columns = [column for column in TOURNAMENT_MODS if column in existing]
    cursor.execute(
        f"""
        SELECT
            bv.beatmap_id,
            {", ".join(f"tp.{column}" for column in columns)}
        FROM beatmap_variants bv
        JOIN tournament_predictions tp
            ON tp.variant_id = bv.variant_id
        """
    )

    found = defaultdict(set)
    for beatmap_id, *predictions in cursor.fetchall():
        bid = str(beatmap_id)
        for column, prediction in zip(columns, predictions):
            if prediction == 1:
                found[bid].add(column)

    return {bid: tuple(c for c in columns if c in labels) for bid, labels in found.items()}
