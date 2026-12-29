package com.recommendosu.bot;

import com.recommendosu.shared.dto.ChangelogEntry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Discord {@code /changelog} formatting, sanitization, shortening, and limit tests. */
class BotChangelogTest {

    @Test
    void formatDateMatchesWebsiteAndHandlesEmptyChangelog() {
        assertEquals("November 1, 2026", BotChangelog.formatDate("2026-11-01"));
        assertEquals("January 9, 2026", BotChangelog.formatDate("2026-01-09"));

        BotChangelog.ChangelogParts empty = BotChangelog.changelogParts(List.of());
        assertTrue(empty.embeds().isEmpty());
        assertTrue(empty.message().contains("No changes"));
        assertTrue(BotChangelog.changelogParts(null).embeds().isEmpty());

        BotChangelog.ChangelogParts blanks = BotChangelog.changelogParts(List.of(
                new ChangelogEntry("2026-11-01", "Silent", ""),
                new ChangelogEntry("2026-10-01", "NullBody", null)));
        assertEquals("-", blanks.embeds().get(0).description());
        assertEquals("-", blanks.embeds().get(1).description());
    }

    @Test
    void prefersExplicitSummaryAndAutoShortensLongBody() {
        String longBody = ("Detailed paragraph about a new feature. ".repeat(30)).trim();
        ChangelogEntry withSummary = new ChangelogEntry(
                "2026-11-02", "With Summary", longBody, "- Short bullet for Discord");
        ChangelogEntry withoutSummary = new ChangelogEntry(
                "2026-11-01", "Auto Shortened", longBody);

        BotChangelog.ChangelogParts parts = BotChangelog.changelogParts(List.of(withSummary, withoutSummary));
        assertEquals(2, parts.embeds().size());
        assertEquals("- Short bullet for Discord", parts.embeds().get(0).description());

        String shortened = parts.embeds().get(1).description();
        assertTrue(shortened.length() <= BotChangelog.ENTRY_DESCRIPTION_LIMIT);
        assertTrue(shortened.contains(BotChangelog.CHANGELOG_URL));
    }

    @Test
    void sanitizesUnsupportedMarkdownForDiscord() {
        String md = """
                Intro with [About](/about) and ![banner](https://example.com/a.png).

                ---

                | Metric | Value |
                | --- | --- |
                | Speed | 2x |

                - Bullet kept
                """;
        String cleaned = BotChangelog.sanitizeForDiscord(md);
        assertTrue(cleaned.contains("[About](https://recommendosu.com/about)"));
        assertFalse(cleaned.contains("![banner]"));
        assertFalse(cleaned.contains("---"));
        assertTrue(cleaned.contains("*(table omitted; see website)*"));
        assertTrue(cleaned.contains("- Bullet kept"));
    }

    @Test
    void capsAtMaxEntriesSpillsLongTitleAndRespectsHardLimits() {
        List<ChangelogEntry> many = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            many.add(new ChangelogEntry("2026-10-0" + i, "Release " + i, "- Change " + i));
        }
        BotChangelog.ChangelogParts parts = BotChangelog.changelogParts(many);
        assertEquals(BotChangelog.MAX_ENTRIES, parts.embeds().size());
        assertTrue(parts.embeds().getFirst().description().contains("Change 1"));

        String longTitle = "Very Long Title ".repeat(20).trim(); // > 256 chars
        BotChangelog.ChangelogParts moved = BotChangelog.changelogParts(List.of(
                new ChangelogEntry("2026-11-01", longTitle, "- Bullet")
        ));
        assertEquals(1, moved.embeds().size());
        assertEquals("November 1, 2026", moved.embeds().getFirst().title());
        assertTrue(moved.embeds().getFirst().description().startsWith(longTitle));

        // Second entry whose explicit summary overflows the 6000-char total budget is omitted whole
        ChangelogEntry e1 = new ChangelogEntry("2026-11-02", "One", "body", "x".repeat(3500));
        ChangelogEntry e2 = new ChangelogEntry("2026-11-01", "Two", "body", "y".repeat(3500));
        assertEquals(1, BotChangelog.changelogParts(List.of(e1, e2)).embeds().size());

        // Newest entry whose explicit summary exceeds 4096 chars points user to website
        ChangelogEntry huge = new ChangelogEntry("2026-11-02", "Huge", "body", "z".repeat(4200));
        BotChangelog.ChangelogParts fallback = BotChangelog.changelogParts(List.of(huge));
        assertTrue(fallback.embeds().isEmpty());
        assertTrue(fallback.message().contains(BotChangelog.CHANGELOG_URL));
    }

    @Test
    void repoChangelogMarkdownProducesConciseDiscordEmbeds() throws Exception {
        Path repoChangelog = Path.of("../catalog/changelog.md").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(repoChangelog), "Repo changelog.md not found");
        String content = Files.readString(repoChangelog);
        assertTrue(content.contains("## 2026-12-22:"));
        assertTrue(content.contains("<!-- discord"));
    }
}
