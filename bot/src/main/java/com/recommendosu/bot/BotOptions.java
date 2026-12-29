package com.recommendosu.bot;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.PresetRequest;
import com.recommendosu.shared.dto.RecommendationSettings;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Discord slash-command option parsing and {@link RecommendationSettings} construction. */
public final class BotOptions {
    private BotOptions() {}

    public record HideFlags(boolean excludeAlreadyPlayed, boolean excludeRecentPlays) {}

    private record HideOption(String code, String choiceLabel, String summaryLabel, HideFlags flags) {}

    private static final String HIDE_NOTHING = "Nothing";

    private static final List<HideOption> HIDE_SPECS = List.of(
            new HideOption("played", "Already played", "Already played", new HideFlags(true, false)),
            new HideOption("played_recent", "Already played and recent plays", "Played & recent", new HideFlags(true, true)),
            new HideOption("recent", "Recent plays only", "Recent only", new HideFlags(false, true)),
            new HideOption("none", HIDE_NOTHING, HIDE_NOTHING, new HideFlags(false, false))
    );

    public static final Map<String, HideFlags> HIDE_OPTIONS =
            Collections.unmodifiableMap(hideMap(HideOption::code, HideOption::flags));
    private static final String FILTER_STARS = "stars";
    private static final String FILTER_LENGTH = "length";
    private static final String FILTER_COMBO = "combo";

    /** Ordered Discord slash-command choice labels -> option values for {@code /rec hide}. */
    public static final Map<String, String> HIDE_CHOICES =
            Collections.unmodifiableMap(hideMap(HideOption::choiceLabel, HideOption::code));

    private static <T> Map<String, T> hideMap(Function<HideOption, String> keyFn, Function<HideOption, T> valueFn) {
        Map<String, T> map = LinkedHashMap.newLinkedHashMap(HIDE_SPECS.size());
        for (HideOption spec : HIDE_SPECS) {
            map.put(keyFn.apply(spec), valueFn.apply(spec));
        }
        return map;
    }

    static String hideSummaryLabel(boolean excludePlayed, boolean excludeRecent) {
        HideFlags target = new HideFlags(excludePlayed, excludeRecent);
        for (HideOption spec : HIDE_SPECS) {
            if (spec.flags().equals(target)) {
                return spec.summaryLabel();
            }
        }
        return HIDE_NOTHING;
    }
    /** Unranked beatmap statuses selected by the {@code unranked} shortcut in {@code /rec status}. */
    public static final List<String> UNRANKED_STATUSES = List.of("qualified", "pending", "wip", "graveyard");
    /** Slash-command range filter option names supported by {@code /rec}. */
    public static final List<String> RANGE_FILTER_NAMES = List.of("date", FILTER_STARS, "bpm", "pp", "cs", "ar", "od", FILTER_LENGTH, FILTER_COMBO);

    private static final Pattern RELATIVE_DATE_PATTERN = Pattern.compile("^(?:last)?(\\d+)([dmy])$");
    private static final Pattern YEAR_RANGE_PATTERN = Pattern.compile("^(\\d{4})?-(\\d{4})?$");
    private static final Pattern YEAR_PATTERN = Pattern.compile("^\\d{4}$");
    private static final Pattern YEAR_MONTH_PATTERN = Pattern.compile("^\\d{4}-\\d{2}$");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final String[] EMPTY_RANGE_PARTS = new String[0];

    private static final List<Pattern> BEATMAP_URL_PATTERNS = List.of(
            Pattern.compile("osu\\.ppy\\.sh/(?:b|beatmaps)/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/beatmapsets/\\d+/?#\\w+/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/p/beatmap\\?b=(\\d+)"));

    /** User-facing validation error raised when a Discord command option cannot be parsed. */
    public static final class OptionException extends IllegalArgumentException {
        public OptionException(String message) { super(message); }
    }

    public record ParsedMods(List<String> required, List<String> excluded, List<String> allowed, boolean exact) {}

    public record ModFilter(List<String> mods, List<String> excludedMods, boolean exactMods) {}

    public record RangeBounds(Number low, Number high) {}

    public record DateBounds(String minDate, String maxDate) {}

    private enum RangeOperator { LOWER_BOUND, UPPER_BOUND }
    private record ParsedOperator(RangeOperator operator, String operand) {}

    // ── Option parsing ─────────────────────────────────────────────────────────

    /** Parses a {@code /rec mods} expression ({@code HDDT}, {@code -DT}, {@code ~FL}, {@code =HDDT}). */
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

    /** Resolves {@code /rec mods} and {@code exact_mods} against default exclusions and valid combinations. */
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

    /** Parses a range expression (e.g. {@code 5.5-6.5}, {@code 200+}, {@code <9.5}, {@code 1:30-3:00}). */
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

