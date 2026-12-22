package com.recommendosu.bot;

import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;
import tools.jackson.core.JacksonException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure option parsing and Discord markdown formatting for {@code /rec} and {@code /classify}. */
public final class BotOptions {
    private BotOptions() {}

    /**
     * Maps a {@code /rec hide} choice value onto backend exclusion flags.
     *
     * @param excludeAlreadyPlayed exclude maps present in stored scores or synced play history
     * @param excludeRecentPlays ignore recent-only plays when computing the difficulty profile
     */
    public record HideFlags(boolean excludeAlreadyPlayed, boolean excludeRecentPlays) {}

    public static final Map<String, HideFlags> HIDE_OPTIONS = Map.of(
            "played", new HideFlags(true, false),
            "played_recent", new HideFlags(true, true),
            "recent", new HideFlags(false, true),
            "none", new HideFlags(false, false)
    );
    private static final String FILTER_STARS = "stars";
    private static final String FILTER_LENGTH = "length";
    private static final String FILTER_COMBO = "combo";

    /** Ordered Discord slash-command choice labels -> option values for {@code /rec hide}. */
    public static final Map<String, String> HIDE_CHOICES = Collections.unmodifiableMap(orderedMap(
            "Already played", "played",
            "Already played and recent plays", "played_recent",
            "Recent plays only", "recent",
            "Nothing", "none"
    ));
    /** Ordered Discord slash-command choice labels -> option values for {@code /rec status}. */
    public static final Map<String, String> STATUS_CHOICES = Collections.unmodifiableMap(
            orderedMap("All", "all", "Ranked", "ranked", "Loved", "loved"));
    /** Slash-command range filter option names supported by {@code /rec}. */
    public static final List<String> RANGE_FILTER_NAMES = List.of("year", FILTER_STARS, "bpm", "pp", "cs", "ar", "od", FILTER_LENGTH, FILTER_COMBO);
    public static final int EMBED_TITLE_LIMIT = BotChangelog.TITLE_LIMIT;

    private static final int PRE_TRUNCATE_SCALE = 9; // Suppresses float artifacts (e.g. 9.299999999999999 -> 9.3) before truncating.
    private static final int PROBABILITY_BAR_WIDTH = 10;

    private static final List<Pattern> BEATMAP_URL_PATTERNS = List.of(
            Pattern.compile("osu\\.ppy\\.sh/(?:b|beatmaps)/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/beatmapsets/\\d+/?#\\w+/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/p/beatmap\\?b=(\\d+)"));

    private static final Pattern MARKDOWN_SPECIAL = Pattern.compile(
            "([\\\\*_~`|])|^(>(?:>>)?\\s|#{1,3}|\\s*-)", Pattern.MULTILINE
    );

    // Lookalike glyphs substituted inside markdown link labels where backslash escapes break rendering.
    private static final Map<Character, Character> MARKDOWN_LOOKALIKES = Map.of(
            '*', '∗', '_', '＿', '~', '∼', '|', 'ǀ', '`', 'ˋ'
    );

    /** User-facing validation error raised when a Discord command option cannot be parsed. */
    public static final class OptionException extends IllegalArgumentException {
        /**
         * Creates an option validation error.
         *
         * @param message Discord-friendly error message
         */
        public OptionException(String message) { super(message); }
    }

    /**
     * Intermediate result of parsing a {@code /rec mods} expression before applying default exclusions.
     *
     * @param required plain or {@code =}-prefixed mods
     * @param excluded {@code -}-prefixed excluded mods
     * @param allowed {@code ~}-prefixed overrides re-enabling default-excluded mods
     * @param exact {@code true} when any token used the {@code =} exact-match prefix
     */
    public record ParsedMods(List<String> required, List<String> excluded, List<String> allowed, boolean exact) {}

    /**
     * Final mod filter fields ready to copy into {@link RecommendationSettings}.
     *
     * @param mods allowed individual mod acronyms
     * @param excludedMods excluded individual mod acronyms
     * @param exactMods whether only the exact combination in {@code mods} is allowed
     */
    public record ModFilter(List<String> mods, List<String> excludedMods, boolean exactMods) {}

    /**
     * Inclusive lower/upper numeric bounds parsed from a range string (either endpoint may be {@code null}).
     *
     * @param low inclusive minimum bound, or {@code null}
     * @param high inclusive maximum bound, or {@code null}
     */
    public record RangeBounds(Number low, Number high) {}

