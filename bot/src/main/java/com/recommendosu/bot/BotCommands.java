package com.recommendosu.bot;

import com.recommendosu.shared.dto.PresetRequest;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.List;

/** Discord slash-command schema definitions and shared option-name constants for {@link RecommendOsuBot}. */
final class BotCommands {
    private BotCommands() {}

    static final String CMD_PRESET = "preset";
    static final String SUBCMD_DELETE = "delete";
    static final String OPT_EXACT_MODS = "exact_mods";
    static final String OPT_STATUS = "status";
    static final String OPT_BEATMAP = "beatmap";
    static final String OPT_INDEX = "index";
    static final String OPT_STARS = "stars";

    static List<CommandData> buildCommands() {
        CommandData rec = Commands.slash("rec", "Recommend beatmaps. With no options, uses the website's default settings.")
                .addOption(OptionType.STRING, "user", "osu! username (defaults to the account you linked with /link)")
                .addOptions(new OptionData(OptionType.STRING, CMD_PRESET, "Saved filter preset from /preset save (other options override it)")
                        .setAutoComplete(true))
                .addOptions(buildFilterOptions());

        SubcommandData presetSave = new SubcommandData("save", "Save or update a named filter preset")
                .addOptions(new OptionData(OptionType.STRING, "name", "Preset name (up to " + PresetRequest.MAX_NAME_LENGTH + " characters)", true)
                        .setMaxLength(PresetRequest.MAX_NAME_LENGTH))
                .addOptions(buildFilterOptions());
        SubcommandData presetList = new SubcommandData("list", "List your saved filter presets");
        SubcommandData presetDelete = new SubcommandData(SUBCMD_DELETE, "Delete a saved filter preset")
                .addOptions(new OptionData(OptionType.STRING, "name", "Preset name to delete", true)
                        .setAutoComplete(true));
        CommandData preset = Commands.slash(CMD_PRESET, "Save, list, or delete named /rec filter presets")
                .addSubcommands(presetSave, presetList, presetDelete);

        return List.of(
                rec,
                preset,
                Commands.slash("link", "Link your osu! account, so /rec uses it by default")
                        .addOption(OptionType.STRING, "username", "Your osu! username", true),
                Commands.slash("unlink", "Remove your linked osu! account and forget your last /rec"),
                Commands.slash("classify", "What a beatmap mostly tests: aim, streams, alt, tech, or speed & stamina")
                        .addOption(OptionType.STRING, OPT_BEATMAP, "Beatmap link or ID, e.g. https://osu.ppy.sh/b/129891")
                        .addOptions(new OptionData(OptionType.INTEGER, OPT_INDEX, "A map from your last /rec, by its number in the list").setMinValue(1)),
                Commands.slash("profile", "Show your inferred difficulty comfort zone, mod preferences, and NM1-NM5 skill breakdown")
                        .addOption(OptionType.STRING, "user", "osu! username (defaults to your linked account)"),
                Commands.slash("similar", "Find beatmaps similar to a specific beatmap")
                        .addOption(OptionType.STRING, OPT_BEATMAP, "Beatmap link or ID, e.g. https://osu.ppy.sh/b/129891")
                        .addOptions(new OptionData(OptionType.INTEGER, OPT_INDEX, "A map from your last /rec, by its number in the list").setMinValue(1))
                        .addOption(OptionType.STRING, "mods", "Optional mod filter, e.g. HD HR or =HDDT")
                        .addOption(OptionType.STRING, OPT_STARS, "Optional star rating range, e.g. 5.5-6.5"),
                Commands.slash("changelog", "What's new on recommendosu.com and in the bot"),
                Commands.slash("help", "What /rec can do, with examples"));
    }

    private static List<OptionData> buildFilterOptions() {
        OptionData hideOpt = new OptionData(OptionType.STRING, "hide", "Maps to leave out (default: already played)");
        BotOptions.HIDE_CHOICES.forEach(hideOpt::addChoice);
        OptionData statusOpt = new OptionData(
                OptionType.STRING,
                OPT_STATUS,
                "Statuses, e.g. ranked, loved, graveyard, unranked, or all (default: ranked loved)");
        return List.of(
                new OptionData(OptionType.STRING, "mods", "e.g. HD HR. -FL excludes, ~EZ allows EZ/HT/FL (off by default), =HDDT is that exact combination"),
                new OptionData(OptionType.BOOLEAN, OPT_EXACT_MODS, "Only the exact combination in mods, e.g. mods: HDDT gives HDDT but not HD or DT"),
                hideOpt,
                statusOpt,
                new OptionData(OptionType.STRING, "date", "Updated date range, e.g. 30d, 3m, 1y, 2024, 2020-2025, 2025-10..2026-01, or >=2025-06-01"),
                new OptionData(OptionType.STRING, OPT_STARS, "Star rating range, e.g. 5.5-6.5, 6+ or <7"),
                new OptionData(OptionType.STRING, "bpm", "BPM range, e.g. 180-220, 200+ or <240"),
                new OptionData(OptionType.STRING, "pp", "SS pp range, e.g. 300-400, 300+ or <450"),
                new OptionData(OptionType.STRING, "cs", "Circle size range, e.g. 4-5 or <4.5"),
                new OptionData(OptionType.STRING, "ar", "Approach rate range, e.g. 9-10 or 9.5+"),
                new OptionData(OptionType.STRING, "od", "Overall difficulty range, e.g. 8-10 or 9+"),
                new OptionData(OptionType.STRING, "length", "Length in seconds or m:ss, e.g. 1:30-3:00 or <120"),
                new OptionData(OptionType.STRING, "combo", "Max combo range, e.g. 500-1500 or <1000")
        );
    }
}
