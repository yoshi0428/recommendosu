"""Format-version-aware wrapper around `osu_tools.OsuCalculator` for accurate legacy beatmap difficulty calculation."""

try:
    from osu_tools import OsuCalculator as _BaseOsuCalculator
except ModuleNotFoundError:
    _BaseOsuCalculator = object


class VersionAwareOsuCalculator(_BaseOsuCalculator):
    """An `OsuCalculator` that obeys the `"osu file format vN"` header.

    `osu-tools-py` instantiates `LegacyBeatmapDecoder()` directly, which always
    decodes as the latest format version (v14). Old maps (especially v3-v5)
    then receive modern stacking instead of legacy stacking, inflating aim and
    star rating (for example, beatmap 1147 computes as 6.56* instead of 5.06*).

    `Decoder.GetDecoder` inspects the header and picks the version-matched
    decoder, matching osu-web behavior.
    """

    def __init__(self, *args, **kwargs):
        """Initialize the underlying `OsuCalculator` runtime and bind `Decoder.GetDecoder`.

        Args:
            *args: Positional arguments forwarded to `OsuCalculator.__init__`.
            **kwargs: Keyword arguments forwarded to `OsuCalculator.__init__`.

        Raises:
            ImportError: If `osu.Game` .NET assemblies fail to load after runtime startup.
        """
        if _BaseOsuCalculator is object:
            raise ModuleNotFoundError(
                "osu_tools (osu-tools-py) is required to instantiate VersionAwareOsuCalculator"
            )
        super().__init__(*args, **kwargs)

        # These .NET modules are available only after OsuCalculator starts the runtime.
        from osu.Game.Beatmaps import Beatmap  # type: ignore
        from osu.Game.Beatmaps.Formats import Decoder  # type: ignore

        self._get_decoder = Decoder.GetDecoder[Beatmap]

    def _load_working_beatmap(self, abs_path, ruleset):
        """The OsuCalculator method, with the decoder of the correct format version."""
        fs = None
        reader = None
        try:
            fs = self.FileStream(abs_path, self.FileMode.Open, self.FileAccess.Read, self.FileShare.Read)
            reader = self.LineBufferedReader(fs)
            beatmap = self._get_decoder(reader).Decode(reader)

            original_ruleset_id = beatmap.BeatmapInfo.Ruleset.OnlineID
            converter = ruleset.CreateBeatmapConverter(beatmap)
            if converter.CanConvert():
                beatmap = converter.Convert()

            return beatmap, self.FlatWorkingBeatmap(beatmap), original_ruleset_id
        finally:
            if reader:
                reader.Dispose()
            if fs:
                fs.Dispose()
