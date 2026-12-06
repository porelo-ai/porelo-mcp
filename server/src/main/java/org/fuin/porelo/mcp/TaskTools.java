package org.fuin.porelo.mcp;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.wire.Json;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.jspecify.annotations.Nullable;

/**
 * A task's tools on its own socket: the daemon's, and the person's planner's operations that take a
 * project, each signed by the task's key through the daemon. The planner's description is read at
 * the first look at the tools and again while it could not be read, so a planner started after the
 * task is offered; until then its tools are absent and the daemon's keep working. A planner found
 * gone by a call is read anew at the next look, so its tools are absent again while it does not
 * run. One read runs at a time, outside any lock: a look that comes while it runs is told so at
 * once and never waits on a listener that does not answer. While the planner's tools are absent,
 * one tool of porelo-mcp's own, {@link #STATUS}, says why.
 */
final class TaskTools implements Toolbox {

    /** The one tool not generated from a contract: why the planner's tools are not offered. */
    static final String STATUS = "plannerStatus";

    /** porelod's own words for each of its errors, by the error's full name. */
    private final Map<String, String> errors;

    /** The most characters of a refusal's parameters the status tool's description quotes. */
    static final int MOST_PARAMETERS = 500;

    private final Map<String, Tool> daemonTools = new LinkedHashMap<>();

    private final Daemon daemon;

    private final Planner planner;

    private final TaskSigner signer;

    private final PrintStream err;

    private volatile @Nullable Loaded loaded;

    private final java.util.concurrent.atomic.AtomicBoolean reading =
            new java.util.concurrent.atomic.AtomicBoolean();

    private @Nullable String lastFailure;

    /**
     * The tools of a task.
     *
     * @param daemonTools The daemon's tools, by their order.
     * @param daemon The task's daemon socket.
     * @param planner The planner, its requests signed by {@code signer}.
     * @param signer The task's signer, which learns the task's project.
     * @param err Where a planner that cannot be offered is named.
     * @param errors porelod's own words for each of its errors, by the error's full name.
     */
    TaskTools(
            List<Tool> daemonTools,
            Daemon daemon,
            Planner planner,
            TaskSigner signer,
            PrintStream err,
            Map<String, String> errors) {
        for (final Tool tool : daemonTools) {
            if (tool.name().equals(STATUS)) {
                throw new IllegalArgumentException(
                        "A daemon method is named '" + STATUS + "', porelo-mcp's own tool");
            }
            if (this.daemonTools.put(tool.name(), tool) != null) {
                throw new IllegalArgumentException("Two tools are named '" + tool.name() + "'");
            }
        }
        this.daemon = daemon;
        this.planner = new Forgetting(planner);
        this.signer = signer;
        this.err = err;
        this.errors = Map.copyOf(errors);
    }

    /**
     * porelod's own words for each error its interface declares, by the error's full name.
     *
     * @param description The interface as the daemon describes it.
     * @return The comment above each error, by {@code <interface>.<error>}.
     */
    static Map<String, String> errors(String description) {
        final VarlinkInterface described = VarlinkIdl.parse(description);
        final Map<String, String> words = new LinkedHashMap<>();
        for (final VarlinkInterface.ErrorType error : described.errors()) {
            words.put(described.name() + "." + error.name(), error.description());
        }
        return words;
    }

    @Override
    public List<Tool> tools() {
        final List<Tool> tools = new ArrayList<>(daemonTools.values());
        try {
            tools.addAll(load().tools().values());
        } catch (Planner.Unavailable | IllegalArgumentException ex) {
            // Named by load on standard error; the agent learns it from the status tool.
            tools.add(statusTool(why(ex)));
        }
        return List.copyOf(tools);
    }