    /**
     * Formatted NM1-NM5 probability bars for {@code /classify}.
     *
     * @param bestSkill human-readable skill name of the highest-probability slot
     * @param lines newline-delimited monospace bar lines with the top slot bolded
     */
    public record FormattedPredictions(String bestSkill, String lines) {}

    private enum RangeOperator { LOWER_BOUND, UPPER_BOUND }
    private record ParsedOperator(RangeOperator operator, String operand) {}

    // ── Option parsing ─────────────────────────────────────────────────────────

    /**
     * Parses a {@code /rec mods} expression supporting plain mods ({@code HDDT}), exclusions ({@code -DT}),
     * allow-overrides ({@code ~FL}), and exact-match prefix ({@code =HDDT}).
     *
     * @param text raw mods option value (may be {@code null} or blank)
     * @return categorized mod lists and exact flag
     * @throws OptionException on malformed tokens, unknown mods, or conflicting prefixes for the same mod
     */
    public static ParsedMods parseMods(String text) {
        List<String> required = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        List<String> allowed = new ArrayList<>();
        boolean exact = false;
        String cleaned = text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
        if (cleaned.isEmpty()) {
            return new ParsedMods(required, excluded, allowed, false);
        }
        for (String token : cleaned.split("[\\s,+]+")) {
            if (!token.isEmpty() && parseModToken(token, required, excluded, allowed)) {
                exact = true;
            }
        }
        for (String mod : Mods.INDIVIDUAL_MODS) {
            int seen = (required.contains(mod) ? 1 : 0) + (excluded.contains(mod) ? 1 : 0) + (allowed.contains(mod) ? 1 : 0);
            if (seen > 1) {
                throw new OptionException(mod + " is listed more than once with different prefixes.");
            }
        }
        return new ParsedMods(required, excluded, allowed, exact);
    }

    private static boolean parseModToken(String token, List<String> required, List<String> excluded, List<String> allowed) {
        char first = token.charAt(0);
        boolean exactPrefix = first == '=';
        String body = (first == '-' || first == '~' || exactPrefix) ? token.substring(1) : token;
        if (body.isEmpty() || (body.length() % 2) != 0) {
            throw new OptionException("Can't read the mods '" + token + "'. Write them like `HD HR` or `HDHR`.");
        }
        List<String> target = switch (first) {
            case '-' -> excluded;
            case '~' -> allowed;
            default -> required;
        };
        for (int i = 0; i < body.length(); i += 2) {
            String mod = body.substring(i, i + 2);
            if (!Mods.INDIVIDUAL_MODS.contains(mod)) {
                throw new OptionException("Unknown mod '" + mod + "'. Use " + String.join(", ", Mods.INDIVIDUAL_MODS) + ".");
            }
            if (!target.contains(mod)) {
                target.add(mod);
            }
        }
        return exactPrefix;
    }

    /**
     * Resolves {@code /rec mods} and {@code exact_mods} against {@link Mods#DEFAULT_EXCLUDED_MODS}
     * and validates exact combinations against {@link Mods#MOD_COMBINATIONS}.
     *
     * @param text raw mods expression (may be {@code null})
     * @param exactOpt optional boolean {@code exact_mods} option
     * @return resolved {@link ModFilter}
     * @throws OptionException if exact mode is combined with {@code -}/{@code ~}, lacks mods, or names an unsupported combo
     */
    public static ModFilter modSettings(String text, Boolean exactOpt) {
        ParsedMods parsed = parseMods(text);
        if (Boolean.TRUE.equals(exactOpt) || parsed.exact()) {
            return exactModSettings(parsed);
        }

        List<String> excludedMods = new ArrayList<>();
        for (String mod : Mods.DEFAULT_EXCLUDED_MODS) {
            if (!parsed.required().contains(mod) && !parsed.allowed().contains(mod)) {
                excludedMods.add(mod);
            }
        }
        for (String mod : parsed.excluded()) {
            if (!excludedMods.contains(mod)) {
                excludedMods.add(mod);
            }
        }
        return new ModFilter(List.copyOf(parsed.required()), List.copyOf(excludedMods), false);
    }

