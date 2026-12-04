from typing import Literal

from pydantic import BaseModel, Field


class Recommendation(BaseModel):
    """One recommended beatmap variant."""

    # ── Identity and metadata ──────────────────────────────────
    beatmap_id: str = Field(
        description=(
            "Base osu! beatmap identifier. It is a numeric beatmap ID, or an MD5 "
            "identifier for a map without a numeric ID."
        ),
        examples=["5476216"],
    )
    beatmapset_id: str = Field(
        description=(
            "Base osu! beatmapset identifier. It can be missing for some "
            "beatmaps that have only an MD5 identifier. Other MD5 beatmaps have "
            "a numeric beatmap_id, and thus a numeric beatmapset_id too."
        ),
        examples=["5476216"],
    )
    variant_id: int = Field(description="Database identifier of this beatmap variant.", examples=[12345])
    title: str = Field(description="The title of the song.", examples=["Raise My Sword"])
    artist: str = Field(description="The artist of the song.", examples=["GALNERYUS"])
    creator: str = Field(description="The creator of the beatmapset.", examples=["ktgster"])
    version: str = Field(description="The difficulty name of the beatmap in its beatmapset.", examples=["Insane"])
    status: str = Field(description="Beatmap status in the recommender database.", examples=["ranked", "loved"])
    mods: str = Field(description="Canonical mod combination of this variant.", examples=["NM", "HD", "HR", "HDDT"])

    # ── Difficulty values ──────────────────────────────────────
    hp_drain: float = Field(description="HP Drain value.", examples=[5.0])
    circle_size: float = Field(description="Circle Size value.", examples=[4.0])
    od: float = Field(description="Overall Difficulty value.", examples=[8.5])
    ar: float = Field(description="Approach Rate value.", examples=[9.0])
    star_rating: float = Field(description="Calculated star rating of this variant.", examples=[5.42])
    max_combo: int | None = Field(default=None, description="Maximum possible combo.", examples=[1234])
    bpm: float | None = Field(default=None, description="BPM of this variant.", examples=[180.0])
    min_bpm: float | None = Field(default=None, description="Minimum BPM, if the map has one.", examples=[180.0])
    max_bpm: float | None = Field(default=None, description="Maximum BPM, if the map has one.", examples=[180.0])
    length_seconds: float = Field(description="Beatmap length in seconds.", examples=[125.5])
    object_count: int = Field(description="Number of hit objects.", examples=[642])

    # ── Performance points ─────────────────────────────────────
    pp: float | None = Field(default=None, description="Calculated performance points (pp).", examples=[285.4])
    pp_aim: float | None = Field(default=None, description="Aim part of the calculated pp.", examples=[105.2])
    pp_speed: float | None = Field(default=None, description="Speed part of the calculated pp.", examples=[98.7])
    pp_acc: float | None = Field(default=None, description="Accuracy part of the calculated pp.", examples=[81.5])
    pp_flashlight: float | None = Field(
        default=None, description="Flashlight part of the calculated pp.", examples=[0.0]
    )

    # ── Recommendation scores ──────────────────────────────────
    content_similarity: float = Field(
        description="Similarity between this map and the seed maps of the player.", examples=[0.87]
    )
    mod_preference: float = Field(
        description="How much the player prefers the mods of this variant, from the scores.", examples=[0.75]
    )
    difficulty_score: float = Field(
        description="How closely the difficulty of this variant matches the difficulty profile of the player.",
        examples=[0.91],
    )
    classifier_score: float = Field(
        description="How well this map matches the tournament category preferences of the player.",
        examples=[0.82],
    )
    final_score: float = Field(description="The final score that the ranking uses.", examples=[0.84])


class RecommendationResponse(BaseModel):
    """The first page of a new recommendation result."""

    recommendation_id: str = Field(description="Unique identifier of this recommendation request.")
    player_id: int = Field(description="The osu! player ID of the recommendations.", examples=[12345678])
    total_count: int = Field(description="Number of recommendations in the full ranked result.", examples=[4088])
    offset: int = Field(description="Index of the first recommendation in this response.", examples=[0])
    recommendations: list[Recommendation] = Field(description="Ranked list of recommended beatmap variants.")


class RecommendationPageResponse(BaseModel):
    """One page of a cached recommendation result."""

    recommendation_id: str
    total_count: int
    offset: int
    recommendations: list[Recommendation]
    positions: list[int] | None = Field(
        default=None,
        description="Original 0-based rank index of each returned row when filtered by a search query.",
    )


class FeedbackEvent(BaseModel):
    """One thing that the player did with a recommendation (see feedback.py)."""

    event_type: Literal["details", "preview", "open"]
    recommendation_id: str = Field(min_length=1, max_length=64)
    # The upper limits are those of a SQLite integer column.
    variant_id: int = Field(ge=1, lt=2**63)
    position: int = Field(ge=0, lt=2**63, description="Index of the row in the ranked result.")
    for_player_id: int = Field(ge=1, lt=2**63, description="The player of the recommendations.")
    final_score: float | None = Field(default=None, allow_inf_nan=False)


class BotPlayerResponse(BaseModel):
    player_id: int
    username: str


class BotLinkRequest(BaseModel):
    player_id: int
    username: str


class BotLinkDeleteResponse(BaseModel):
    deleted: bool


class BotClassifyResponse(BaseModel):
    beatmap_id: str
    beatmapset_id: str | None
    title: str
    artist: str
    creator: str
    version: str
    status: str
    star_rating: float
    predictions: dict[str, float] = Field(
        description="Fusion classifier probability for each NM tournament category (they sum to 1).",
        examples=[{"NM1": 0.05, "NM2": 0.8, "NM3": 0.1, "NM4": 0.03, "NM5": 0.02}],
    )
