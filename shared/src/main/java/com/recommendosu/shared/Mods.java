package com.recommendosu.shared;

import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared osu! mod constants, canonicalizer, and tournament NM slot definitions.
 * Compiled into both {@code backend} and {@code bot} so the two services can never drift.
 */
public final class Mods {
    private Mods() {}

    /** Earliest beatmap year supported by the catalog and filter UI. */
    public static final int MIN_BEATMAP_YEAR = 2007;
    /** Earliest ISO-8601 beatmap date supported by the catalog and filter UI. */
    public static final String MIN_BEATMAP_DATE = MIN_BEATMAP_YEAR + "-01-01";
    private static final int MIN_MAX_BEATMAP_YEAR = 2026;

    /** All beatmap leaderboard statuses indexed in {@code recommender.db}, in display order. */
    public static final List<String> BEATMAP_STATUSES = List.of(
            "ranked", "loved", "qualified", "pending", "wip", "graveyard"
    );

    /** Beatmap statuses included by default (preserving Ranked + Loved as the default pool). */
    public static final List<String> DEFAULT_BEATMAP_STATUSES = List.of("ranked", "loved");

    /** Set form of {@link #BEATMAP_STATUSES} for O(1) validation. */
    public static final Set<String> VALID_BEATMAP_STATUSES = Set.copyOf(BEATMAP_STATUSES);

    /** Upper bound for beatmap year filters (current UTC year, floored at 2026). */
    public static int maxBeatmapYear() {
        return Math.max(MIN_MAX_BEATMAP_YEAR, Year.now(ZoneOffset.UTC).getValue());
    }

    public static String maxBeatmapDate() {
        return maxBeatmapYear() + "-12-31";
    }

    public static int toYmd(LocalDate date) {
        return date.getYear() * 10_000 + date.getMonthValue() * 100 + date.getDayOfMonth();
    }

    public static int yearStartYmd(int year) {
        return year * 10_000 + 101;
    }

    public static int yearEndYmd(int year) {
        return year * 10_000 + 1231;
    }

    /** Parses a strict ISO-8601 {@code YYYY-MM-DD} beatmap date into packed {@code YYYYMMDD}. */
    public static int parseBeatmapDateYmd(String isoDate, String fieldName) {
        LocalDate parsed;
        try {
            parsed = LocalDate.parse(isoDate);
        } catch (DateTimeParseException _) {
            throw new IllegalArgumentException(fieldName + " must be a valid YYYY-MM-DD date");
        }
        int maxYear = maxBeatmapYear();
        if (parsed.getYear() < MIN_BEATMAP_YEAR || parsed.getYear() > maxYear) {
            throw new IllegalArgumentException(
                    fieldName + " must be between " + MIN_BEATMAP_DATE + " and " + maxBeatmapDate());
        }
        return toYmd(parsed);
    }

    /** Individual mods selectable on the website and in Discord {@code /rec}. */
    public static final List<String> INDIVIDUAL_MODS = List.of("NM", "HD", "HR", "DT", "EZ", "HT", "FL");

    /** Mods excluded by default on the website and in Discord {@code /rec}. */
    public static final List<String> DEFAULT_EXCLUDED_MODS = List.of("EZ", "HT", "FL");

    /** Every non-NM mod combination precomputed in {@code beatmap_variants}. */
    public static final Set<Set<String>> MOD_COMBINATIONS = Set.of(
            Set.of("HD"), Set.of("HR"), Set.of("DT"), Set.of("EZ"), Set.of("HT"), Set.of("FL"),
            Set.of("HD", "HR"), Set.of("HD", "DT"), Set.of("HD", "HR", "DT"), Set.of("HR", "DT"),
            Set.of("EZ", "DT"), Set.of("EZ", "HD"), Set.of("EZ", "HT"), Set.of("HD", "HT"), Set.of("HR", "HT"),
            Set.of("HD", "HR", "FL"), Set.of("HD", "FL"), Set.of("HR", "FL"), Set.of("DT", "FL")
    );

