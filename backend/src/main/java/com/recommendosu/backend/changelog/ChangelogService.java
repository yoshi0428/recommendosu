package com.recommendosu.backend.changelog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.recommendosu.backend.config.RecommendOsuProperties;
import com.recommendosu.shared.JsonSupport;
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

/**
 * Reads {@code catalog/changelog.json} dynamically on each request and returns entries
 * sorted newest-first by ISO date.
 */
@Service
public class ChangelogService {
    private final Path changelogPath;

    @Autowired
    public ChangelogService(RecommendOsuProperties props) {
        this(props.changelogFile());
    }

    public ChangelogService(Path changelogPath) {
        this.changelogPath = changelogPath;
    }

    public List<ChangelogEntry> readChangelog() throws IOException {
        if (!Files.isRegularFile(changelogPath)) {
            return List.of();
        }
        List<ChangelogEntry> entries = JsonSupport.MAPPER.readValue(
                Files.readString(changelogPath),
                new TypeReference<>() {}
        );
        record DatedEntry(LocalDate date, ChangelogEntry entry) {}

        List<DatedEntry> validated = new ArrayList<>(entries.size());
        for (ChangelogEntry entry : entries) {
            validated.add(new DatedEntry(validateEntry(entry), entry));
        }
        validated.sort(Comparator.comparing(DatedEntry::date).reversed());
        return validated.stream().map(DatedEntry::entry).toList();
    }

    private static LocalDate validateEntry(ChangelogEntry entry) {
        if (entry == null || entry.date() == null || entry.title() == null || entry.changes() == null) {
            throw new IllegalArgumentException("Invalid changelog entry: date, title, and changes are required.");
        }
        LocalDate parsedDate = LocalDate.parse(entry.date());
        for (String item : entry.changes()) {
            if (item == null) {
                throw new IllegalArgumentException("Invalid changelog entry: change item cannot be null.");
            }
        }
        return parsedDate;
    }
}
