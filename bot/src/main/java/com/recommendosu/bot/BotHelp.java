package com.recommendosu.bot;

import com.recommendosu.shared.Mods;

import java.util.List;
import java.util.Map;

/** {@code /help} embed copy and usage examples for Discord commands. */
public final class BotHelp {
    private BotHelp() {}

    public record Example(Map<String, Object> options, String note) {}
    public record Field(String name, String value) {}
    public record HelpParts(String title, String description, List<Field> fields) {}

    public static final List<Example> EXAMPLES = List.of(
            new Example(Map.of(), "Your recommendations with the website's default settings"),
            new Example(BotOptions.orderedMap("user", "peppy"), "Recommendations for another player"),
            new Example(BotOptions.orderedMap("stars", "6-6.5", "mods", "HDDT"), "6 to 6.5 stars, as HD, DT or HDDT"),
            new Example(BotOptions.orderedMap("mods", "HR", "exact_mods", true, "bpm", "200+", "length", "<2:00"), "Exactly HR, 200 BPM or more, 2 minutes or shorter"),
            new Example(BotOptions.orderedMap("pp", "400+", "hide", "Already played and recent plays"), "Maps worth 400 pp or more, without any you've played"),
            new Example(BotOptions.orderedMap(BotCommands.OPT_STATUS, "Loved", "date", "2015-2020"), "Loved maps updated from 2015 to 2020"),
            new Example(BotOptions.orderedMap(BotCommands.OPT_STATUS, "graveyard", "date", "30d"), "Graveyard maps updated in the last 30 days"),
            new Example(BotOptions.orderedMap("mods", "~FL -DT", "ar", "<9.5"), "Allow FL, leave out DT, AR 9.5 or lower")
    );

    public static String formatExample(Map<String, Object> options) {
        StringBuilder sb = new StringBuilder("/rec");
        for (Map.Entry<String, Object> entry : options.entrySet()) {
            sb.append(' ').append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return sb.toString();
    }

    public static HelpParts helpEmbedParts() {
        String description = """
                `/rec` recommends maps similar to your top and recent plays, at your skill level. Every option is optional: with none, you get the same results as recommendosu.com with its default settings.

                Run `/link` with your osu! username once, and `/rec` uses your account without you typing `user` each time."""
                .strip();

        List<Field> fields = List.of(
                new Field("user", """
                        The osu! username to recommend for. Defaults to the account you linked with `/link`.
                        `user: peppy`""".strip()),
                new Field("mods", """
                        By default, maps come as NM, HD, HR, DT or any mix of those. EZ, HT and FL are left out.
                        `HD DT` or `HDDT`: only versions made from these mods (HD, DT, HDDT)
                        `exact_mods: True`: exactly the combination in `mods`, e.g. `mods: HDDT exact_mods: True` gives only HDDT (`=HDDT` is a shortcut for the same)
                        Without plain mods, adjust the default instead:
                        `-DT`: leave out anything with DT
                        `~FL`: allow FL (also works for EZ and HT)
                        Combine them: `~FL -DT`.
                        Mods: %s.""".strip().formatted(String.join(" ", Mods.INDIVIDUAL_MODS))),
                new Field("hide",
                        "Which maps to leave out. Default: **" + choiceName(BotOptions.HIDE_CHOICES, "played") + "**.\n"
                                + String.join(" · ", BotOptions.HIDE_CHOICES.keySet())),
                new Field(BotCommands.OPT_STATUS, """
                        Which beatmap statuses to include. Default: **Ranked, Loved**.
                        Combine any of `ranked`, `loved`, `qualified`, `pending`, `wip`, `graveyard` (e.g. `ranked qualified` or `graveyard wip`).
                        Shortcuts: `all` (every status), `unranked` (qualified, pending, WIP, graveyard).""".strip()),
                new Field(String.join(" · ", BotOptions.RANGE_FILTER_NAMES), """
                        Ranges, and every end is included:
                        `6-6.5`: between 6 and 6.5
                        `6+` or `>6`: 6 or more
                        `<7` or `-7`: 7 or less
                        `date` takes relative shortcuts (`30d`, `3m`, `1y`), years (`2024`, `2015-2020`), months (`2025-11`), or full dates (`2025-06-01..2026-01-01`, `>=2025-06-01`)
                        `length` takes seconds or minutes:seconds, e.g. `1:30-3:00`
                        `pp` is the pp for an SS, and `combo` the map's max combo.""".strip()),
                new Field("Examples", formatExamples()),
                new Field("Presets (/preset)", """
                        Save reusable filter sets (up to 24 characters per name, unlimited presets):
                        `/preset save name: DT Farm mods: DT status: Ranked`: save or overwrite a preset
                        `/preset list`: show all your saved presets and their filters
                        `/preset delete name: DT Farm`: remove a preset (asks to confirm first)
                        Reuse one with `/rec preset: DT Farm` (autocomplete supported). Any extra `/rec` options override that preset for that run.""".strip()),
                new Field("Browsing and other commands", """
                        **« 10 / Previous / Next / 10 »** move through the list. Only the person who ran `/rec` can use them, and they stop working after 10 minutes without a click.
                        `/classify index: 12`: what #12 of your last `/rec` mostly tests (aim, streams, alt, tech, or speed & stamina). Also takes a beatmap link.
                        `/profile`: your inferred comfort zone, top mods, and NM1–NM5 skill breakdown.
                        `/similar beatmap: <link>` (or `index: 3`): find maps similar to a specific beatmap.
                        `/link username: peppy`: use this account for `/rec` by default. `/unlink` removes it.
                        `/changelog`: what's new on the website and in the bot.""".strip())
        );

        return new HelpParts("How to use /rec", description, fields);
    }

    private static String formatExamples() {
        StringBuilder examplesText = new StringBuilder();
        for (int i = 0; i < EXAMPLES.size(); i++) {
            if (i > 0) {
                examplesText.append('\n');
            }
            Example example = EXAMPLES.get(i);
            examplesText.append('`').append(formatExample(example.options())).append("`\n").append(example.note());
        }
        return examplesText.toString();
    }

    private static String choiceName(Map<String, String> choices, String targetValue) {
        return choices.entrySet().stream()
                .filter(entry -> entry.getValue().equals(targetValue))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(targetValue);
    }
}