    private static ModFilter exactModSettings(ParsedMods parsed) {
        if (parsed.required().isEmpty()) {
            throw new OptionException("`exact_mods` needs `mods`, e.g. `mods: HDDT exact_mods: True`.");
        }
        if (!parsed.excluded().isEmpty() || !parsed.allowed().isEmpty()) {
            throw new OptionException("An exact combination can't also use `-` or `~`.");
        }
        boolean isNmOnly = parsed.required().size() == 1 && "NM".equals(parsed.required().getFirst());
        if (!isNmOnly && !Mods.MOD_COMBINATIONS.contains(new LinkedHashSet<>(parsed.required()))) {
            throw new OptionException(String.join("", parsed.required()) + " isn't a mod combination in the database.");
        }
        return new ModFilter(List.copyOf(parsed.required()), List.of(), true);
    }

    /**
     * Parses a user-entered range expression (e.g. {@code 5.5-6.5}, {@code 200+}, {@code <9.5}, {@code 1:30-3:00},
     * or single-year {@code 2015}).
     *
     * @param name filter name from {@link #RANGE_FILTER_NAMES}
     * @param text raw range string
     * @return inclusive lower/upper bounds
     * @throws OptionException if syntax is invalid, values are negative/out of range, or {@code low > high}
     */
    public static RangeBounds parseRange(String name, String text) {
        String compact = text.replaceAll("\\s+", "");
        ParsedOperator op = extractOperator(compact);
        RangeBounds bounds;
        if (op != null) {
            Number bound = parseBoundOrThrow(name, text, op.operand());
            bounds = op.operator() == RangeOperator.LOWER_BOUND ? new RangeBounds(bound, null) : new RangeBounds(null, bound);
        } else if (compact.contains("-")) {
            int dash = compact.indexOf('-');
            String lowText = compact.substring(0, dash);
            String highText = compact.substring(dash + 1);
            if (lowText.isEmpty() && highText.isEmpty()) {
                throw invalidRangeException(name, text);
            }
            bounds = new RangeBounds(
                    lowText.isEmpty() ? null : parseBoundOrThrow(name, text, lowText),
                    highText.isEmpty() ? null : parseBoundOrThrow(name, text, highText)
            );
        } else if ("year".equals(name)) {
            Number year = parseBoundOrThrow(name, text, compact);
            bounds = new RangeBounds(year, year);
        } else {
            throw invalidRangeException(name, text);
        }
        if (bounds.low() != null && bounds.high() != null && bounds.low().doubleValue() > bounds.high().doubleValue()) {
            throw new OptionException("`" + name + ": " + text + "` goes from high to low.");
        }
        return bounds;
    }

    private static ParsedOperator extractOperator(String s) {
        if (s.startsWith(">=")) return new ParsedOperator(RangeOperator.LOWER_BOUND, s.substring(2));
        if (s.startsWith("<=")) return new ParsedOperator(RangeOperator.UPPER_BOUND, s.substring(2));
        if (s.startsWith(">"))  return new ParsedOperator(RangeOperator.LOWER_BOUND, s.substring(1));
        if (s.startsWith("<"))  return new ParsedOperator(RangeOperator.UPPER_BOUND, s.substring(1));
        if (s.endsWith("+"))    return new ParsedOperator(RangeOperator.LOWER_BOUND, s.substring(0, s.length() - 1));
        return null;
    }

    private static Number parseBoundOrThrow(String name, String rawText, String boundText) {
        try {
            return switch (name) {
                case "year" -> parseYear(boundText);
                case FILTER_COMBO -> parseInteger(boundText);
                case FILTER_LENGTH -> parseLength(boundText);
                default -> parseNumber(boundText);
            };
        } catch (NumberFormatException _) {
            throw invalidRangeException(name, rawText);
        }
    }

    private static OptionException invalidRangeException(String name, String rawText) {
        return new OptionException("Can't read `" + name + ": " + rawText + "`. Give a range like `5-6`, `5+` or `<6`.");
    }

    private static double parseNumber(String text) {
        double v = Double.parseDouble(text);
        if (!Double.isFinite(v) || v < 0.0) {
            throw new NumberFormatException(text);
        }
        return v;
    }

    private static int parseInteger(String text) {
        double v = parseNumber(text);
        if (v != Math.rint(v)) {
            throw new NumberFormatException(text);
        }
        return (int) v;
    }

