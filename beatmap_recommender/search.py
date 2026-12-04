"""
Approximate string search over a cached recommendation result.

A ranked result can hold millions of variants (about 155k distinct beatmaps),
while the frontend fetches only one page of 1,000 rows at a time. Thus search
runs on the server against the cached result, preserving the original
recommendation rank order.

For VariantRows (production), BeatmapSearchIndex indexes the unique words of
the ~155k beatmaps once (artist, title, version, creator). Queries run against
the ~44k unique words using character-bitmask pruning and Damerau-Levenshtein
distance, then project the matched beatmaps onto the ranked variants in numpy.
Plain sequences of dicts (tests) reuse BeatmapSearchIndex directly.
"""

import logging
import pickle
import re
import time
import unicodedata
from collections.abc import Sequence
from pathlib import Path

import numpy as np

from beatmap_recommender.content_similarity.core_modules.variant_table import (
    METADATA_FIELDS,
    VariantRows,
)

logger = logging.getLogger(__name__)

# Outer punctuation stripped from whitespace-separated tokens so that words
# inside brackets/quotes match cleanly while internal punctuation ("k-on",
# "t+pazolite", "re:zero") stays intact.
OUTER_PUNCTUATION = "()[]{}.,!?:;\"'~`“”‘’"
WORD_SUBTOKEN_RE = re.compile(r"[^\W_]+")


def normalize_text(text: str | None) -> str:
    """Lowercase and strip combining diacritics (so 'etude' matches 'Étude')."""
    if not text:
        return ""
    decomposed = unicodedata.normalize("NFKD", str(text).lower())
    return "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")


def _clean_piece(piece: str) -> str:
    stripped = piece.strip(OUTER_PUNCTUATION)
    return stripped if stripped else piece


def tokenize_query(query: str) -> list[str]:
    """Split a search query into normalized tokens, preserving internal punctuation."""
    normalized = normalize_text(query)
    return [_clean_piece(piece) for piece in normalized.split() if piece]


def extract_index_tokens(normalized_text: str) -> set[str]:
    """
    Extract searchable tokens from normalized beatmap metadata.

    Each whitespace piece keeps its punctuation-trimmed form (e.g. 'k-on',
    't+pazolite') and also emits its alphanumeric sub-tokens (e.g. 'pazolite',
    'sotarks' from \"sotarks'\").
    """
    tokens: set[str] = set()
    for piece in normalized_text.split():
        cleaned = _clean_piece(piece)
        if cleaned:
            tokens.add(cleaned)
        for sub in WORD_SUBTOKEN_RE.findall(piece):
            tokens.add(sub)
    return tokens


def char_mask(text: str) -> int:
    """
    64-bit character presence mask for exact edit-distance pruning.

    Each edit (insert, delete, substitute) changes at most 1 distinct missing
    character, and a transposition changes 0. Thus if
    (mask(a) & ~mask(b)).bit_count() > max_dist, Damerau-Levenshtein distance
    is guaranteed to exceed max_dist.
    """
    mask = 0
    for ch in text:
        code = ord(ch)
        if 97 <= code <= 122:
            mask |= 1 << (code - 97)
        elif 48 <= code <= 57:
            mask |= 1 << (26 + code - 48)
        else:
            mask |= 1 << (36 + (code % 28))
    return mask


def max_edits_for_token(length: int) -> int:
    """Edit-distance budget scaled by token length so short tokens do not over-match."""
    if length <= 3:
        return 0
    if length <= 6:
        return 1
    return 2


