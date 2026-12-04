import pytest


def _write_osu(path, objects=None, *, mode=0, beatmap_id=None, beatmapset_id=2, seed=0):
    """Write a minimal valid 120 BPM .osu file and return its Path."""
    path.parent.mkdir(parents=True, exist_ok=True)
    if objects is None:
        objects = [
            f"{100 + 20 * (i % 5) + seed},{100 + 15 * (i % 4)},{1000 + 250 * i},{5 if i == 0 else 1},0,0:0:0:0:"
            for i in range(10)
        ]
    bid = path.stem if beatmap_id is None else beatmap_id
    path.write_text(
        f"osu file format v14\n\n[General]\nMode: {mode}\n\n"
        f"[Metadata]\nBeatmapID:{bid}\nBeatmapSetID:{beatmapset_id}\n\n"
        "[Difficulty]\nHPDrainRate:5\nCircleSize:4\nOverallDifficulty:8\nApproachRate:9\n"
        "SliderMultiplier:1.4\nSliderTickRate:1\n\n"
        "[TimingPoints]\n0,500,4,2,0,50,1,0\n\n"
        "[HitObjects]\n" + "\n".join(objects) + "\n"
    )
    return path


@pytest.fixture
def write_osu():
    return _write_osu
