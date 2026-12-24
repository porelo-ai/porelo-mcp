package org.fuin.porelo.mcp;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * A fetched picture an agent is shown, standing in a reply under {@value #KEY} until the session
 * makes it an image of its own.
 *
 * @param contentType Its type, one of {@link #TYPES}.
 * @param bytes Its content.
 */
record Image(String contentType, byte[] bytes) {

    /** Where a reply holds it; an answer of the planner's never holds a value of this type. */
    static final String KEY = "image";

    /** The types an agent is shown. */
    static final Set<String> TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");

    /**
     * Whether a file begins as its type says. A model's API refuses a picture that does not, and
     * with it every later turn of the conversation it stays in.
     */
    static boolean begins(String contentType, byte[] bytes) {
        final String start =
                new String(bytes, 0, Math.min(bytes.length, 12), StandardCharsets.ISO_8859_1);
        return switch (contentType) {
            case "image/png" -> start.startsWith("\u0089PNG\r\n\u001a\n");
            case "image/jpeg" -> start.startsWith("\u00ff\u00d8\u00ff");
            case "image/gif" -> start.startsWith("GIF87a") || start.startsWith("GIF89a");
            case "image/webp" -> start.startsWith("RIFF") && start.startsWith("WEBP", 8);
            default -> false;
        };
    }

    /** The most bytes of one that is shown. */
    static final int MOST = 5_000_000;
}