    private static int parseYear(String text) {
        int year = parseInteger(text);
        int maxYear = Mods.maxBeatmapYear();
        if (year < Mods.MIN_BEATMAP_YEAR || year > maxYear) {
            throw new OptionException("Years go from " + Mods.MIN_BEATMAP_YEAR + " to " + maxYear + ".");
        }
        return year;
    }

    private static double parseLength(String text) {
        int colon = text.indexOf(':');
        if (colon < 0) {
            return parseNumber(text);
        }
        int minutes = parseInteger(text.substring(0, colon));
        double seconds = parseNumber(text.substring(colon + 1));
        if (seconds >= 60.0) {
            throw new NumberFormatException(text);
        }
        return minutes * 60.0 + seconds;
    }

    /**
     * Converts parsed Discord {@code /rec} options into a backend {@link RecommendationSettings} payload.
     *
     * @param playerId optional target osu! player ID (may be populated later after username lookup)
     * @param mods optional {@code mods} option string
     * @param exactMods optional {@code exact_mods} flag
     * @param hide optional {@code hide} choice key from {@link #HIDE_OPTIONS}
     * @param status optional beatmap status filter ({@code all}, {@code ranked}, or {@code loved})
     * @param ranges optional map of range filter names to raw range expressions
     * @return populated {@link RecommendationSettings}
     * @throws OptionException if any option value is invalid
     */
    public static RecommendationSettings buildSettings(Long playerId, String mods, Boolean exactMods, String hide, String status, Map<String, String> ranges) {
        RecommendationSettings s = new RecommendationSettings();
        s.playerId = playerId;

        ModFilter filter = modSettings(mods, exactMods);
        s.mods = new ArrayList<>(filter.mods());
        s.excludedMods = new ArrayList<>(filter.excludedMods());
        s.exactMods = filter.exactMods();

        if (hide != null) {
            HideFlags flags = HIDE_OPTIONS.get(hide);
            if (flags == null) {
                throw new OptionException("Unknown hide option: " + hide);
            }
            s.excludeAlreadyPlayed = flags.excludeAlreadyPlayed();
            s.excludeRecentPlays = flags.excludeRecentPlays();
        }
        if (status != null) {
            s.beatmapStatus = status;
        }
        if (ranges != null) {
            ranges.forEach((name, value) -> {
                if (value != null && !value.isBlank()) {
                    applyRange(s, name, parseRange(name, value));
                }
            });
        }
        return s;
    }

    /**
     * Clones a saved preset's {@link RecommendationSettings} and applies any explicitly
     * provided {@code /rec} override options on top of it.
     *
     * @param base saved preset settings (never mutated)
     * @param mods optional {@code mods} override string
     * @param exactMods optional {@code exact_mods} override flag
     * @param hide optional {@code hide} choice override
     * @param status optional {@code status} override
     * @param ranges optional range filter overrides (replaces both bounds of any specified range)
     * @return merged {@link RecommendationSettings}
     * @throws OptionException if any override option value is invalid
     */
    public static RecommendationSettings applyOverrides(
            RecommendationSettings base,
            String mods,
            Boolean exactMods,
            String hide,
            String status,
            Map<String, String> ranges
    ) {
        RecommendationSettings s;
        try {
            String json = JsonSupport.MAPPER.writeValueAsString(base != null ? base : new RecommendationSettings());
            s = JsonSupport.MAPPER.readValue(json, RecommendationSettings.class);
        } catch (JacksonException e) {
            throw new OptionException("Saved preset settings could not be loaded: " + e.getMessage());
        }
        s.playerId = null;

        if (mods != null || exactMods != null) {
            ModFilter filter = modSettings(mods, exactMods);
            s.mods = new ArrayList<>(filter.mods());
            s.excludedMods = new ArrayList<>(filter.excludedMods());
            s.exactMods = filter.exactMods();
        }
        if (hide != null) {
            HideFlags flags = HIDE_OPTIONS.get(hide);
            if (flags == null) {
                throw new OptionException("Unknown hide option: " + hide);
            }
            s.excludeAlreadyPlayed = flags.excludeAlreadyPlayed();
            s.excludeRecentPlays = flags.excludeRecentPlays();
        }
        if (status != null) {
            s.beatmapStatus = status;
        }
        if (ranges != null) {
            ranges.forEach((name, value) -> {
                if (value != null && !value.isBlank()) {
                    replaceRange(s, name, parseRange(name, value));
                }
            });
        }
        return s;
    }

