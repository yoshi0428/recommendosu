"""
The beatmap_variants table, kept as numpy columns. Thus the candidate filter
and the ranking do not make a Python object for each row.

The worst request (no star limits, all mods) selects about 3 million
variants. To read them from SQLite as tuples and change them into dicts took
longer than to rank them. A cached result of 3 million dicts used about 6GB.
Thus the table loads one time, the filters are numpy masks, and only the rows
of the page that the frontend asks for become dicts (see VariantRows).

Only the table of the recommender database (DB_PATH) is cached. The
recommender writes only to scores, never to beatmap_variants or beatmaps.
Any other connection, such as a test database, gets a new table on each call.
"""

import ctypes
import json
import logging
import os
import pickle
import re
import shutil
import threading
import time
from collections.abc import Sequence
from pathlib import Path

import numpy as np

from beatmap_recommender import database

logger = logging.getLogger(__name__)

# Bump when the on-disk columnar cache format or column definitions change.
CACHE_VERSION = 1

# The columns of each variant dict, in the order that get_candidate_variants()
# always used.
VARIANT_COLUMNS = (
    "variant_id",
    "beatmap_id",
    "beatmapset_id",
    "mods",
    "hp_drain",
    "circle_size",
    "od",
    "ar",
    "star_rating",
    "max_combo",
    "bpm",
    "length_seconds",
    "object_count",
    "pp",
    "pp_aim",
    "pp_speed",
    "pp_acc",
    "pp_flashlight",
    "status",
)

# Columns that the filters use, but that are not in the variant dicts.
FILTER_ONLY_COLUMNS = ("year",)

TEXT_COLUMNS = ("beatmap_id", "beatmapset_id", "mods", "status")

METADATA_FIELDS = ("title", "artist", "creator", "version")

# The variant_predictions columns: the NM1-NM5 probabilities from the classifier.
PREDICTION_COLUMNS = ("nm1", "nm2", "nm3", "nm4", "nm5")

# The number of rows that each fetchmany() reads from SQLite during the load.
LOAD_CHUNK_SIZE = 65_536

# The number of rows that iteration over a VariantRows builds at a time.
ITERATION_CHUNK_SIZE = 10_000

# (database path, table) of the cached table.
_shared_table = None
_shared_table_lock = threading.Lock()


def cache_dir_for(db_path: Path) -> Path:
    """Return the sidecar columnar cache directory for a catalog database file."""
    resolved = Path(db_path).resolve()
    return resolved.parent / f"{resolved.name}.cache"


def _db_fingerprint(db_path: Path) -> dict:
    """Return the cache validation fingerprint for an immutable catalog DB file."""
    stat = Path(db_path).resolve().stat()
    return {
        "version": CACHE_VERSION,
        "db_size": stat.st_size,
        "db_mtime_ns": stat.st_mtime_ns,
        "db_ino": stat.st_ino,
        "variant_columns": list(VARIANT_COLUMNS),
        "filter_only_columns": list(FILTER_ONLY_COLUMNS),
        "text_columns": list(TEXT_COLUMNS),
        "metadata_fields": list(METADATA_FIELDS),
        "prediction_columns": list(PREDICTION_COLUMNS),
    }


def _cache_enabled() -> bool:
    return os.getenv("VARIANT_TABLE_CACHE", "1") != "0"


def get_variant_table(conn):
    """Return the variant table for conn. The table of the recommender database (DB_PATH) is cached."""
    global _shared_table

    if not database.is_db_path(conn):
        return VariantTable.load(conn)

    path = Path(database.DB_PATH).resolve()

    with _shared_table_lock:
        if _shared_table is not None and _shared_table[0] == path:
            return _shared_table[1]

        table = None
        if _cache_enabled():
            table = VariantTable.load_cache(path)

        if table is None:
            table = VariantTable.load(conn)
            if _cache_enabled():
                table.search_index()
                table.save_cache(path)

        _shared_table = (path, table)
        return table


def load_variant_table():
    """Build (or load from disk cache) the shared table and search index at startup."""
    conn = database.connect_db(read_only=True)

    try:
        table = get_variant_table(conn)
        table.search_index()
    finally:
        conn.close()

    if not table.loaded_from_cache:
        _release_freed_memory()


