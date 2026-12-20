package com.recommendosu.bot;

import tools.jackson.core.type.TypeReference;
import com.recommendosu.shared.JsonSupport;
import com.recommendosu.shared.dto.ChangelogEntry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mirrors {@code tests/test_changelog.py} Discord bot formatting and limit tests.
 */
class BotChangelogTest {

    @Test
    void formatDateMatchesWebsiteAndHandlesEmptyChangelog() {
        assertEquals("November 1, 2026", BotChangelog.formatDate("2026-11-01"));
        assertEquals("January 9, 2026", BotChangelog.formatDate("2026-01-09"));

        BotChangelog.ChangelogParts empty = BotChangelog.changelogParts(List.of());
        assertTrue(empty.embeds().isEmpty());
        assertTrue(empty.message().contains("No changes"));
        assertTrue(BotChangelog.changelogParts(null).embeds().isEmpty());

        BotChangelog.ChangelogParts noBullets = BotChangelog.changelogParts(List.of(
                new ChangelogEntry("2026-11-01", "Silent", List.of()),
                new ChangelogEntry("2026-10-01", "NullChanges", null)));
        assertEquals("-", noBullets.embeds().get(0).description());
        assertEquals("-", noBullets.embeds().get(1).description());
    }

    @Test
    void eachEntryIsOneEmbedCappedAtMaxEntriesAndLongEntryStaysContiguous() {
        List<ChangelogEntry> many = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            many.add(new ChangelogEntry("2026-10-0" + i, "Release " + i, List.of("Change " + i)));
        }
        BotChangelog.ChangelogParts parts = BotChangelog.changelogParts(many);
        assertEquals(BotChangelog.MAX_ENTRIES, parts.embeds().size());
        assertTrue(parts.embeds().getFirst().description().contains("Change 1"));

        // Long entry under 4096 chars stays as one embed description without gaps
        List<String> items = new ArrayList<>();
        for (int i = 0; i < 40; i++) items.add("Item " + i + " with details");
        BotChangelog.ChangelogParts longParts = BotChangelog.changelogParts(List.of(
                new ChangelogEntry("2026-11-01", "Big Update", items)
        ));
        assertEquals(1, longParts.embeds().size());
        assertTrue(longParts.embeds().getFirst().description().contains("Item 39"));
    }

    @Test
    void longTitleMovesIntoDescriptionAndOversizedEntriesHandledCleanly() {
        String longTitle = "Very Long Title ".repeat(20).trim(); // > 256 chars
        BotChangelog.ChangelogParts moved = BotChangelog.changelogParts(List.of(
                new ChangelogEntry("2026-11-01", longTitle, List.of("Bullet"))
        ));
        assertEquals(1, moved.embeds().size());
        assertEquals("November 1, 2026", moved.embeds().getFirst().title());
        assertTrue(moved.embeds().getFirst().description().startsWith(longTitle));

        // Second entry that overflows 6000-char total budget is omitted whole
        ChangelogEntry e1 = new ChangelogEntry("2026-11-02", "One", List.of("x".repeat(3500)));
        ChangelogEntry e2 = new ChangelogEntry("2026-11-01", "Two", List.of("y".repeat(3500)));
        BotChangelog.ChangelogParts capped = BotChangelog.changelogParts(List.of(e1, e2));
        assertEquals(1, capped.embeds().size());

        // Newest entry exceeding 4096 chars points user to website
        ChangelogEntry huge = new ChangelogEntry("2026-11-02", "Huge", List.of("z".repeat(4200)));
        BotChangelog.ChangelogParts fallback = BotChangelog.changelogParts(List.of(huge));
        assertTrue(fallback.embeds().isEmpty());
        assertTrue(fallback.message().contains(BotChangelog.CHANGELOG_URL));
    }

    @Test
    void newestEntryOfRepositoryChangelogShowsInFull() throws Exception {
        Path repoChangelog = Path.of("../catalog/changelog.json").toAbsolutePath().normalize();
        Assumptions.assumeTrue(Files.isRegularFile(repoChangelog), "Repo changelog.json not found");

        List<ChangelogEntry> entries = JsonSupport.MAPPER.readValue(
                Files.readString(repoChangelog), new TypeReference<>() {});
        entries = entries.stream()
                .sorted(Comparator.comparing(ChangelogEntry::date).reversed())
                .toList();

        BotChangelog.ChangelogParts parts = BotChangelog.changelogParts(entries);
        assertFalse(parts.embeds().isEmpty(), "Newest repo changelog entry should fit in Discord");
        for (String change : entries.getFirst().changes()) {
            assertTrue(parts.embeds().getFirst().description().contains(change));
        }
    }
}