    /** Canonical ordering of all osu! mods recognized by the parser. */
    public static final List<String> MOD_ORDER = List.of(
            // Original order
            "EZ", "NF", "HT", "HD", "HR", "DT", "NC", "FL",
            // Difficulty reduction
            "DC", "SR", "NR",
            // Difficulty increase
            "SD", "PF", "FI", "TC", "CO", "BL", "ST", "AC",
            // Automation
            "AT", "CN", "RX", "AP", "SO",
            // Conversion
            "TP", "DA", "CL", "RD", "DS", "MR", "AL", "SW", "SG", "IN", "CS", "HO",
            "1K", "2K", "3K", "4K", "5K", "6K", "7K", "8K", "9K", "10K",
            // Fun
            "TR", "WG", "SI", "GR", "DF", "WU", "WD", "BR", "AD", "FF", "MU", "NS",
            "MG", "RP", "AS", "FR", "BU", "MF", "SY", "DP", "BM",
            // System
            "TD", "SV2"
    );

    /** Longest mod names first so 3-char acronyms ("10K", "SV2") match before shorter prefixes. */
    public static final List<String> KNOWN_MODS;
    private static final Map<String, Integer> MOD_INDEX = new HashMap<>();

    static {
        List<String> sorted = new ArrayList<>(MOD_ORDER);
        sorted.sort(Comparator.comparingInt(String::length).reversed());
        KNOWN_MODS = List.copyOf(sorted);
        for (int i = 0; i < MOD_ORDER.size(); i++) {
            MOD_INDEX.put(MOD_ORDER.get(i), i);
        }
    }

    /** Classifier NM1-NM5 category labels in fixed column order. */
    public static final List<String> NM_LABELS = List.of("NM1", "NM2", "NM3", "NM4", "NM5");

    /** Human-readable tournament skill name per NM slot. */
    public static final Map<String, String> NM_SKILLS = Map.of(
            "NM1", "Aim",
            "NM2", "Streams",
            "NM3", "Alt",
            "NM4", "Tech",
            "NM5", "Speed"
    );

    /** Splits a mod string (e.g. {@code "HDDT"}, {@code "HD,DT"}) into recognized uppercase mod acronyms. */
    public static List<String> parseModString(String modString) {
        if (modString == null) {
            return List.of();
        }
        String cleaned = modString
                .replace(",", "")
                .replace(" ", "")
                .replace("+", "")
                .trim()
                .toUpperCase(Locale.ROOT);
        if (cleaned.isEmpty() || cleaned.equals("NM")) {
            return List.of();
        }

        List<String> parsed = new ArrayList<>();
        int pos = 0;
        while (pos < cleaned.length()) {
            String matched = null;
            for (String mod : KNOWN_MODS) {
                if (cleaned.startsWith(mod, pos)) {
                    matched = mod;
                    break;
                }
            }
            if (matched == null) {
                throw new IllegalArgumentException("Unknown mod string: '" + modString + "', remaining='" + cleaned.substring(pos) + "'");
            }
            parsed.add(matched);
            pos += matched.length();
        }
        return parsed;
    }

    /** Canonicalizes a mod string into {@link #MOD_ORDER} ({@code "NC"} -> {@code "DT"}, empty -> {@code "NM"}). */
    public static String canonicalizeMods(String mods) {
        return canonicalizeParsed(parseModString(mods));
    }

    /** Canonicalizes a collection of mod strings into {@link #MOD_ORDER}. */
    public static String canonicalizeMods(Collection<String> mods) {
        if (mods == null || mods.isEmpty()) {
            return "NM";
        }
        List<String> parsed = new ArrayList<>();
        for (String mod : mods) {
            parsed.addAll(parseModString(mod));
        }
        return canonicalizeParsed(parsed);
    }

    private static String canonicalizeParsed(List<String> parsed) {
        if (parsed.isEmpty()) {
            return "NM";
        }
        Set<String> unique = new LinkedHashSet<>(parsed);
        // Nightcore has identical gameplay/difficulty stats to DoubleTime, so catalog variants store only DT.
        if (unique.remove("NC")) {
            unique.add("DT");
        }
        List<String> ordered = new ArrayList<>(unique);
        ordered.sort(Comparator.comparingInt(m -> MOD_INDEX.getOrDefault(m, Integer.MAX_VALUE)));
        StringBuilder sb = new StringBuilder();
        for (String m : ordered) {
            sb.append(m);
        }
        return sb.toString();
    }
}
