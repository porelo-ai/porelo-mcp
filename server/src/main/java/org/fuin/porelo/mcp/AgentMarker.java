package org.fuin.porelo.mcp;

import org.jspecify.annotations.Nullable;

/**
 * Whether an operation of the daemon's contract is meant for agents, as its {@code x-mcp} says:
 * {@code true}, or {@code "false <reason>"} with a reason of 1 to 200 characters.
 *
 * @param kind What it says.
 * @param why For a refused or missing marker, what is wrong; for {@code false}, its reason.
 */
record AgentMarker(AgentMarker.Kind kind, String why) {

    /** The longest reason a {@code false} marker carries. */
    static final int MOST_REASON = 200;

    private static final String FALSE = "false ";

    /** What a marker says of agents. */
    enum Kind {
        /** Meant for agents: a tool. */
        MEANT,
        /** Not meant for agents, with its reason: no tool. */
        NOT_MEANT,
        /** No marker: no tool, and named. */
        MISSING,
        /** A marker not of the agreed form: no tool, and named. */
        MALFORMED
    }

    /**
     * Reads an operation's {@code x-mcp}.
     *
     * @param value The extension's value, or {@code null} when the operation has none.
     * @return What it says.
     */
    static AgentMarker of(@Nullable Object value) {
        if (value == null) {
            return new AgentMarker(Kind.MISSING, "it carries no marker");
        }
        if (Boolean.TRUE.equals(value)) {
            return new AgentMarker(Kind.MEANT, "");
        }
        if (value instanceof String text && text.startsWith(FALSE)) {
            final String reason = text.substring(FALSE.length());
            if (!reason.isBlank()
                    && reason.equals(reason.strip())
                    && reason.length() <= MOST_REASON) {
                return new AgentMarker(Kind.NOT_MEANT, reason);
            }
            return new AgentMarker(
                    Kind.MALFORMED, "false carries no reason of 1 to 200 characters");
        }
        return new AgentMarker(Kind.MALFORMED, "its x-mcp is no marker");
    }
}