    /**
     * Trims and validates a user-provided preset name ({@code 1..24} characters).
     *
     * @param rawName raw Discord option string
     * @return trimmed preset name
     * @throws OptionException if blank or longer than {@link BotPresetRequest#MAX_NAME_LENGTH}
     */
    public static String validatePresetName(String rawName) {
        String trimmed = rawName == null ? "" : rawName.trim();
        if (trimmed.isEmpty()) {
            throw new OptionException("Preset name can't be empty.");
        }
        if (trimmed.length() > BotPresetRequest.MAX_NAME_LENGTH) {
            throw new OptionException("Preset name must be at most " + BotPresetRequest.MAX_NAME_LENGTH + " characters.");
        }
        return trimmed;
    }

    /**
     * Formats a concise, human-readable summary of all non-default filter settings stored in a preset.
     *
     * @param settings preset settings to summarize
     * @return middot-separated summary string, or {@code "Default settings"} if nothing differs from defaults
     */
    public static String summarizePresetSettings(RecommendationSettings settings) {
        RecommendationSettings s = settings != null ? settings : new RecommendationSettings();
        List<String> parts = new ArrayList<>();

        if (s.beatmapStatus != null && !"all".equals(s.beatmapStatus)) {
            String label = s.beatmapStatus.substring(0, 1).toUpperCase(Locale.ROOT) + s.beatmapStatus.substring(1);
            parts.add("Status: " + label);
        }
        if (!s.excludeAlreadyPlayed || s.excludeRecentPlays) {
            parts.add("Hide: " + formatHideSummary(s.excludeAlreadyPlayed, s.excludeRecentPlays));
        }
        appendModSummary(parts, s);
        appendRangeSummary(parts, "Year", s.minYear, s.maxYear, false);
        appendRangeSummary(parts, "Stars", s.minStars, s.maxStars, false);
        appendRangeSummary(parts, "BPM", s.minBpm, s.maxBpm, false);
        appendRangeSummary(parts, "PP", s.minPp, s.maxPp, false);
        appendRangeSummary(parts, "CS", s.minCs, s.maxCs, false);
        appendRangeSummary(parts, "AR", s.minAr, s.maxAr, false);
        appendRangeSummary(parts, "OD", s.minOd, s.maxOd, false);
        appendRangeSummary(parts, "Length", s.minLength, s.maxLength, true);
        appendRangeSummary(parts, "Combo", s.minCombo, s.maxCombo, false);

        return parts.isEmpty() ? "Default settings" : String.join(" · ", parts);
    }

    private static String formatHideSummary(boolean excludePlayed, boolean excludeRecent) {
        if (excludePlayed && excludeRecent) {
            return "Played & recent";
        }
        if (excludeRecent) {
            return "Recent only";
        }
        return "Nothing";
    }

    private static void appendModSummary(List<String> parts, RecommendationSettings s) {
        List<String> mods = s.mods == null ? List.of() : s.mods;
        List<String> excluded = s.excludedMods == null ? Mods.DEFAULT_EXCLUDED_MODS : s.excludedMods;
        if (s.exactMods) {
            parts.add("Exact mods: " + (mods.isEmpty() ? "Any" : String.join("", mods)));
            return;
        }
        if (!mods.isEmpty()) {
            parts.add("Mods: " + String.join(", ", mods));
        }
        if (!new LinkedHashSet<>(excluded).equals(new LinkedHashSet<>(Mods.DEFAULT_EXCLUDED_MODS))) {
            parts.add("Excluded: " + (excluded.isEmpty() ? "None" : String.join(", ", excluded)));
        }
    }

    private static void appendRangeSummary(List<String> parts, String label, Number min, Number max, boolean isLength) {
        if (min == null && max == null) {
            return;
        }
        String minText = min == null ? null : formatSummaryBound(min, isLength);
        String maxText = max == null ? null : formatSummaryBound(max, isLength);
        if (minText != null && maxText != null) {
            parts.add(label + ": " + (minText.equals(maxText) ? minText : minText + "–" + maxText));
        } else if (minText != null) {
            parts.add(label + ": ≥ " + minText);
        } else {
            parts.add(label + ": ≤ " + maxText);
        }
    }

