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

    public static final int TITLE_LIMIT = 256;
    public static final int DESCRIPTION_LIMIT = 4096;
    public static final int EMBED_TOTAL_LIMIT = 6000;
    public static final int MAX_ENTRIES = 5;
    public static final String CHANGELOG_URL = "https://recommendosu.com/changelog";
    private static final DateTimeFormatter DISPLAY_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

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
            String text = (entry.changes() == null || entry.changes().isEmpty())
                    ? "-"
                    : entry.changes().stream().map(c -> "• " + c).collect(Collectors.joining("\n"));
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
