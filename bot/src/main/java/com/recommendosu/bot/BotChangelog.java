package com.recommendosu.bot;

import com.recommendosu.shared.dto.ChangelogEntry;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** {@code /changelog} embed formatter producing concise Discord-safe entries within embed limits. */
public final class BotChangelog {
    private BotChangelog() {}

    public static final int TITLE_LIMIT = 256;
    /** Target max length for auto-shortened entries without an explicit Discord summary. */
    public static final int ENTRY_DESCRIPTION_LIMIT = 700;
    public static final int DESCRIPTION_LIMIT = 4096;
    public static final int EMBED_TOTAL_LIMIT = 6000;
    public static final int MAX_ENTRIES = 5;
    public static final String SITE_BASE_URL = "https://recommendosu.com";
    public static final String CHANGELOG_URL = SITE_BASE_URL + "/changelog";

    private static final String READ_MORE_SUFFIX = "\n... [Read full entry](" + CHANGELOG_URL + ")";
    private static final DateTimeFormatter DISPLAY_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
    private static final Pattern INLINE_IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern RELATIVE_LINK = Pattern.compile("\\[([^\\]]+)\\]\\((/[^)\\s]*)\\)");
    private static final Pattern EXTRA_BLANK_LINES = Pattern.compile("\\n{3,}");

    public record EmbedPart(String title, String description) {}
    public record ChangelogParts(String message, List<EmbedPart> embeds) {}

    public static String formatDate(String isoDate) {
        return DISPLAY_DATE.format(LocalDate.parse(isoDate));
    }

    public static ChangelogParts changelogParts(List<ChangelogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return new ChangelogParts("No changes posted yet.", List.of());
        }
        List<EmbedPart> embeds = new ArrayList<>();
        int totalChars = 0;
        for (int i = 0, limit = Math.min(entries.size(), MAX_ENTRIES); i < limit; i++) {
            ChangelogEntry entry = entries.get(i);
            String dateStr = formatDate(entry.date());
            String title = dateStr + ": " + entry.title();
            String text = formatDescription(entry);
            // Spill long titles into the description rather than truncating or rejecting the embed.
            if (title.length() > TITLE_LIMIT) {
                title = dateStr;
                text = entry.title() + "\n" + text;
            }
            int nextTotal = totalChars + title.length() + text.length();
            if (text.length() > DESCRIPTION_LIMIT || nextTotal > EMBED_TOTAL_LIMIT) {
                break;
            }
            totalChars = nextTotal;
            embeds.add(new EmbedPart(title, text));
        }
        if (embeds.isEmpty()) {
            return new ChangelogParts("The newest entry is too long for Discord. Read it at <" + CHANGELOG_URL + ">.", List.of());
        }
        return new ChangelogParts("The latest changes. Read the full changelog at <" + CHANGELOG_URL + ">.", embeds);
    }

    static String formatDescription(ChangelogEntry entry) {
        boolean hasSummary = entry.summary() != null && !entry.summary().isBlank();
        String raw = hasSummary ? entry.summary() : entry.body();
        String cleaned = sanitizeForDiscord(raw);
        if (cleaned.isEmpty()) {
            return "-";
        }
        if (!hasSummary && cleaned.length() > ENTRY_DESCRIPTION_LIMIT) {
            return shortenWithLink(cleaned, ENTRY_DESCRIPTION_LIMIT);
        }
        return cleaned;
    }

    static String sanitizeForDiscord(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        String text = INLINE_IMAGE.matcher(markdown.replace("\r\n", "\n")).replaceAll("");
        text = RELATIVE_LINK.matcher(text).replaceAll("[$1](" + SITE_BASE_URL + "$2)");

        String[] lines = text.split("\n", -1);
        List<String> out = new ArrayList<>(lines.length);
        int i = 0;
        while (i < lines.length) {
            if (isHorizontalRule(lines[i].trim())) {
                i++;
            } else if (isTableHeader(lines, i)) {
                out.add("*(table omitted; see website)*");
                i = skipTable(lines, i);
            } else {
                out.add(lines[i]);
                i++;
            }
        }
        return EXTRA_BLANK_LINES.matcher(String.join("\n", out).trim()).replaceAll("\n\n");
    }

    private static boolean isHorizontalRule(String trimmed) {
        String compact = trimmed.replace(" ", "");
        return compact.length() >= 3 && (compact.chars().allMatch(c -> c == '-')
                || compact.chars().allMatch(c -> c == '*')
                || compact.chars().allMatch(c -> c == '_'));
    }

    private static boolean isTableHeader(String[] lines, int index) {
        if (index + 1 >= lines.length || !lines[index].contains("|")) {
            return false;
        }
        String sep = lines[index + 1].trim();
        return sep.contains("|") && sep.contains("---")
                && sep.chars().allMatch(c -> c == '|' || c == '-' || c == ':' || c == ' ');
    }

    private static int skipTable(String[] lines, int start) {
        int i = start + 2;
        while (i < lines.length && lines[i].contains("|") && !lines[i].isBlank()) {
            i++;
        }
        return i;
    }

    private static String shortenWithLink(String text, int maxChars) {
        int budget = Math.max(1, maxChars - READ_MORE_SUFFIX.length());
        if (text.length() <= budget) {
            return text + READ_MORE_SUFFIX;
        }
        int cut = text.lastIndexOf('\n', budget);
        if (cut < budget / 2) {
            cut = text.lastIndexOf(' ', budget);
        }
        if (cut <= 0) {
            cut = budget;
        }
        return text.substring(0, cut).stripTrailing() + READ_MORE_SUFFIX;
    }
}
