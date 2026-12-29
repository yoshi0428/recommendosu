package com.recommendosu.bot;

import com.recommendosu.shared.Mods;
import com.recommendosu.shared.dto.BotClassifyResponse;
import com.recommendosu.shared.dto.PlayerProfile;
import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Discord markdown, embed title, stat, preset-summary, and probability-bar formatting
 * shared by {@link RecommendOsuBot} and {@link PaginationSession}.
 */
public final class BotFormatter {
    private BotFormatter() {}

    public static final int EMBED_TITLE_LIMIT = BotChangelog.TITLE_LIMIT;

    private static final int PRE_TRUNCATE_SCALE = 9; // Suppresses float artifacts (e.g. 9.299999999999999 -> 9.3) before truncating.
    private static final int PROBABILITY_BAR_WIDTH = 10;
    private static final String YEAR_START_SUFFIX = "-01-01";
    private static final String YEAR_END_SUFFIX = "-12-31";

    private static final Pattern MARKDOWN_SPECIAL = Pattern.compile(
            "([\\\\*_~`|])|^(>(?:>>)?\\s|#{1,3}|\\s*-)", Pattern.MULTILINE
    );

    // Lookalike glyphs substituted inside markdown link labels where backslash escapes break rendering.
    private static final Map<Character, Character> MARKDOWN_LOOKALIKES = Map.of(
            '*', '∗', '_', '＿', '~', '∼', '|', 'ǀ', '`', 'ˋ'
    );

    public record FormattedPredictions(String bestSkill, String lines) {}

    /** Formats a human-readable summary of all non-default filter settings stored in a preset. */
    public static String summarizePresetSettings(RecommendationSettings settings) {
        RecommendationSettings s = settings != null ? settings : new RecommendationSettings();
        List<String> parts = new ArrayList<>();

        Set<String> statuses = s.resolvedBeatmapStatuses();
        if (!statuses.equals(Set.copyOf(Mods.DEFAULT_BEATMAP_STATUSES))) {
            parts.add("Status: " + formatStatusesSummary(statuses));
        }
        if (!s.excludeAlreadyPlayed || s.excludeRecentPlays) {
            parts.add("Hide: " + BotOptions.hideSummaryLabel(s.excludeAlreadyPlayed, s.excludeRecentPlays));
        }
        appendModSummary(parts, s);
        appendDateSummary(parts, s);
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

    /** Formats a single beatmap status code for human display (e.g. {@code "wip"} -> {@code "WIP"}). */
    public static String formatStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        if ("wip".equalsIgnoreCase(status)) {
            return "WIP";
        }
        return status.substring(0, 1).toUpperCase(Locale.ROOT) + status.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String formatStatusesSummary(Set<String> statuses) {
        if (statuses.containsAll(Mods.VALID_BEATMAP_STATUSES)) {
            return "All";
        }
        if (statuses.equals(Set.copyOf(BotOptions.UNRANKED_STATUSES))) {
            return "Unranked";
        }
        List<String> labels = new ArrayList<>();
        for (String status : Mods.BEATMAP_STATUSES) {
            if (statuses.contains(status)) {
                labels.add(formatStatusLabel(status));
            }
        }
        return String.join(", ", labels);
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

    private static String resolveDateBound(String isoDate, Integer legacyYear, String yearSuffix) {
        if (isoDate != null && !isoDate.isBlank()) {
            return isoDate.trim();
        }
        return legacyYear != null ? legacyYear + yearSuffix : null;
    }

    private static String trimYearBoundary(String isoDate, String boundarySuffix) {
        return isoDate.endsWith(boundarySuffix) ? isoDate.substring(0, 4) : isoDate;
    }

    private static void appendDateSummary(List<String> parts, RecommendationSettings s) {
        String min = resolveDateBound(s.minDate, s.minYear, YEAR_START_SUFFIX);
        String max = resolveDateBound(s.maxDate, s.maxYear, YEAR_END_SUFFIX);
        boolean trimMin = min != null && (max == null || max.endsWith(YEAR_END_SUFFIX));
        boolean trimMax = max != null && (min == null || min.endsWith(YEAR_START_SUFFIX));
        String minText = trimMin ? trimYearBoundary(min, YEAR_START_SUFFIX) : min;
        String maxText = trimMax ? trimYearBoundary(max, YEAR_END_SUFFIX) : max;
        appendFormattedRange(parts, "Date", minText, maxText);
    }

    private static void appendRangeSummary(List<String> parts, String label, Number min, Number max, boolean isLength) {
        String minText = min == null ? null : formatSummaryBound(min, isLength);
        String maxText = max == null ? null : formatSummaryBound(max, isLength);
        appendFormattedRange(parts, label, minText, maxText);
    }

    private static void appendFormattedRange(List<String> parts, String label, String minText, String maxText) {
        if (minText == null && maxText == null) {
            return;
        }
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
            return formatLength(value.doubleValue());
        }
        double d = value.doubleValue();
        if (d == Math.rint(d)) {
            return Long.toString(Math.round(d));
        }
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    public static String escapeMarkdown(String text) {
        return (text == null || text.isEmpty())
                ? ""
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

    /** Sanitizes a label for Discord {@code [label](url)} links using Unicode lookalikes where escapes break parsing. */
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

    public static String formatBeatmapTitle(BotClassifyResponse r) {
        String full = r.artist() + " - " + r.title() + " [" + r.version() + "]";
        return linkText(full.length() > EMBED_TITLE_LIMIT ? full.substring(0, EMBED_TITLE_LIMIT) : full);
    }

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
        if (row.status() != null && !"ranked".equalsIgnoreCase(row.status())) {
            stats.add(formatStatusLabel(row.status()));
        }
        stats.add("by " + escapeMarkdown(row.creator()));
        return "**" + rank + ".** " + name + " [" + escapeMarkdown(row.version()) + "] **" + mods + "**\n" + String.join(" · ", stats);
    }

    public static String probabilityBar(double probability, int width) {
        int filled = Math.clamp((int) Math.round(probability * width), 0, width);
        return "█".repeat(filled) + "░".repeat(width - filled);
    }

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

    static boolean isAllDigits(String text) {
        return text != null && !text.isEmpty() && text.chars().allMatch(Character::isDigit);
    }
}
