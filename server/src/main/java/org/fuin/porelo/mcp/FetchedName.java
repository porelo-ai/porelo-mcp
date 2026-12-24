package org.fuin.porelo.mcp;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The name a fetched file is written under: letters, digits, {@code .}, {@code _} and {@code -},
 * one part of a path, never hidden and never long, whatever name the planner gives.
 */
final class FetchedName {

    // No space is kept: porelod types the name into a task's terminal, where words would read as a
    // sentence of Porelo's.
    static final int MOST_CHARACTERS = 100;

    /**
     * One less than a file system takes, for the character {@link WorkingFolder} puts before it.
     */
    static final int MOST_BYTES = 254;

    /** Hangul fillers: letters by their class, yet drawn as nothing. */
    private static final Set<Integer> UNSEEN = Set.of(0x115F, 0x1160, 0x3164, 0xFFA0);

    private static final String NONE = "attachment";

    /** The longest extension kept when a name is cut, its dot included. */
    private static final int MOST_EXTENSION = 12;

    /** Extensions of a file without a usable name, for the types a tracker commonly holds. */
    private static final Map<String, String> EXTENSIONS =
            Map.ofEntries(
                    Map.entry("image/png", ".png"),
                    Map.entry("image/jpeg", ".jpg"),
                    Map.entry("image/gif", ".gif"),
                    Map.entry("image/webp", ".webp"),
                    Map.entry("image/svg+xml", ".svg"),
                    Map.entry("video/mp4", ".mp4"),
                    Map.entry("video/quicktime", ".mov"),
                    Map.entry("video/webm", ".webm"),
                    Map.entry("application/pdf", ".pdf"),
                    Map.entry("application/zip", ".zip"),
                    Map.entry("application/json", ".json"),
                    Map.entry("text/plain", ".txt"),
                    Map.entry("text/csv", ".csv"));

    private FetchedName() {}

    /**
     * Makes a name harmless.
     *
     * @param given The name as the planner gives it, or {@code null} for none.
     * @param contentType The file's {@code Content-Type}, by which a file without a name gets its
     *     extension.
     * @return The name.
     */
    static String of(@Nullable String given, String contentType) {
        final StringBuilder kept = new StringBuilder();
        Normalizer.normalize(given == null ? "" : given.strip(), Normalizer.Form.NFC)
                .codePoints()
                .map(
                        each ->
                                (Character.isLetterOrDigit(each) && !UNSEEN.contains(each))
                                                || "._-".indexOf(each) >= 0
                                        ? each
                                        : '_')
                .forEach(kept::appendCodePoint);
        final String name = kept.toString();
        if (name.isEmpty() || name.startsWith(".")) {
            return NONE + EXTENSIONS.getOrDefault(type(contentType), "");
        }
        if (name.startsWith("-")) {
            // A command would take it for an option.
            return of("_" + name.substring(1), contentType);
        }
        if (fits(name)) {
            return name;
        }
        final int dot = name.lastIndexOf('.');
        final String extension =
                dot > 0 && name.length() - dot <= MOST_EXTENSION ? name.substring(dot) : "";
        String stem = name.substring(0, name.length() - extension.length());
        while (!fits(stem + extension)) {
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
        }
        return stem + extension;
    }

    /** A {@code Content-Type} without its parameters, in lower case. */
    static String type(String contentType) {
        final int end = contentType.indexOf(';');
        return (end < 0 ? contentType : contentType.substring(0, end))
                .strip()
                .toLowerCase(Locale.ROOT);
    }

    private static boolean fits(String name) {
        return name.codePointCount(0, name.length()) <= MOST_CHARACTERS
                && name.getBytes(StandardCharsets.UTF_8).length <= MOST_BYTES;
    }
}