    @Override
    public @Nullable Tool tool(String name) {
        final Tool own = daemonTools.get(name);
        if (own != null) {
            return own;
        }
        if (name.equals(STATUS)) {
            return statusTool(Map.of());
        }
        final Loaded planned;
        try {
            planned = load();
        } catch (Planner.Unavailable ex) {
            throw new VarlinkException(ex.reason() + ": " + ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new VarlinkException(
                    "the planner's description is refused: " + ex.getMessage(), ex);
        }
        return planned.tools().get(name);
    }

    @Override
    public Daemon daemon(Tool tool) {
        if (daemonTools.get(tool.name()) == tool) {
            return daemon;
        }
        if (tool.name().equals(STATUS)) {
            // Read again at each call, so a planner started meanwhile is offered at once.
            return (method, parameters) -> {
                try {
                    load();
                    return Map.of("offered", true);
                } catch (Planner.Unavailable | IllegalArgumentException ex) {
                    return why(ex);
                }
            };
        }
        final Loaded known = loaded;
        if (known != null && known.tools().get(tool.name()) == tool) {
            return known.daemon();
        }
        // A planner tool of a reading that was dropped since: its call is read anew.
        return (method, parameters) -> {
            final Tool again = tool(tool.name());
            if (again == null) {
                throw new VarlinkException("the planner no longer offers " + tool.name());
            }
            return daemon(again).call(method, parameters);
        };
    }

    @Override
    public boolean runResults(Tool tool) {
        return daemonTools.get(tool.name()) == tool;
    }

    @Override
    public boolean changes() {
        return true;
    }

    /** The planner's tools, read once they can be, by one look at a time. */
    private Loaded load() {
        final Loaded known = loaded;
        if (known != null) {
            return known;
        }
        if (!reading.compareAndSet(false, true)) {
            throw new Planner.Unavailable(
                    Planner.Reason.READING, "the planner's description is still being read", null);
        }
        try {
            final OpenApiTools.Description description =
                    OpenApiTools.of(planner.openApi()).fixing(PlannerDaemon.PROJECT);
            final Map<String, Tool> tools = new LinkedHashMap<>();
            for (final Tool tool : description.tools()) {
                if (tool.name().equals(STATUS)) {
                    throw new IllegalArgumentException(
                            "its operation " + STATUS + " is named as porelo-mcp's own tool");
                }
                if (daemonTools.containsKey(tool.name())) {
                    throw new IllegalArgumentException(
                            "its operation " + tool.name() + " is named as a daemon method");
                }
                tools.put(tool.name(), tool);
            }
            if (signer.project() == null) {
                throw new Planner.Unavailable(
                        Planner.Reason.NOT_SIGNED,
                        "the description was read without the task's principal",
                        null);
            }
            final Loaded read =
                    new Loaded(
                            java.util.Collections.unmodifiableMap(tools),
                            new PlannerDaemon(planner, description, signer::project));
            loaded = read;
            synchronized (this) {
                lastFailure = null;
            }
            return read;
        } catch (Planner.Unavailable ex) {
            failed(ex.reason() + ": " + ex.getMessage());
            throw ex;
        } catch (IllegalArgumentException ex) {
            failed("the planner's description is refused: " + ex.getMessage());
            throw ex;
        } finally {
            reading.set(false);
        }
    }

    /** Names a failure once, not at every look while it lasts. */
    private synchronized void failed(String why) {
        if (!why.equals(lastFailure)) {
            err.println("porelo-mcp: no planner tools offered: " + why);
            err.flush();
            lastFailure = why;
        }
    }

    /**
     * Why the planner's tools are not offered, as the status tool answers it: the reason, fixed
     * words for it, and for a refusal of porelod's its name, its parameters as they came and
     * porelod's own words for it. Never the message underneath, which may name a path of the
     * person's.
     */
    private Map<String, Object> why(RuntimeException ex) {
        final Map<String, Object> status = new LinkedHashMap<>();
        status.put("offered", false);
        if (ex instanceof Planner.Unavailable unavailable) {
            status.put("reason", unavailable.reason().name());
            status.put("words", words(unavailable.reason()));
            if (unavailable.getCause() instanceof VarlinkException refused
                    && refused.getErrorName() instanceof String refusal) {
                status.put("refusal", refusal);
                final @Nullable Map<String, Object> parameters = refused.getParameters();
                status.put("parameters", parameters == null ? Map.of() : parameters);
                final @Nullable String described = errors.get(refusal);
                if (described != null && !described.isEmpty()) {
                    status.put("description", described);
                }
            }
        } else {
            status.put("reason", "DESCRIPTION_REFUSED");
            status.put("words", "the planner's description cannot be offered as tools");
        }
        return status;
    }

    /** The status tool, its description saying why when that is known. */
    private static Tool statusTool(Map<String, Object> why) {
        final StringBuilder said =
                new StringBuilder(
                        "Why the person's planner's tools are not offered to this task. Call it to"
                                + " read again: once the planner can be reached, its tools are"
                                + " offered and this tool is gone.");
        if (!why.isEmpty()) {
            said.append("\n\nNow: ")
                    .append(why.get("reason"))
                    .append(", ")
                    .append(why.get("words"));
            if (why.get("refusal") instanceof String refusal) {
                said.append(".\nporelod refused with ")
                        .append(refusal)
                        .append(' ')
                        .append(atMost(Json.write(why.get("parameters"))));
                if (why.get("description") instanceof String described) {
                    said.append(": ").append(described);
                }
            }
            said.append('.');
        }
        return new Tool(
                STATUS,
                STATUS,
                said.toString(),
                Map.of("type", "object", "properties", Map.of()),
                Map.of("type", "object"));
    }

    /** A refusal's parameters as the description quotes them, cut so a list stays readable. */
    private static String atMost(String parameters) {
        return parameters.length() <= MOST_PARAMETERS
                ? parameters
                : parameters.substring(0, MOST_PARAMETERS) + "...";
    }

    /** Fixed words for each reason: the reason's own, never a path or an address. */
    private static String words(Planner.Reason reason) {
        return switch (reason) {
            case NOT_RUNNING -> "no planner runs for this account on this machine";
            case ADDRESS_REFUSED ->
                    "the planner's address file could have been placed by another account, so it"
                            + " is not used";
            case PROOF_REFUSED ->
                    "the listener on the planner's port did not prove it is the planner";
            case NOT_ACCEPTED -> "the planner refused the task's signed requests";
            case ANSWER_FORGED ->
                    "an answer on the planner's port carried no valid proof of the planner";
            case UNREACHABLE -> "the planner could not be reached";
            case READING -> "the planner's description is being read right now; ask again";
            case NO_ANSWER -> "the planner did not answer in time";
            case NO_DESCRIPTION -> "the planner did not answer its description";
            case NOT_SIGNED -> "porelod did not sign the task's request for the planner";
            case BUSY -> "the planner is busy; its tools come back when it can take the call";
        };
    }

    private record Loaded(Map<String, Tool> tools, PlannerDaemon daemon) {}

    /** The planner, its reading dropped when a call finds it no longer running. */
    private final class Forgetting implements Planner {

        private final Planner planner;

        Forgetting(Planner planner) {
            this.planner = planner;
        }

        @Override
        public String openApi() {
            return planner.openApi();
        }

        @Override
        public Answer call(Request request) {
            try {
                return planner.call(request);
            } catch (Unavailable ex) {
                if (ex.reason() == Reason.NOT_RUNNING) {
                    loaded = null;
                }
                throw ex;
            }
        }
    }
}
