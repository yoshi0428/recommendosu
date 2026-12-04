package com.recommendosu.bot;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure option parsing and Discord markdown formatting for {@code /rec} and {@code /classify}. */
public final class BotOptions {
    private BotOptions() {}

    public record HideFlags(boolean excludeAlreadyPlayed, boolean excludeRecentPlays) {}

    public static final Map<String, HideFlags> HIDE_OPTIONS = Map.of(
            "played", new HideFlags(true, false),
            "played_recent", new HideFlags(true, true),
            "recent", new HideFlags(false, true),
            "none", new HideFlags(false, false));
    public static final Map<String, String> HIDE_CHOICES = orderedMap(
            "Already played", "played",
            "Already played and recent plays", "played_recent",
            "Recent plays only", "recent",
            "Nothing", "none");
    public static final Map<String, String> STATUS_CHOICES = orderedMap(
            "All", "all", "Ranked", "ranked", "Loved", "loved");
    public static final List<String> RANGE_FILTER_NAMES = List.of(
            "year", "stars", "bpm", "pp", "cs", "ar", "od", "length", "combo");
    public static final int EMBED_TITLE_LIMIT = BotChangelog.TITLE_LIMIT;

    private static final int PRE_TRUNCATE_SCALE = 9; // Suppresses float artifacts (e.g. 9.299999999999999 -> 9.3) before truncating.
    private static final int PROBABILITY_BAR_WIDTH = 10;

    private static final List<Pattern> BEATMAP_URL_PATTERNS = List.of(
            Pattern.compile("osu\\.ppy\\.sh/(?:b|beatmaps)/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/beatmapsets/\\d+/?#\\w+/(\\d+)"),
            Pattern.compile("osu\\.ppy\\.sh/p/beatmap\\?b=(\\d+)"));
    private static final Pattern MARKDOWN_SPECIAL = Pattern.compile(
            "([\\\\*_~`|])|^(>(?:>>)?\\s|#{1,3}|\\s*-)", Pattern.MULTILINE);
    // Lookalike glyphs substituted inside markdown link labels where backslash escapes break rendering.
    private static final Map<Character, Character> MARKDOWN_LOOKALIKES = Map.of(
            '*', '\u2217', '_', '\uff3f', '~', '\u223c', '|', '\u01c0', '`', '\u02cb');

    public static final class OptionException extends IllegalArgumentException {
        public OptionException(String message) { super(message); }
    }

    public record ParsedMods(List<String> required, List<String> excluded, List<String> allowed, boolean exact) {}
    public record ModFilter(List<String> mods, List<String> excludedMods, boolean exactMods) {}
    public record RangeBounds(Number low, Number high) {}
    public record FormattedPredictions(String bestSkill, String lines) {}

    private enum RangeOperator { LOWER_BOUND, UPPER_BOUND }
    private record ParsedOperator(RangeOperator operator, String operand) {}

    // ── Option parsing ─────────────────────────────────────────────────────────