def _release_freed_memory():
    """
    Give back to the OS the memory that the table build freed (about 440MB).

    The load reads each row as Python objects. These objects are freed when
    they are in numpy arrays, but glibc keeps the freed memory in its heap.
    With MALLOC_ARENA_MAX=1 (see the Dockerfile), the memory stays there for
    the life of the process. Systems without glibc (for example, macOS) skip
    this step.
    """
    try:
        libc = ctypes.CDLL("libc.so.6")
        libc.malloc_trim(0)
    except (OSError, AttributeError):
        pass


def _numeric_array(values):
    """Return an int64 or float64 array if all the values have that Python type. If not, return an object array."""
    array = np.array(values)

    if array.dtype == np.int64:
        return array

    # A mix of ints and floats also becomes float64. That would change the ints into floats.
    if array.dtype == np.float64 and not any(type(value) is int for value in values):
        return array

    return np.array(values, dtype=object)


def _concatenate(chunks):
    """Join the chunks of one column. If the chunks have different dtypes, use an object array."""
    if len({chunk.dtype for chunk in chunks}) > 1:
        # astype(object) changes numpy ints and floats back into Python ints and floats.
        chunks = [chunk.astype(object) for chunk in chunks]

    return np.concatenate(chunks) if chunks else np.empty(0, dtype=np.int64)


def _float_array(column):
    """Return the column as float64. A value that is not a number (NULL or text) becomes NaN."""
    if column.dtype != object:
        return column.astype(np.float64, copy=False)

    return np.array(
        [value if type(value) in (int, float) else np.nan for value in column],
        dtype=np.float64,
    )


def sql_like(pattern, value):
    """Do the SQLite `value LIKE pattern`: % and _ are wildcards, and ASCII case does not matter."""
    if value is None:
        return None

    regex = "".join(
        ".*" if char == "%" else "." if char == "_" else re.escape(char)
        for char in pattern
    )
    return re.fullmatch(regex, value, flags=re.IGNORECASE | re.DOTALL) is not None