    private static String formatSummaryBound(Number value, boolean isLength) {
        if (isLength) {
            int totalSeconds = (int) Math.round(value.doubleValue());
            return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60);
        }
        double d = value.doubleValue();
        if (d == Math.rint(d)) {
            return Long.toString(Math.round(d));
        }
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private static void replaceRange(RecommendationSettings s, String name, RangeBounds b) {
        Double lo = b.low() == null ? null : b.low().doubleValue();
        Double hi = b.high() == null ? null : b.high().doubleValue();
        switch (name) {
            case "year" -> {
                s.minYear = b.low() == null ? null : b.low().intValue();
                s.maxYear = b.high() == null ? null : b.high().intValue();
            }
            case FILTER_STARS  -> { s.minStars = lo;  s.maxStars = hi; }
            case "bpm"    -> { s.minBpm = lo;    s.maxBpm = hi; }
            case "pp"     -> { s.minPp = lo;     s.maxPp = hi; }
            case "cs"     -> { s.minCs = lo;     s.maxCs = hi; }
            case "ar"     -> { s.minAr = lo;     s.maxAr = hi; }
            case "od"     -> { s.minOd = lo;     s.maxOd = hi; }
            case FILTER_LENGTH -> { s.minLength = lo; s.maxLength = hi; }
            case FILTER_COMBO  -> { s.minCombo = lo;  s.maxCombo = hi; }
            default -> throw new OptionException("Unknown range option: " + name);
        }
    }

    private static <T> T orKeep(T incoming, T existing) {
        return incoming != null ? incoming : existing;
    }

    private static void applyRange(RecommendationSettings s, String name, RangeBounds b) {
        Double lo = b.low() == null ? null : b.low().doubleValue();
        Double hi = b.high() == null ? null : b.high().doubleValue();
        switch (name) {
            case "year" -> {
                s.minYear = orKeep(b.low() == null ? null : b.low().intValue(), s.minYear);
                s.maxYear = orKeep(b.high() == null ? null : b.high().intValue(), s.maxYear);
            }
            case FILTER_STARS  -> { s.minStars = orKeep(lo, s.minStars);   s.maxStars = orKeep(hi, s.maxStars); }
            case "bpm"    -> { s.minBpm = orKeep(lo, s.minBpm);       s.maxBpm = orKeep(hi, s.maxBpm); }
            case "pp"     -> { s.minPp = orKeep(lo, s.minPp);         s.maxPp = orKeep(hi, s.maxPp); }
            case "cs"     -> { s.minCs = orKeep(lo, s.minCs);         s.maxCs = orKeep(hi, s.maxCs); }
            case "ar"     -> { s.minAr = orKeep(lo, s.minAr);         s.maxAr = orKeep(hi, s.maxAr); }
            case "od"     -> { s.minOd = orKeep(lo, s.minOd);         s.maxOd = orKeep(hi, s.maxOd); }
            case FILTER_LENGTH -> { s.minLength = orKeep(lo, s.minLength); s.maxLength = orKeep(hi, s.maxLength); }
            case FILTER_COMBO  -> { s.minCombo = orKeep(lo, s.minCombo);   s.maxCombo = orKeep(hi, s.maxCombo); }
            default -> throw new OptionException("Unknown range option: " + name);
        }
    }

    /**
     * Extracts a numeric osu! beatmap ID from either a bare digit string or any osu.ppy.sh difficulty URL,
     * rejecting beatmapset-only links with a helpful hint.
     *
     * @param raw user-provided beatmap ID or URL
     * @return numeric beatmap ID string
     * @throws OptionException if the input is a beatmapset URL or cannot be recognized
     */
    public static String parseBeatmapId(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (isAllDigits(text)) {
            return text;
        }
        for (Pattern pattern : BEATMAP_URL_PATTERNS) {
            Matcher m = pattern.matcher(text);
            if (m.find()) {
                return m.group(1);
            }
        }
        if (text.contains("osu.ppy.sh/beatmapsets/") || text.contains("osu.ppy.sh/s/")) {
            throw new OptionException(
                    "That's a beatmapset link. Open the difficulty you want and copy that link instead (it ends in `#osu/<id>`).");
        }
        throw new OptionException("Give a beatmap ID or an osu.ppy.sh beatmap link.");
    }

    // ── Markdown & stat formatting ─────────────────────────────────────────────

