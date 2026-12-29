package com.recommendosu.backend.system;

import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.shared.dto.ChangelogEntry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads {@code catalog/changelog.md} dynamically on each request so edits to the mounted
 * volume appear immediately without restarting the backend.
 *
 * <p>Entries start with {@code ## YYYY-MM-DD: title} (or {@code ## YYYY-MM-DD - title}).
 * Everything until the next {@code ## } heading is the website Markdown {@code body}, except an
 * optional {@code <!-- discord ... -->} comment block which is extracted as the concise Discord
 * {@code summary}.
 */
@Service
public class ChangelogService {
    private static final Pattern ENTRY_HEADING = Pattern.compile("^##[ \\t]+(\\S+)[ \\t]*[:-][ \\t]+(\\S.*)$");
    private static final Pattern EXTRA_BLANK_LINES = Pattern.compile("\\n{3,}");
    private static final String COMMENT_OPEN = "<!--";
    private static final String COMMENT_CLOSE = "-->";
    private static final String DISCORD_TAG = "discord";

    private final Path changelogPath;

    @Autowired
    public ChangelogService(RecommendOsuProperties props) {
        this(props.changelogFile());
    }

    public ChangelogService(Path changelogPath) {
        this.changelogPath = changelogPath;
    }

    /**
     * Reads, validates, and sorts all changelog entries newest-first by ISO-8601 date.
     *
     * @return sorted list of entries, or an empty list if the changelog file does not exist
     * @throws IOException if the file cannot be read
     * @throws IllegalArgumentException if any {@code ## } heading is malformed
     * @throws java.time.format.DateTimeParseException if any entry date is not valid {@code YYYY-MM-DD}
     */
    public List<ChangelogEntry> readChangelog() throws IOException {
        if (!Files.isRegularFile(changelogPath)) {
            return List.of();
        }
        return parseMarkdown(Files.readString(changelogPath));
    }

    /** Parses a Markdown changelog document into newest-first {@link ChangelogEntry} records. */
    public static List<ChangelogEntry> parseMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        record DatedEntry(LocalDate date, ChangelogEntry entry) {}

        List<DatedEntry> parsed = new ArrayList<>();
        LocalDate currentDate = null;
        String currentTitle = null;
        StringBuilder currentBody = new StringBuilder();

        for (String line : markdown.replace("\r\n", "\n").split("\n", -1)) {
            if (line.startsWith("## ")) {
                if (currentDate != null) {
                    parsed.add(new DatedEntry(currentDate, buildEntry(currentDate, currentTitle, currentBody.toString())));
                }
                Matcher m = ENTRY_HEADING.matcher(line.trim());
                if (!m.matches()) {
                    throw new IllegalArgumentException("Invalid changelog heading (expected '## YYYY-MM-DD: title'): " + line);
                }
                currentDate = LocalDate.parse(m.group(1));
                currentTitle = m.group(2).trim();
                currentBody.setLength(0);
            } else if (currentDate != null) {
                currentBody.append(line).append('\n');
            }
        }
        if (currentDate != null) {
            parsed.add(new DatedEntry(currentDate, buildEntry(currentDate, currentTitle, currentBody.toString())));
        }

        parsed.sort(Comparator.comparing(DatedEntry::date).reversed());
        return parsed.stream().map(DatedEntry::entry).toList();
    }

    private static ChangelogEntry buildEntry(LocalDate date, String title, String rawBody) {
        StringBuilder bodyOut = new StringBuilder(rawBody.length());
        String summary = null;
        int pos = 0;
        while (pos < rawBody.length()) {
            int open = rawBody.indexOf(COMMENT_OPEN, pos);
            int close = open >= 0 ? rawBody.indexOf(COMMENT_CLOSE, open + COMMENT_OPEN.length()) : -1;
            if (close < 0) {
                bodyOut.append(rawBody, pos, rawBody.length());
                break;
            }
            String inner = rawBody.substring(open + COMMENT_OPEN.length(), close).stripLeading();
            if (isDiscordBlock(inner)) {
                bodyOut.append(rawBody, pos, open);
                String extracted = inner.substring(DISCORD_TAG.length()).trim();
                if (summary == null && !extracted.isEmpty()) {
                    summary = extracted;
                }
            } else {
                bodyOut.append(rawBody, pos, close + COMMENT_CLOSE.length());
            }
            pos = close + COMMENT_CLOSE.length();
        }
        String body = EXTRA_BLANK_LINES.matcher(bodyOut.toString().trim()).replaceAll("\n\n");
        return new ChangelogEntry(date.toString(), title, body, summary);
    }

    private static boolean isDiscordBlock(String strippedInner) {
        if (!strippedInner.regionMatches(true, 0, DISCORD_TAG, 0, DISCORD_TAG.length())) {
            return false;
        }
        return strippedInner.length() == DISCORD_TAG.length()
                || !Character.isLetterOrDigit(strippedInner.charAt(DISCORD_TAG.length()));
    }
}