class VariantTable:
    """
    All the rows of beatmap_variants, in rowid order (the order of a full
    table scan), plus the metadata of each beatmap from the beatmaps table.

    A numeric column is an int64 or float64 array if all its values have that
    type. Thus the values come back as the same Python ints and floats that
    SQLite returned. A text column is stored as codes into a list of its
    distinct values. Other columns (with NULLs or mixed types) are object arrays.

    nm_predictions holds the classifier probabilities of the NM variant of each
    beatmap, indexed by beatmap_id code. It is a [beatmaps, 5] float64 array,
    with 0.0 for NULL. has_nm_prediction marks the beatmaps that have a row.
    """

    def __init__(
        self,
        columns,
        categories,
        float_columns,
        metadata,
        nm_predictions,
        has_nm_prediction,
        has_complete_nm_prediction=None,
        nm_row_by_beatmap_code=None,
        loaded_from_cache=False,
    ):
        self.columns = columns
        self.categories = categories
        # The numeric columns as float64 with NaN for NULL, for the filters.
        # An int64 column has no NULLs, so it stays int64. float_column() changes it.
        self.float_columns = float_columns
        # The metadata arrays, indexed by beatmap_id code.
        self.metadata = metadata
        self.nm_predictions = nm_predictions
        self.has_nm_prediction = has_nm_prediction
        self.has_complete_nm_prediction = (
            has_nm_prediction if has_complete_nm_prediction is None else has_complete_nm_prediction
        )
        self.beatmap_codes = {beatmap_id: code for code, beatmap_id in enumerate(categories["beatmap_id"])}
        self.nm_row_by_beatmap_code = (
            self._build_nm_row_index() if nm_row_by_beatmap_code is None else nm_row_by_beatmap_code
        )
        self.row_count = len(columns["variant_id"])
        self.loaded_from_cache = loaded_from_cache
        self._search_index = None
        self._search_index_lock = threading.Lock()

    def _build_nm_row_index(self) -> np.ndarray:
        """Map beatmap_id code -> row index of its NM variant (-1 if none)."""
        nm_rows_by_code = np.full(len(self.categories["beatmap_id"]), -1, dtype=np.int32)
        mods_categories = self.categories["mods"]
        if "NM" in mods_categories:
            nm_mod_code = mods_categories.index("NM")
            nm_rows = np.flatnonzero(self.columns["mods"] == nm_mod_code)
            nm_rows_by_code[self.columns["beatmap_id"][nm_rows]] = nm_rows
        return nm_rows_by_code

    def search_index(self):
        """Return the cached BeatmapSearchIndex for this table, building it on first use."""
        if self._search_index is None:
            with self._search_index_lock:
                if self._search_index is None:
                    from beatmap_recommender.search import BeatmapSearchIndex

                    self._search_index = BeatmapSearchIndex(self.metadata)

        return self._search_index

    def save_cache(self, db_path: Path) -> bool:
        """
        Atomically persist this VariantTable (and its BeatmapSearchIndex, if built)
        into a sidecar cache directory next to db_path.

        Returns True on success, False if writing failed (e.g. read-only mount).
        """
        start = time.perf_counter()
        target = cache_dir_for(db_path)
        tmp_dir = target.with_name(f"{target.name}.tmp.{os.getpid()}.{threading.get_ident()}")
        old_dir = target.with_name(f"{target.name}.old.{os.getpid()}.{threading.get_ident()}")

        try:
            fingerprint = _db_fingerprint(db_path)
            tmp_dir.mkdir(parents=True, exist_ok=True)

            object_columns = {}
            for name, col in self.columns.items():
                if col.dtype == object:
                    object_columns[name] = col.tolist()
                else:
                    np.save(tmp_dir / f"col_{name}.npy", col)

            np.save(tmp_dir / "nm_predictions.npy", self.nm_predictions)
            np.save(tmp_dir / "has_nm_prediction.npy", self.has_nm_prediction)
            np.save(tmp_dir / "has_complete_nm_prediction.npy", self.has_complete_nm_prediction)
            np.save(tmp_dir / "nm_row_by_beatmap_code.npy", self.nm_row_by_beatmap_code)

            metadata_lists = {field: self.metadata[field].tolist() for field in METADATA_FIELDS}
            with open(tmp_dir / "table_meta.pkl", "wb") as f:
                pickle.dump((self.categories, metadata_lists, object_columns), f, protocol=pickle.HIGHEST_PROTOCOL)

            has_search = self._search_index is not None
            if has_search:
                self._search_index.save_cache(tmp_dir)

            fingerprint["has_search_index"] = has_search
            with open(tmp_dir / "meta.json", "w", encoding="utf-8") as f:
                json.dump(fingerprint, f)

            # Atomic directory swap on POSIX filesystems.
            if target.exists():
                if old_dir.exists():
                    shutil.rmtree(old_dir, ignore_errors=True)
                os.replace(target, old_dir)
            os.replace(tmp_dir, target)
            if old_dir.exists():
                shutil.rmtree(old_dir, ignore_errors=True)

            logger.info("Saved variant table cache to %s: %.2fs", target, time.perf_counter() - start)
            return True
        except OSError as exc:
            logger.warning("Could not write variant table cache %s: %s", target, exc)
            shutil.rmtree(tmp_dir, ignore_errors=True)
            return False

    @classmethod
    def load_cache(cls, db_path: Path) -> "VariantTable | None":
        """Load a previously saved VariantTable from db_path's sidecar cache if still valid."""
        target = cache_dir_for(db_path)
        meta_file = target / "meta.json"
        if not meta_file.is_file():
            return None

        start = time.perf_counter()
        try:
            expected = _db_fingerprint(db_path)
            with open(meta_file, "r", encoding="utf-8") as f:
                saved = json.load(f)

            for key, value in expected.items():
                if saved.get(key) != value:
                    logger.info("Variant table cache invalidated (%s changed); rebuilding.", key)
                    return None

            with open(target / "table_meta.pkl", "rb") as f:
                categories, metadata_lists, object_columns = pickle.load(f)

            names = VARIANT_COLUMNS + FILTER_ONLY_COLUMNS
            columns = {}
            for name in names:
                if name in object_columns:
                    columns[name] = np.array(object_columns[name], dtype=object)
                else:
                    columns[name] = np.load(target / f"col_{name}.npy", mmap_mode="r")

            float_columns = {
                name: columns[name] if columns[name].dtype != object else _float_array(columns[name])
                for name in names
                if name not in TEXT_COLUMNS
            }
            metadata = {field: np.array(metadata_lists[field], dtype=object) for field in METADATA_FIELDS}
            nm_predictions = np.load(target / "nm_predictions.npy", mmap_mode="r")
            has_nm_prediction = np.load(target / "has_nm_prediction.npy", mmap_mode="r")
            has_complete_nm_prediction = np.load(target / "has_complete_nm_prediction.npy", mmap_mode="r")
            nm_row_by_beatmap_code = np.load(target / "nm_row_by_beatmap_code.npy", mmap_mode="r")

            table = cls(
                columns,
                categories,
                float_columns,
                metadata,
                nm_predictions,
                has_nm_prediction,
                has_complete_nm_prediction=has_complete_nm_prediction,
                nm_row_by_beatmap_code=nm_row_by_beatmap_code,
                loaded_from_cache=True,
            )

            if saved.get("has_search_index"):
                from beatmap_recommender.search import BeatmapSearchIndex

                table._search_index = BeatmapSearchIndex.load_cache(target)

            logger.info("Loaded %d variants from cache: %.2fs", table.row_count, time.perf_counter() - start)
            return table
        except Exception as exc:
            logger.warning("Failed to load variant table cache %s (%s); rebuilding from SQLite.", target, exc)
            return None

    @classmethod
    def load(cls, conn):
        """Read the full table from conn into numpy columns."""
        start = time.perf_counter()
        names = VARIANT_COLUMNS + FILTER_ONLY_COLUMNS
        selects = [f"CAST({name} AS TEXT)" if name == "beatmap_id" else name for name in names]

        # Do one scan in rowid order, and change it chunk by chunk. Thus the full
        # table never exists as Python objects at one time. ORDER BY rowid is
        # necessary: a query that needs only indexed columns can use index order.
        cursor = conn.execute(f"SELECT {', '.join(selects)} FROM beatmap_variants ORDER BY rowid")
        chunks = {name: [] for name in names}
        text_indexes = {name: {} for name in TEXT_COLUMNS}

        while rows := cursor.fetchmany(LOAD_CHUNK_SIZE):
            for name, values in zip(names, zip(*rows)):
                if name in TEXT_COLUMNS:
                    index = text_indexes[name]
                    chunks[name].append(
                        np.fromiter(
                            (index.setdefault(value, len(index)) for value in values),
                            dtype=np.int32,
                            count=len(values),
                        )
                    )
                else:
                    chunks[name].append(_numeric_array(values))

        columns = {name: _concatenate(chunks[name]) for name in names}
        categories = {name: list(text_indexes[name]) for name in TEXT_COLUMNS}

        # As in SQLite, a NULL (or text) never passes a numeric filter. An int64
        # column has no NULLs, so the code uses it directly, not as a float64
        # copy (about 23MB each). The comparisons give the same results.
        float_columns = {
            name: columns[name] if columns[name].dtype == np.int64 else _float_array(columns[name])
            for name in names
            if name not in TEXT_COLUMNS
        }

        beatmap_codes = {beatmap_id: code for code, beatmap_id in enumerate(categories["beatmap_id"])}
        metadata = {field: np.full(len(beatmap_codes), None, dtype=object) for field in METADATA_FIELDS}

        rows = conn.execute("SELECT CAST(beatmap_id AS TEXT), title, artist, creator, version FROM beatmaps")

        for beatmap_id, *fields in rows:
            code = beatmap_codes.get(beatmap_id)

            if code is not None:
                for field, value in zip(METADATA_FIELDS, fields):
                    metadata[field][code] = value

        nm_predictions = np.zeros((len(beatmap_codes), len(PREDICTION_COLUMNS)), dtype=np.float64)
        has_nm_prediction = np.zeros(len(beatmap_codes), dtype=bool)
        has_complete_nm_prediction = np.zeros(len(beatmap_codes), dtype=bool)

        rows = conn.execute(
            f"""
            SELECT CAST(bv.beatmap_id AS TEXT), {", ".join(f"vp.{name}" for name in PREDICTION_COLUMNS)}
            FROM beatmap_variants bv
            JOIN variant_predictions vp
                ON vp.variant_id = bv.variant_id
            WHERE bv.mods = 'NM'
            """
        )

        for beatmap_id, *probabilities in rows:
            code = beatmap_codes.get(beatmap_id)

            if code is not None:
                nm_predictions[code] = [0.0 if value is None else value for value in probabilities]
                has_nm_prediction[code] = True
                has_complete_nm_prediction[code] = all(value is not None for value in probabilities)

        table = cls(
            columns,
            categories,
            float_columns,
            metadata,
            nm_predictions,
            has_nm_prediction,
            has_complete_nm_prediction=has_complete_nm_prediction,
        )
        logger.info("Loaded %d variants into columns: %.2fs", table.row_count, time.perf_counter() - start)
        return table

    def category_mask(self, column, predicate):
        """
        Return a boolean mask over the distinct values of a text column, to use
        as mask[codes]. predicate follows SQL logic: None (NULL) counts as False.
        """
        return np.array([bool(predicate(value)) for value in self.categories[column]], dtype=bool)

    def codes_of(self, column, values):
        """Return the codes of the values in a text column. Skip the values that the column does not have."""
        index = self.beatmap_codes if column == "beatmap_id" else {
            value: code for code, value in enumerate(self.categories[column])
        }
        return np.array([index[value] for value in values if value in index], dtype=np.int64)


