package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The file name in a {@code Content-Disposition}, read strictly by RFC 6266: {@code filename*}
 * before {@code filename}. A header that breaks a rule anywhere holds no name.
 */
final class ContentDisposition {

    private static final String TOKEN = "!#$%&'*+-.^_`|~";

    private static final String EXTENDED = "!#$&+-.^_`|~";

    private final String header;

    private int at;

    private ContentDisposition(String header) {
        this.header = header;
    }

    /**
     * The name a header gives.
     *
     * @param header The header's value, or {@code null} when there is none.
     * @return The name as it was meant, not yet harmless, or {@code null}.
     */
    static @Nullable String name(@Nullable String header) {
        if (header == null) {
            return null;
        }
        final @Nullable Map<String, String> parameters = new ContentDisposition(header).read();
        if (parameters == null) {
            return null;
        }
        final @Nullable String extended = parameters.get("filename*");
        return extended == null ? parameters.get("filename") : decoded(extended);
    }

    /** The parameters by their lower-case names, or {@code null} when a rule is broken. */
    private @Nullable Map<String, String> read() {
        final Map<String, String> parameters = new LinkedHashMap<>();
        space();
        if (token().isEmpty()) {
            return null;
        }
        space();
        while (at < header.length()) {
            if (header.charAt(at++) != ';') {
                return null;
            }
            space();
            final String name = token().toLowerCase(Locale.ROOT);
            space();
            if (name.isEmpty() || at >= header.length() || header.charAt(at++) != '=') {
                return null;
            }
            space();
            final @Nullable String value =
                    at < header.length() && header.charAt(at) == '"' ? quoted() : token();
            if (value == null
                    || (value.isEmpty() && header.charAt(at - 1) != '"')
                    || parameters.put(name, value) != null) {
                return null;
            }
            space();
        }
        return parameters;
    }

    private void space() {
        while (at < header.length() && (header.charAt(at) == ' ' || header.charAt(at) == '\t')) {
            at++;
        }
    }

    private String token() {
        final int from = at;
        while (at < header.length() && in(header.charAt(at), TOKEN)) {
            at++;
        }
        return header.substring(from, at);
    }

    private @Nullable String quoted() {
        final StringBuilder value = new StringBuilder();
        for (at++; at < header.length(); at++) {
            char ch = header.charAt(at);
            if (ch == '"') {
                at++;
                return value.toString();
            }
            if (ch == '\\') {
                if (++at >= header.length()) {
                    return null;
                }
                ch = header.charAt(at);
            }
            value.append(ch);
        }
        return null;
    }

    /** RFC 8187's {@code UTF-8'language'percent-encoded}. */
    private static @Nullable String decoded(String value) {
        final int language = value.indexOf('\'');
        final int text = value.indexOf('\'', language + 1);
        if (language < 0 || text < 0 || !value.substring(0, language).equalsIgnoreCase("UTF-8")) {
            return null;
        }
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = text + 1; i < value.length(); i++) {
            final char ch = value.charAt(i);
            if (ch == '%') {
                final int high = i + 2 < value.length() ? digit(value.charAt(i + 1)) : -1;
                final int low = i + 2 < value.length() ? digit(value.charAt(i + 2)) : -1;
                if (high < 0 || low < 0) {
                    return null;
                }
                bytes.write(high << 4 | low);
                i += 2;
            } else if (in(ch, EXTENDED)) {
                bytes.write(ch);
            } else {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    private static int digit(char ch) {
        return ch < 0x80 ? Character.digit(ch, 16) : -1;
    }

    private static boolean in(char ch, String marks) {
        return (ch >= 'a' && ch <= 'z')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= '0' && ch <= '9')
                || marks.indexOf(ch) >= 0;
    }
}
