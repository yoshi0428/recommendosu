package com.recommendosu.bot;

import com.recommendosu.shared.dto.ChangelogEntry;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** {@code /changelog} embed formatter respecting Discord character limits. */
public final class BotChangelog {
    private BotChangelog() {}

    /** Discord per-embed title character limit. */
    public static final int TITLE_LIMIT = 256;
    /** Discord per-embed description character limit. */
    public static final int DESCRIPTION_LIMIT = 4096;
    /** Discord combined character limit across all embeds in one message. */
    public static final int EMBED_TOTAL_LIMIT = 6000;
    /** Maximum number of recent changelog entries shown in a single {@code /changelog} reply. */
    public static final int MAX_ENTRIES = 5;
    public static final String CHANGELOG_URL = "https://recommendosu.com/changelog";
    private static final DateTimeFormatter DISPLAY_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

    /**
     * Title and bullet-list description for one changelog embed.
     *
     * @param title embed title (fits within {@link #TITLE_LIMIT})
     * @param description formatted change bullets (fits within {@link #DESCRIPTION_LIMIT})
     */
    public record EmbedPart(String title, String description) {}

    /**
     * Complete {@code /changelog} reply payload consisting of a header message and zero or more embeds.
     *
     * @param message intro text linking to the full web changelog
     * @param embeds ordered list of embeds fitting within {@link #EMBED_TOTAL_LIMIT}
     */
    public record ChangelogParts(String message, List<EmbedPart> embeds) {}

    /**
     * Formats an ISO-8601 date ({@code YYYY-MM-DD}) as US English long date (e.g. {@code "November 15, 2026"}).
     *
     * @param isoDate ISO-8601 local date string
     * @return human-readable date string
     * @throws java.time.format.DateTimeParseException if {@code isoDate} is not valid ISO-8601
     */
    public static String formatDate(String isoDate) {
        return DISPLAY_DATE.format(LocalDate.parse(isoDate));
    }

    /**
     * Packs up to {@link #MAX_ENTRIES} newest changelog entries into Discord embeds without exceeding
     * Discord's title, description, or 6,000-character combined embed caps.
     *
     * @param entries newest-first changelog entries (may be {@code null} or empty)
     * @return formatted header message and embeds ready for JDA
     */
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
            String text = (entry.changes() == null || entry.changes().isEmpty())
                    ? "-"
                    : entry.changes().stream().map(c -> "\u2022 " + c).collect(Collectors.joining("\n"));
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
        return new ChangelogParts("The latest changes. The full list is at <" + CHANGELOG_URL + ">.", embeds);
    }
}