class VariantRows(Sequence):
    """
    A selection of table rows, in order, that reads as variant dicts.

    An index or a slice builds dicts only for the rows that it asks for. Thus a
    ranked result of millions of variants is only a few numpy arrays until the
    code reads a page of it. The dicts get the variant columns, then
    extra_columns (arrays in the same order as rows), then the beatmap metadata
    if with_metadata is set.
    """

    def __init__(self, table, rows, extra_columns=None, with_metadata=False):
        self.table = table
        self.rows = rows
        self.extra_columns = extra_columns or {}
        self.with_metadata = with_metadata

    def __len__(self):
        return len(self.rows)

    def __getitem__(self, index):
        if isinstance(index, slice):
            return self._build_dicts(index)

        position = range(len(self))[index]
        return self._build_dicts(slice(position, position + 1))[0]

    def __iter__(self):
        for start in range(0, len(self), ITERATION_CHUNK_SIZE):
            yield from self[start : start + ITERATION_CHUNK_SIZE]

    def codes(self, column):
        return self.table.columns[column][self.rows]

    def float_column(self, column):
        return self.table.float_columns[column][self.rows].astype(np.float64, copy=False)

    def select(self, indices):
        """Return a new VariantRows containing only the rows at `indices`, in that order."""
        return VariantRows(
            self.table,
            self.rows[indices],
            extra_columns={column: data[indices] for column, data in self.extra_columns.items()},
            with_metadata=self.with_metadata,
        )

    def _build_dicts(self, selection):
        table = self.table
        rows = self.rows[selection]
        keys = list(VARIANT_COLUMNS)
        values = []

        for column in VARIANT_COLUMNS:
            data = table.columns[column][rows]

            if column in TEXT_COLUMNS:
                categories = table.categories[column]
                values.append([categories[code] for code in data.tolist()])
            else:
                values.append(data.tolist())

        for column, data in self.extra_columns.items():
            keys.append(column)
            values.append(data[selection].tolist())

        if self.with_metadata:
            beatmap_codes = table.columns["beatmap_id"][rows]

            for field in METADATA_FIELDS:
                keys.append(field)
                values.append(table.metadata[field][beatmap_codes].tolist())

        return [dict(zip(keys, row)) for row in zip(*values)]


def build_cache(db_path: Path | None = None) -> Path:
    """Force-rebuild the on-disk columnar cache (and search index) for db_path."""
    target_db = Path(db_path or database.DB_PATH).resolve()
    conn = database.connect_db(read_only=True) if target_db == Path(database.DB_PATH).resolve() else None
    if conn is None:
        import sqlite3

        conn = sqlite3.connect(f"{target_db.as_uri()}?mode=ro", uri=True, timeout=database.CONNECTION_TIMEOUT)
    try:
        table = VariantTable.load(conn)
        table.search_index()
        if not table.save_cache(target_db):
            raise RuntimeError(f"Failed to write cache for {target_db}")
        return cache_dir_for(target_db)
    finally:
        conn.close()


if __name__ == "__main__":
    import argparse

    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    parser = argparse.ArgumentParser(description="Pre-build the VariantTable + BeatmapSearchIndex disk cache.")
    parser.add_argument("--db", type=Path, default=database.DB_PATH, help="Path to the catalog SQLite database.")
    args = parser.parse_args()
    cache_path = build_cache(args.db)
    print(f"Cache built at {cache_path}")
