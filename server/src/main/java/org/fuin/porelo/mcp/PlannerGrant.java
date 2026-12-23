package org.fuin.porelo.mcp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Asks the task's daemon socket which of the planner's operations the task's grant allows. The
 * daemon alone reads the grant and compares it; here its answer is only held to what was asked.
 */
final class PlannerGrant {

    /** The daemon's call that says what of a service a task may call now. */
    static final String NAME = "ToolsGranted";

    /** What each operation of the planner is to a grant. */
    private static final String KIND = "tool";

    /** One question to the daemon, answered within a limit. */
    @FunctionalInterface
    interface Question {
        Map<String, Object> ask(String method, Map<String, Object> parameters);
    }

    private final Question daemon;

    /**
     * Asks through the given socket.
     *
     * @param daemon The task's own daemon socket.
     */
    PlannerGrant(Question daemon) {
        this.daemon = daemon;
    }

    /**
     * Which of the operations the task may call now.
     *
     * @param operations The planner's operations a task could be offered.
     * @return The names of those granted, none when nothing is.
     * @throws Planner.Unavailable As {@code NOT_GRANTED}, when the daemon does not say.
     */
    Set<String> of(List<OpenApiTools.Operation> operations) {
        final List<Map<String, Object>> asked = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        for (final OpenApiTools.Operation operation : operations) {
            final Map<String, Object> each = new LinkedHashMap<>();
            each.put("name", operation.id());
            each.put("kind", KIND);
            each.put("access", operation.access());
            asked.add(each);
            names.add(operation.id());
        }
        final Map<String, Object> reply;
        try {
            reply = daemon.ask(NAME, Map.of("service", TaskSigner.SERVICE, "operations", asked));
        } catch (CallFailed ex) {
            throw new Planner.Unavailable(
                    Planner.Reason.NOT_GRANTED,
                    // A broken call's message names the daemon's socket, which no agent is told.
                    ex.refusal() == null
                            ? "the daemon did not say what is granted"
                            : "the daemon did not say what is granted: " + ex.getMessage(),
                    ex);
        }
        if (!(reply.get("granted") instanceof List<?> answered)) {
            throw unreadable();
        }
        final Set<String> granted = new HashSet<>();
        for (final Object each : answered) {
            if (!(each instanceof Map<?, ?> operation)
                    || !(operation.get("kind") instanceof String kind)) {
                throw unreadable();
            }
            if (kind.equals(KIND)
                    && operation.get("name") instanceof String name
                    && names.contains(name)) {
                granted.add(name);
            }
        }
        return Set.copyOf(granted);
    }

    private static Planner.Unavailable unreadable() {
        return new Planner.Unavailable(
                Planner.Reason.NOT_GRANTED, NAME + " answered no list of operations", null);
    }
}