def damerau_within(a: str, b: str, max_dist: int) -> bool:
    """Return True if the Optimal String Alignment (Damerau-Levenshtein) distance is <= max_dist."""
    la, lb = len(a), len(b)
    if abs(la - lb) > max_dist:
        return False
    if a == b:
        return True
    if max_dist <= 0:
        return False

    if max_dist == 1:
        if la == lb:
            diffs = [i for i in range(la) if a[i] != b[i]]
            if len(diffs) == 1:
                return True
            if len(diffs) == 2:
                i, j = diffs
                return j == i + 1 and a[i] == b[j] and a[j] == b[i]
            return False

        short, long_ = (a, b) if la < lb else (b, a)
        i = 0
        ls = len(short)
        while i < ls and short[i] == long_[i]:
            i += 1
        return short[i:] == long_[i + 1 :]

    # Banded DP for max_dist >= 2.
    prev2: list[int] | None = None
    prev = list(range(lb + 1))
    for i in range(1, la + 1):
        ca = a[i - 1]
        lo = max(1, i - max_dist)
        hi = min(lb, i + max_dist)
        curr = [max_dist + 1] * (lb + 1)
        if lo == 1:
            curr[0] = i
        row_min = curr[0]
        for j in range(lo, hi + 1):
            cost = 0 if ca == b[j - 1] else 1
            val = min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            if i > 1 and j > 1 and ca == b[j - 2] and a[i - 2] == b[j - 1]:
                val = min(val, prev2[j - 2] + 1)
            curr[j] = val
            if val < row_min:
                row_min = val
        if row_min > max_dist:
            return False
        prev2 = prev
        prev = curr
    return prev[lb] <= max_dist


