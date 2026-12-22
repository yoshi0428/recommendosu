package com.recommendosu.bot;

import com.recommendosu.shared.Mods;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code /help} embed copy and usage examples for Discord commands.
 */
public final class BotHelp {
    private BotHelp() {}

    /**
     * One {@code /rec} example command paired with an explanation shown in {@code /help}.
     *
     * @param options ordered option-name to option-value pairs
     * @param note human-readable explanation of what the example returns
     */
    public record Example(Map<String, Object> options, String note) {}

    /**
     * Name and body text for a single Discord embed field.
     *
     * @param name field heading
     * @param value markdown field body
     */
    public record Field(String name, String value) {}

    /**
     * Complete {@code /help} embed structure decoupled from JDA types for easy unit testing.
     *
     * @param title embed title
     * @param description embed overview paragraph
     * @param fields ordered embed fields documenting options, examples, and commands
     */
    public record HelpParts(String title, String description, List<Field> fields) {}

    /** Curated {@code /rec} usage examples displayed in {@code /help} and validated by unit tests. */
    public static final List<Example> EXAMPLES = List.of(
            new Example(Map.of(), "Your recommendations with the website's default settings"),
            new Example(ordered("user", "peppy"), "Recommendations for another player"),
            new Example(ordered("stars", "6-6.5", "mods", "HDDT"), "6 to 6.5 stars, as HD, DT or HDDT"),
            new Example(ordered("mods", "HR", "exact_mods", true, "bpm", "200+", "length", "<2:00"), "Exactly HR, 200 BPM or more, 2 minutes or shorter"),
            new Example(ordered("pp", "400+", "hide", "Already played and recent plays"), "Maps worth 400 pp or more, without any you've played"),
            new Example(ordered("status", "Loved", "year", "2015-2020"), "Loved maps from 2015 to 2020"),
            new Example(ordered("mods", "~FL -DT", "ar", "<9.5"), "Allow FL, leave out DT, AR 9.5 or lower")
    );

    /**
     * Formats an example option map into a Discord slash-command preview string (e.g. {@code /rec user: peppy}).
     *
     * @param options ordered map of option names to display values
     * @return formatted {@code /rec} invocation string
     */
    public static String formatExample(Map<String, Object> options) {
        StringBuilder sb = new StringBuilder("/rec");
        for (Map.Entry<String, Object> entry : options.entrySet()) {
            sb.append(' ').append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return sb.toString();
    }

    /**
     * Builds the title, overview description, and option reference fields for the {@code /help} embed.
     *
     * @return structured {@link HelpParts} ready to render into a JDA embed
     */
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
                new Field("status",
                        "**" + choiceName(BotOptions.STATUS_CHOICES, "all") + "** (default), "
                                + "**" + choiceName(BotOptions.STATUS_CHOICES, "ranked") + "** or **"
                                + choiceName(BotOptions.STATUS_CHOICES, "loved") + "**."),
                new Field(String.join(" · ", BotOptions.RANGE_FILTER_NAMES), """
                        Ranges, and every end is included:
                        `6-6.5`: between 6 and 6.5
                        `6+` or `>6`: 6 or more
                        `<7` or `-7`: 7 or less
                        `year: 2015`: one year only (a single number only works for `year`)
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

    private static Map<String, Object> ordered(Object... keyValues) {
        if ((keyValues.length % 2) != 0) {
            throw new IllegalArgumentException("Expected an even number of key/value arguments.");
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