    /** Converts parsed Discord {@code /rec} options into a {@link RecommendationSettings} payload. */
    public static RecommendationSettings buildSettings(Long playerId, String mods, Boolean exactMods, String hide, String status, Map<String, String> ranges) {
        RecommendationSettings s = new RecommendationSettings();
        s.playerId = playerId;
        applyModFilter(s, mods, exactMods);
        applyCommonOptions(s, hide, status, ranges);
        return s;
    }

    /** Clones a saved preset's settings and applies explicit {@code /rec} override options on top. */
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
            s = (base != null ? base : new RecommendationSettings()).deepCopy();
        } catch (IllegalArgumentException e) {
            throw new OptionException("Saved preset settings could not be loaded: " + e.getMessage());
        }
        s.playerId = null;

        if (mods != null || exactMods != null) {
            applyModFilter(s, mods, exactMods);
        }
        applyCommonOptions(s, hide, status, ranges);
        return s;
    }

    private static void applyModFilter(RecommendationSettings s, String mods, Boolean exactMods) {
        ModFilter filter = modSettings(mods, exactMods);
        s.mods = new ArrayList<>(filter.mods());
        s.excludedMods = new ArrayList<>(filter.excludedMods());
        s.exactMods = filter.exactMods();
    }

    /**
     * Parses a {@code /rec date} expression supporting relative shortcuts ({@code 30d}, {@code 3m}, {@code 1y}),
     * year/month/day tokens ({@code 2024}, {@code 2025-11}, {@code 2025-11-15}), open bounds ({@code 2024+},
     * {@code >=2025-01-01}, {@code <2024-06-01}), and ranges ({@code 2015-2020}, {@code 2025-01-01..2026-01-01}).
     */
    public static DateBounds parseDateRange(String text) {
        return parseDateRange(text, LocalDate.now(ZoneOffset.UTC));
    }

    static DateBounds parseDateRange(String text, LocalDate today) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            throw invalidDateException(text);
        }
        DateBounds relative = tryParseRelativeDate(trimmed, today);
        if (relative != null) {
            return relative;
        }
        DateBounds parsed = parseAbsoluteDateRange(trimmed);
        if (parsed.minDate() != null && parsed.maxDate() != null
                && LocalDate.parse(parsed.minDate()).isAfter(LocalDate.parse(parsed.maxDate()))) {
            throw new OptionException("`date: " + text + "` goes from high to low.");
        }
        return parsed;
    }

    private static DateBounds tryParseRelativeDate(String trimmed, LocalDate today) {
        String compactLower = trimmed.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        Matcher m = RELATIVE_DATE_PATTERN.matcher(compactLower);
        if (!m.matches()) {
            return null;
        }
        int amount;
        try {
            amount = Integer.parseInt(m.group(1));
        } catch (NumberFormatException _) {
            throw invalidDateException(trimmed);
        }
        if (amount < 1) {
            throw invalidDateException(trimmed);
        }
        LocalDate start = switch (m.group(2).charAt(0)) {
            case 'd' -> today.minusDays(amount);
            case 'm' -> today.minusMonths(amount);
            default -> today.minusYears(amount);
        };
        LocalDate floor = LocalDate.of(Mods.MIN_BEATMAP_YEAR, 1, 1);
        return new DateBounds((start.isBefore(floor) ? floor : start).toString(), null);
    }

    private static DateBounds parseAbsoluteDateRange(String trimmed) {
        String compact = trimmed.replaceAll("\\s+", "");
        ParsedOperator op = extractOperator(compact);
        if (op != null) {
            return op.operator() == RangeOperator.LOWER_BOUND
                    ? new DateBounds(parseDateBound(op.operand(), true, trimmed), null)
                    : new DateBounds(null, parseDateBound(op.operand(), false, trimmed));
        }
        String[] rangeParts = splitDateRangeParts(trimmed, compact);
        if (rangeParts.length == 2) {
            String lo = rangeParts[0].isEmpty() ? null : parseDateBound(rangeParts[0], true, trimmed);
            String hi = rangeParts[1].isEmpty() ? null : parseDateBound(rangeParts[1], false, trimmed);
            return new DateBounds(lo, hi);
        }
        return new DateBounds(parseDateBound(compact, true, trimmed), parseDateBound(compact, false, trimmed));
    }

    private static String[] splitDateRangeParts(String trimmed, String compact) {
        int dots = compact.indexOf("..");
        if (dots >= 0) {
            String left = compact.substring(0, dots);
            String right = compact.substring(dots + 2);
            if (left.isEmpty() && right.isEmpty()) {
                throw invalidDateException(trimmed);
            }
            return new String[]{left, right};
        }
        String singleSpaced = trimmed.replaceAll("\\s+", " ");
        int toIdx = singleSpaced.toLowerCase(Locale.ROOT).indexOf(" to ");
        if (toIdx >= 0) {
            return new String[]{singleSpaced.substring(0, toIdx).trim(), singleSpaced.substring(toIdx + 4).trim()};
        }
        Matcher ym = YEAR_RANGE_PATTERN.matcher(compact);
        if (ym.matches()) {
            String left = ym.group(1) == null ? "" : ym.group(1);
            String right = ym.group(2) == null ? "" : ym.group(2);
            if (left.isEmpty() && right.isEmpty()) {
                throw invalidDateException(trimmed);
            }
            return new String[]{left, right};
        }
        return EMPTY_RANGE_PARTS;
    }

    private static String parseDateBound(String token, boolean isStart, String rawInput) {
        LocalDate resolved;
        try {
            if (YEAR_PATTERN.matcher(token).matches()) {
                int yr = Integer.parseInt(token);
                resolved = isStart ? LocalDate.of(yr, 1, 1) : LocalDate.of(yr, 12, 31);
            } else if (YEAR_MONTH_PATTERN.matcher(token).matches()) {
                YearMonth ym = YearMonth.parse(token);
                resolved = isStart ? ym.atDay(1) : ym.atEndOfMonth();
            } else if (ISO_DATE_PATTERN.matcher(token).matches()) {
                resolved = LocalDate.parse(token);
            } else {
                throw invalidDateException(rawInput);
            }
        } catch (DateTimeParseException | NumberFormatException _) {
            throw invalidDateException(rawInput);
        }
        int maxYear = Mods.maxBeatmapYear();
        if (resolved.getYear() < Mods.MIN_BEATMAP_YEAR || resolved.getYear() > maxYear) {
            throw new OptionException("Dates go from " + Mods.MIN_BEATMAP_YEAR + " to " + maxYear + ".");
        }
        return resolved.toString();
    }

    private static OptionException invalidDateException(String rawText) {
        return new OptionException(
                "Can't read `date: " + rawText + "`. Use e.g. `30d`, `3m`, `1y`, `2024`, `2020-2025`, `2025-10..2026-01`, or `>=2025-06-01`.");
    }

    private static void applyCommonOptions(
            RecommendationSettings s, String hide, String status, Map<String, String> ranges
    ) {
        if (hide != null) {
            HideFlags flags = HIDE_OPTIONS.get(hide);
            if (flags == null) {
                throw new OptionException("Unknown hide option: " + hide);
            }
            s.excludeAlreadyPlayed = flags.excludeAlreadyPlayed();
            s.excludeRecentPlays = flags.excludeRecentPlays();
        }
        if (status != null && !status.isBlank()) {
            s.beatmapStatuses = new ArrayList<>(parseStatuses(status));
        }
        if (ranges != null) {
            ranges.forEach((name, value) -> {
                if (value != null && !value.isBlank()) {
                    if ("date".equals(name)) {
                        DateBounds db = parseDateRange(value);
                        s.minDate = db.minDate();
                        s.maxDate = db.maxDate();
                        s.minYear = null;
                        s.maxYear = null;
                    } else {
                        replaceRange(s, name, parseRange(name, value));
                    }
                }
            });
        }
    }

    /** Parses a multi-select {@code /rec status} expression (statuses plus {@code all}/{@code unranked}/{@code default}). */
    public static List<String> parseStatuses(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new OptionException("Status filter can't be empty.");
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (String token : raw.trim().split("[\\s,+]+")) {
            String key = token.toLowerCase(Locale.ROOT);
            if (key.isEmpty()) {
                continue;
            }
            if ("all".equals(key)) {
                selected.addAll(Mods.BEATMAP_STATUSES);
            } else if ("unranked".equals(key)) {
                selected.addAll(UNRANKED_STATUSES);
            } else if ("default".equals(key)) {
                selected.addAll(Mods.DEFAULT_BEATMAP_STATUSES);
            } else if (Mods.VALID_BEATMAP_STATUSES.contains(key)) {
                selected.add(key);
            } else {
                throw new OptionException(
                        "Unknown status `" + token + "`. Use: " + String.join(", ", Mods.BEATMAP_STATUSES)
                                + ", unranked, or all.");
            }
        }
        if (selected.isEmpty()) {
            throw new OptionException("Status filter can't be empty.");
        }
        return Mods.BEATMAP_STATUSES.stream().filter(selected::contains).toList();
    }

    public static String validatePresetName(String rawName) {
        try {
            return PresetRequest.normalizeName(rawName);
        } catch (IllegalArgumentException e) {
            throw new OptionException(e.getMessage());
        }
    }

    private static void replaceRange(RecommendationSettings s, String name, RangeBounds b) {
        Double lo = b.low() == null ? null : b.low().doubleValue();
        Double hi = b.high() == null ? null : b.high().doubleValue();
        switch (name) {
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

    /** Extracts a numeric osu! beatmap ID from a bare ID or osu.ppy.sh difficulty URL. */
    public static String parseBeatmapId(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (BotFormatter.isAllDigits(text)) {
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

    static Map<String, Object> orderedMap(Object... keyValues) {
        if ((keyValues.length % 2) != 0) {
            throw new IllegalArgumentException("Expected an even number of key/value arguments.");
        }
        Map<String, Object> map = LinkedHashMap.newLinkedHashMap(keyValues.length / 2);
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