class BeatmapSearchIndex:
    """
    Inverted word index over beatmap metadata (artist, title, version, creator).

    Matching runs over the distinct words (~44k for 155k beatmaps) and produces
    a boolean mask of length num_beatmaps.
    """

    @classmethod
    def from_rows(cls, rows: Sequence[dict]) -> "BeatmapSearchIndex":
        """Build an index directly from a plain sequence of recommendation dicts."""
        metadata = {
            field: np.array([row.get(field) for row in rows], dtype=object)
            for field in METADATA_FIELDS
        }
        return cls(metadata)

    def __init__(self, metadata: dict[str, np.ndarray]):
        start = time.perf_counter()
        self.num_beatmaps = len(metadata[METADATA_FIELDS[0]]) if metadata else 0

        # Combine artist, title, version, creator into one normalized string per beatmap.
        texts: list[str] = []
        word_lists: dict[str, list[int]] = {}

        if self.num_beatmaps > 0:
            field_arrays = [metadata[field] for field in METADATA_FIELDS]
            for beatmap_code, values in enumerate(zip(*field_arrays)):
                normalized = normalize_text(" ".join(str(v) for v in values if v))
                texts.append(normalized)
                for word in extract_index_tokens(normalized):
                    word_lists.setdefault(word, []).append(beatmap_code)

        self.texts = texts
        self.word_to_ids = {
            word: np.array(ids, dtype=np.int32) for word, ids in word_lists.items()
        }

        words_by_len: dict[int, list[tuple[str, int]]] = {}
        for word in self.word_to_ids:
            words_by_len.setdefault(len(word), []).append((word, char_mask(word)))

        self.words_by_len = words_by_len
        self.max_word_len = max(words_by_len, default=0)

        logger.info(
            "Built beatmap search index (%d beatmaps, %d words): %.2fs",
            self.num_beatmaps,
            len(self.word_to_ids),
            time.perf_counter() - start,
        )

    def save_cache(self, cache_dir: Path) -> None:
        """Persist the built search index into cache_dir using CSR arrays + pickle."""
        words = list(self.word_to_ids.keys())
        offsets = np.empty(len(words) + 1, dtype=np.int64)
        offsets[0] = 0
        arrays = []
        pos = 0
        for i, word in enumerate(words):
            arr = self.word_to_ids[word]
            arrays.append(arr)
            pos += len(arr)
            offsets[i + 1] = pos

        postings = np.concatenate(arrays) if arrays else np.empty(0, dtype=np.int32)
        np.save(cache_dir / "search_offsets.npy", offsets)
        np.save(cache_dir / "search_postings.npy", postings)
        with open(cache_dir / "search_meta.pkl", "wb") as f:
            pickle.dump(
                (self.num_beatmaps, self.texts, words, self.words_by_len, self.max_word_len),
                f,
                protocol=pickle.HIGHEST_PROTOCOL,
            )

    @classmethod
    def load_cache(cls, cache_dir: Path) -> "BeatmapSearchIndex":
        """Reconstruct a BeatmapSearchIndex saved by save_cache()."""
        start = time.perf_counter()
        offsets = np.load(cache_dir / "search_offsets.npy")
        postings = np.load(cache_dir / "search_postings.npy", mmap_mode="r")
        with open(cache_dir / "search_meta.pkl", "rb") as f:
            num_beatmaps, texts, words, words_by_len, max_word_len = pickle.load(f)

        index = cls.__new__(cls)
        index.num_beatmaps = num_beatmaps
        index.texts = texts
        index.words_by_len = words_by_len
        index.max_word_len = max_word_len
        index.word_to_ids = {
            word: postings[int(offsets[i]) : int(offsets[i + 1])]
            for i, word in enumerate(words)
        }
        logger.info(
            "Loaded beatmap search index from cache (%d beatmaps, %d words): %.2fs",
            index.num_beatmaps,
            len(index.word_to_ids),
            time.perf_counter() - start,
        )
        return index

    def _match_token(self, token: str) -> np.ndarray:
        """Return a boolean mask over beatmap codes matching a single normalized token."""
        mask = np.zeros(self.num_beatmaps, dtype=bool)
        if self.num_beatmaps == 0:
            return mask

        lt = len(token)
        tmask = char_mask(token)
        matched_words: list[str] = []

        if lt <= 2:
            for length in range(lt, self.max_word_len + 1):
                for word, _ in self.words_by_len.get(length, ()):
                    if word.startswith(token):
                        matched_words.append(word)
        else:
            # 1. Exact substring match on words of length >= lt.
            for length in range(lt, self.max_word_len + 1):
                for word, wmask in self.words_by_len.get(length, ()):
                    if (tmask & ~wmask) == 0 and token in word:
                        matched_words.append(word)

            # 2. Approximate edit-distance match.
            max_dist = max_edits_for_token(lt)
            if max_dist > 0:
                min_len = max(1, lt - max_dist)
                max_len = min(self.max_word_len, lt + max_dist)
                for length in range(min_len, max_len + 1):
                    for word, wmask in self.words_by_len.get(length, ()):
                        if (
                            (tmask & ~wmask).bit_count() <= max_dist
                            and (wmask & ~tmask).bit_count() <= max_dist
                            and token not in word
                            and damerau_within(token, word, max_dist)
                        ):
                            matched_words.append(word)

                # 3. Prefix fuzzy match on longer words (up to 1 edit).
                for length in range(lt + max_dist + 1, self.max_word_len + 1):
                    for word, wmask in self.words_by_len.get(length, ()):
                        if (
                            (tmask & ~wmask).bit_count() <= 1
                            and token not in word
                            and (
                                damerau_within(token, word[:lt], 1)
                                or damerau_within(token, word[: lt + 1], 1)
                            )
                        ):
                            matched_words.append(word)

        for word in matched_words:
            mask[self.word_to_ids[word]] = True

        # Fallback for spaceless queries (e.g. "freedomdive") or raw substrings when
        # the word index had no hits (keep <= 2-char tokens prefix-only).
        if not matched_words and lt >= 3:
            check_spaceless = lt >= 5
            for beatmap_code, text in enumerate(self.texts):
                if token in text or (check_spaceless and token in text.replace(" ", "")):
                    mask[beatmap_code] = True

        return mask

    def match_mask(self, query: str) -> np.ndarray:
        """Return a boolean mask over beatmap codes matching all tokens in query."""
        tokens = tokenize_query(query)
        mask = np.ones(self.num_beatmaps, dtype=bool)

        for token in tokens:
            mask &= self._match_token(token)
            if not mask.any():
                return mask

        return mask


def filter_recommendations(
    rows: Sequence[dict],
    query: str,
) -> tuple[Sequence[dict], Sequence[int] | None]:
    """
    Filter a ranked recommendation sequence by approximate string matching.

    Returns (matched_rows, original_positions), preserving recommendation rank
    order. When query is blank, returns (rows, None) without copying.
    """
    tokens = tokenize_query(query)
    if not tokens:
        return rows, None

    if isinstance(rows, VariantRows):
        beatmap_mask = rows.table.search_index().match_mask(query)
        row_mask = beatmap_mask[rows.codes("beatmap_id")]
        positions = np.flatnonzero(row_mask)
        return rows.select(positions), positions

    row_mask = BeatmapSearchIndex.from_rows(rows).match_mask(query)
    positions = np.flatnonzero(row_mask)
    return [rows[int(index)] for index in positions], positions