    /**
     * Escapes Discord markdown metacharacters in arbitrary beatmap metadata strings.
     *
     * @param text raw text (may be {@code null})
     * @return escaped markdown string, or {@code ""} if {@code text} is null/empty
     */
    public static String escapeMarkdown(String text) {
        return (text == null || text.isEmpty()) ? "" : MARKDOWN_SPECIAL.matcher(text).replaceAll(m -> Matcher.quoteReplacement("\\" + m.group(0)));
    }

    /**
     * Builds an osu! beatmap URL when {@code beatmapId} is strictly numeric.
     *
     * @param beatmapId beatmap ID string
     * @return {@code https://osu.ppy.sh/b/<id>}, or {@code null} if non-numeric
     */
    public static String beatmapUrl(String beatmapId) {
        return isAllDigits(beatmapId) ? "https://osu.ppy.sh/b/" + beatmapId : null;
    }

    /**
     * Formats a duration in seconds as {@code m:ss} (rounded to the nearest second).
     *
     * @param seconds beatmap length in seconds
     * @return formatted {@code m:ss} string
     */
    public static String formatLength(double seconds) {
        long total = Math.round(seconds);
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60);
    }

    /**
     * Truncates a floating-point stat toward zero to at most {@code places} decimal digits without trailing zeros.
     *
     * @param value numeric beatmap stat (e.g. AR/OD/CS)
     * @param places maximum decimal places to keep
     * @return clean decimal string
     */
    public static String truncateDecimals(double value, int places) {
        return BigDecimal.valueOf(value).setScale(PRE_TRUNCATE_SCALE, RoundingMode.HALF_UP)
                .setScale(places, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }

    /**
     * Sanitizes a label for use inside Discord {@code [label](url)} links using Unicode lookalikes
     * where backslash escapes break markdown link parsing.
     *
     * @param text raw link label text
     * @return sanitized label safe inside {@code [...](...)}
     */
    public static String linkText(String text) {
        String out = text;
        for (Map.Entry<Character, Character> e : MARKDOWN_LOOKALIKES.entrySet()) {
            char ch = e.getKey();
            // A single emphasis character never opens formatting; substitute only when paired.
            if (out.chars().filter(c -> c == ch).count() >= 2) {
                out = out.replace(ch, e.getValue());
            }
        }
        return hasValidLinkBrackets(out) ? out : out.replace('[', '［').replace(']', '］');
    }

    /** Discord's {@code [label](url)} syntax tolerates balanced brackets up to nesting depth 1. */
    private static boolean hasValidLinkBrackets(String text) {
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '[') depth++;
            else if (ch == ']') depth--;
            if (depth < 0 || depth > 1) return false;
        }
        return depth == 0;
    }

    /**
     * Formats a {@code /classify} embed title ({@code Artist - Title [Version]}), clamping to {@link #EMBED_TITLE_LIMIT}.
     *
     * @param r classifier response payload
     * @return sanitized title fitting within Discord's 256-character embed title limit
     */
    public static String formatBeatmapTitle(BotClassifyResponse r) {
        String full = r.artist() + " - " + r.title() + " [" + r.version() + "]";
        return linkText(full.length() > EMBED_TITLE_LIMIT ? full.substring(0, EMBED_TITLE_LIMIT) : full);
    }

    /**
     * Renders one numbered recommendation entry for a {@code /rec} embed page.
     *
     * @param rank 1-based display rank
     * @param row recommendation row to format
     * @return two-line Discord markdown entry
     */
    public static String formatRecommendation(int rank, Recommendation row) {
        String mods = "NM".equals(row.mods()) ? "NM" : "+" + row.mods();
        String rawName = row.artist() + " - " + row.title();
        String url = beatmapUrl(row.beatmapId());
        String name = url != null ? "[" + linkText(rawName) + "](" + url + ")" : escapeMarkdown(rawName);

        List<String> stats = new ArrayList<>();
        stats.add(String.format(Locale.US, "★%.2f", row.starRating()));
        if (row.pp() != null) {
            stats.add(String.format(Locale.US, "%.0fpp", row.pp()));
        }
        if (row.bpm() != null) {
            stats.add(String.format(Locale.US, "%.0f BPM", row.bpm()));
        }
        stats.add(formatLength(row.lengthSeconds()));
        stats.add("AR" + truncateDecimals(row.ar(), 2) + " OD" + truncateDecimals(row.od(), 2) + " CS" + truncateDecimals(row.circleSize(), 2));
        stats.add("by " + escapeMarkdown(row.creator()));
        return "**" + rank + ".** " + name + " [" + escapeMarkdown(row.version()) + "] **" + mods + "**\n" + String.join(" · ", stats);
    }

    /**
     * Renders a fixed-width Unicode block progress bar for a probability in {@code [0, 1]}.
     *
     * @param probability value in {@code [0, 1]} (clamped if outside range)
     * @param width total bar character width
     * @return string of filled ({@code █}) and light-shade ({@code ░}) characters
     */
    public static String probabilityBar(double probability, int width) {
        int filled = Math.clamp((int) Math.round(probability * width), 0, width);
        return "█".repeat(filled) + "░".repeat(width - filled);
    }

    /**
     * Formats NM1-NM5 classifier probabilities into aligned progress-bar lines and identifies the dominant skill.
     *
     * @param predictions map of {@code NM1}..{@code NM5} to probability values
     * @return dominant skill label and formatted markdown bar lines
     */
    public static FormattedPredictions formatPredictions(Map<String, Double> predictions) {
        String bestLabel = Mods.NM_LABELS.stream()
                .max(Comparator.comparingDouble(label -> predictions.getOrDefault(label, 0.0)))
                .orElse(Mods.NM_LABELS.getFirst());
        int width = Mods.NM_SKILLS.values().stream().mapToInt(String::length).max().orElse(7);
        List<String> lines = new ArrayList<>(Mods.NM_LABELS.size());
        for (String label : Mods.NM_LABELS) {
            double p = predictions.getOrDefault(label, 0.0);
            String skill = Mods.NM_SKILLS.get(label);
            String paddedSkill = skill + " ".repeat(Math.max(0, width - skill.length()));
            String line = String.format(Locale.US, "`%s` %s %5.1f%%", paddedSkill, probabilityBar(p, PROBABILITY_BAR_WIDTH), p * 100.0);
            lines.add(label.equals(bestLabel) ? "**" + line + "**" : line);
        }
        return new FormattedPredictions(Mods.NM_SKILLS.get(bestLabel), String.join("\n", lines));
    }

    /** Formats a player's computed comfort zone stats into a concise single-line summary for Discord embeds. */
    public static String formatProfileComfortZone(PlayerProfile p) {
        List<String> stats = new ArrayList<>();
        if (p.starRatingMean() != null && p.starRatingStd() != null) {
            stats.add(String.format(Locale.US, "★%.2f ± %.2f", p.starRatingMean(), p.starRatingStd()));
        }
        if (p.arMean() != null && p.arStd() != null) {
            stats.add(String.format(Locale.US, "AR %.1f ± %.1f", p.arMean(), p.arStd()));
        }
        if (p.odMean() != null && p.odStd() != null) {
            stats.add(String.format(Locale.US, "OD %.1f ± %.1f", p.odMean(), p.odStd()));
        }
        if (p.bpmMean() != null && p.bpmStd() != null) {
            stats.add(String.format(Locale.US, "%.0f ± %.0f BPM", p.bpmMean(), p.bpmStd()));
        }
        if (p.ppMean() != null && p.ppStd() != null) {
            stats.add(String.format(Locale.US, "%.0f ± %.0f pp", p.ppMean(), p.ppStd()));
        }
        return stats.isEmpty() ? "Not enough plays yet." : String.join(" · ", stats);
    }

    /** Formats a player's top mod preferences into a concise middot-separated summary. */
    public static String formatProfileMods(Map<String, Double> modPreferences) {
        if (modPreferences == null || modPreferences.isEmpty()) {
            return "None";
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Double> e : modPreferences.entrySet()) {
            String modLabel = "NM".equals(e.getKey()) ? "NM" : "+" + e.getKey();
            parts.add(String.format(Locale.US, "**%s** (%.0f%%)", modLabel, e.getValue() * 100.0));
        }
        return String.join(" · ", parts);
    }

    private static boolean isAllDigits(String text) {
        return text != null && !text.isEmpty() && text.chars().allMatch(Character::isDigit);
    }

    private static Map<String, String> orderedMap(String... keyValues) {
        if ((keyValues.length % 2) != 0) {
            throw new IllegalArgumentException("Expected an even number of key/value arguments.");
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