    public static ParsedMods parseMods(String text) {
        List<String> required = new ArrayList<>(), excluded = new ArrayList<>(), allowed = new ArrayList<>();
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

    public static ModFilter modSettings(String text, Boolean exactOpt) {
        ParsedMods parsed = parseMods(text);
        if (Boolean.TRUE.equals(exactOpt) || parsed.exact()) {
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

    public static RangeBounds parseRange(String name, String text) {
        String compact = text.replaceAll("\\s+", "");
        ParsedOperator op = extractOperator(compact);
        RangeBounds bounds;
        if (op != null) {
            Number bound = parseBoundOrThrow(name, text, op.operand());
            bounds = op.operator() == RangeOperator.LOWER_BOUND ? new RangeBounds(bound, null) : new RangeBounds(null, bound);
        } else if (compact.contains("-")) {
            int dash = compact.indexOf('-');
            String lowText = compact.substring(0, dash), highText = compact.substring(dash + 1);
            if (lowText.isEmpty() && highText.isEmpty()) {
                throw invalidRangeException(name, text);
            }
            bounds = new RangeBounds(
                    lowText.isEmpty() ? null : parseBoundOrThrow(name, text, lowText),
                    highText.isEmpty() ? null : parseBoundOrThrow(name, text, highText));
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
                case "combo" -> parseInteger(boundText);
                case "length" -> parseLength(boundText);
                default -> parseNumber(boundText);
            };
        } catch (NumberFormatException e) {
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
        if (year < Mods.MIN_BEATMAP_YEAR || year > Mods.MAX_BEATMAP_YEAR) {
            throw new OptionException("Years go from " + Mods.MIN_BEATMAP_YEAR + " to " + Mods.MAX_BEATMAP_YEAR + ".");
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

    public static RecommendationSettings buildSettings(
            Long playerId, String mods, Boolean exactMods, String hide, String status, Map<String, String> ranges) {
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
            case "stars"  -> { s.minStars = orKeep(lo, s.minStars);   s.maxStars = orKeep(hi, s.maxStars); }
            case "bpm"    -> { s.minBpm = orKeep(lo, s.minBpm);       s.maxBpm = orKeep(hi, s.maxBpm); }
            case "pp"     -> { s.minPp = orKeep(lo, s.minPp);         s.maxPp = orKeep(hi, s.maxPp); }
            case "cs"     -> { s.minCs = orKeep(lo, s.minCs);         s.maxCs = orKeep(hi, s.maxCs); }
            case "ar"     -> { s.minAr = orKeep(lo, s.minAr);         s.maxAr = orKeep(hi, s.maxAr); }
            case "od"     -> { s.minOd = orKeep(lo, s.minOd);         s.maxOd = orKeep(hi, s.maxOd); }
            case "length" -> { s.minLength = orKeep(lo, s.minLength); s.maxLength = orKeep(hi, s.maxLength); }
            case "combo"  -> { s.minCombo = orKeep(lo, s.minCombo);   s.maxCombo = orKeep(hi, s.maxCombo); }
            default -> throw new OptionException("Unknown range option: " + name);
        }
    }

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

    public static String escapeMarkdown(String text) {
        return (text == null || text.isEmpty()) ? ""
                : MARKDOWN_SPECIAL.matcher(text).replaceAll(m -> Matcher.quoteReplacement("\\" + m.group(0)));
    }

    public static String beatmapUrl(String beatmapId) {
        return isAllDigits(beatmapId) ? "https://osu.ppy.sh/b/" + beatmapId : null;
    }

    public static String formatLength(double seconds) {
        long total = Math.round(seconds);
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60);
    }

    public static String truncateDecimals(double value, int places) {
        return BigDecimal.valueOf(value).setScale(PRE_TRUNCATE_SCALE, RoundingMode.HALF_UP)
                .setScale(places, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }

    public static String linkText(String text) {
        String out = text;
        for (Map.Entry<Character, Character> e : MARKDOWN_LOOKALIKES.entrySet()) {
            char ch = e.getKey();
            if (out.chars().filter(c -> c == ch).count() >= 2) {
                out = out.replace(ch, e.getValue());
            }
        }
        return hasValidLinkBrackets(out) ? out : out.replace('[', '\uff3b').replace(']', '\uff3d');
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

    public static String formatBeatmapTitle(BotClassifyResponse r) {
        String full = r.artist() + " - " + r.title() + " [" + r.version() + "]";
        return linkText(full.length() > EMBED_TITLE_LIMIT ? full.substring(0, EMBED_TITLE_LIMIT) : full);
    }

    public static String formatRecommendation(int rank, Recommendation row) {
        String mods = "NM".equals(row.mods()) ? "NM" : "+" + row.mods();
        String rawName = row.artist() + " - " + row.title(), url = beatmapUrl(row.beatmapId());
        String name = url != null ? "[" + linkText(rawName) + "](" + url + ")" : escapeMarkdown(rawName);

        List<String> stats = new ArrayList<>();
        stats.add(String.format(Locale.US, "\u2605%.2f", row.starRating()));
        if (row.pp() != null) {
            stats.add(String.format(Locale.US, "%.0fpp", row.pp()));
        }
        if (row.bpm() != null) {
            stats.add(String.format(Locale.US, "%.0f BPM", row.bpm()));
        }
        stats.add(formatLength(row.lengthSeconds()));
        stats.add("AR" + truncateDecimals(row.ar(), 2) + " OD" + truncateDecimals(row.od(), 2) + " CS" + truncateDecimals(row.circleSize(), 2));
        stats.add("by " + escapeMarkdown(row.creator()));
        return "**" + rank + ".** " + name + " [" + escapeMarkdown(row.version()) + "] **" + mods + "**\n"
                + String.join(" \u00b7 ", stats);
    }

    public static String probabilityBar(double probability, int width) {
        int filled = Math.clamp((int) Math.round(probability * width), 0, width);
        return "\u2588".repeat(filled) + "\u2591".repeat(width - filled);
    }

    public static FormattedPredictions formatPredictions(Map<String, Double> predictions) {
        String bestLabel = Mods.NM_LABELS.stream()
                .max((a, b) -> Double.compare(predictions.getOrDefault(a, 0.0), predictions.getOrDefault(b, 0.0)))
                .orElse(Mods.NM_LABELS.getFirst());
        int width = Mods.NM_SKILLS.values().stream().mapToInt(String::length).max().orElse(7);
        List<String> lines = new ArrayList<>(Mods.NM_LABELS.size());
        for (String label : Mods.NM_LABELS) {
            double p = predictions.getOrDefault(label, 0.0);
            String line = "`" + String.format(Locale.US, "%-" + width + "s", Mods.NM_SKILLS.get(label)) + "` "
                    + probabilityBar(p, PROBABILITY_BAR_WIDTH) + String.format(Locale.US, " %5.1f%%", p * 100.0);
            lines.add(label.equals(bestLabel) ? "**" + line + "**" : line);
        }
        return new FormattedPredictions(Mods.NM_SKILLS.get(bestLabel), String.join("\n", lines));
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
        return Collections.unmodifiableMap(map);
    }
}
