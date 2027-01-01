package org.fuin.porelo.mcp;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.base.Json;
import org.jspecify.annotations.Nullable;

/**
 * A task's tools on its own socket: the daemon's, and this machine's planner's operations that take
 * a project, each signed by the task's key through the daemon. The planner's description is read at
 * the first look at the tools and again while it could not be read, so a planner started after the
 * task is offered; until then its tools are absent and the daemon's keep working. A planner found
 * gone by a call is read anew at the next look, so its tools are absent again while it does not
 * run. Of its operations only those the task's grant allows are offered, asked of the daemon at
 * each look at the list; the planner's own check of each call is the one that counts. One read runs
 * at a time, outside any lock: a look that comes while it runs is told so at once and never waits
 * on a listener that does not answer. While the planner's tools are absent, one tool of
 * porelo-mcp's own, {@link #STATUS}, says why.
 */
final class TaskTools implements Toolbox {

    /** The one tool not generated from a contract: why the planner's tools are not offered. */
    static final String STATUS = "plannerStatus";

    /** The refusal of a call the grant does not allow, as the planner itself names it. */
    private static final String NOT_GRANTED = "OperationNotGranted";

    /** The refusal of an operation marked as not for a task, as the planner itself names it. */
    static final String NOT_FOR_AGENTS = "NotForAgents";

    /** porelod's own words for each of its errors, by the error's name. */
    private final Map<String, String> errors;

    /** The most characters of a refusal's parameters the status tool's description quotes. */
    static final int MOST_PARAMETERS = 500;

    private final Map<String, Tool> daemonTools = new LinkedHashMap<>();

    private final Daemon daemon;

    private final Planner planner;

    private final TaskSigner signer;

    private final PlannerGrant grant;

    private final Transfers transfers;

    private final Lines err;

    private volatile @Nullable Loaded loaded;

    private final java.util.concurrent.atomic.AtomicBoolean reading =
            new java.util.concurrent.atomic.AtomicBoolean();

    private @Nullable String lastFailure;

    private volatile @Nullable Granted granted;

    /** The turn of the last question for the grant, and of the last one whose answer was kept. */
    private long asked;

    private long kept;

    /**
     * The tools of a task.
     *
     * @param daemonTools The daemon's tools, by their order.
     * @param daemon The task's daemon socket.
     * @param planner The planner, its requests signed by {@code signer}.
     * @param signer The task's signer, which learns the task's project.
     * @param grant What of the planner the task may call.
     * @param transfers Carries the files a task fetches.
     * @param err Where a planner that cannot be offered is named.
     * @param errors porelod's own words for each of its errors, by the error's name.
     */
    TaskTools(
            List<Tool> daemonTools,
            Daemon daemon,
            Planner planner,
            TaskSigner signer,
            PlannerGrant grant,
            Transfers transfers,
            Lines err,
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
        this.grant = grant;
        this.transfers = transfers;
        this.err = err;
        this.errors = Map.copyOf(errors);
    }

    @Override
    public List<Tool> tools() {
        final List<Tool> tools = new ArrayList<>(daemonTools.values());
        try {
            tools.addAll(offered(new Cancellation()));
        } catch (Planner.Unavailable | IllegalArgumentException ex) {
            // Named on standard error already; the agent learns it from the status tool.
            tools.add(statusTool(why(ex)));
        }
        return List.copyOf(tools);
    }

    @Override
    public boolean reads(String name) {
        // Not asked of what is loaded: another call can drop that before the tool is found.
        return !daemonTools.containsKey(name) && !name.equals(STATUS);
    }

    @Override
    public @Nullable Tool tool(String name, Cancellation cancellation) {
        final Tool own = daemonTools.get(name);
        if (own != null) {
            return own;
        }
        if (name.equals(STATUS)) {
            return statusTool(Map.of());
        }
        final Loaded planned;
        try {
            planned = load(cancellation);
        } catch (Planner.Unavailable ex) {
            throw new CallFailed(ex.reason() + ": " + ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new CallFailed("the planner's description is refused: " + ex.getMessage(), ex);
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
            return new Cancellable() {
                @Override
                public Map<String, Object> call(
                        String method, Map<String, Object> parameters, Cancellation cancellation) {
                    try {
                        offered(cancellation);
                        return Map.of("offered", true);
                    } catch (Planner.Unavailable | IllegalArgumentException ex) {
                        return why(ex);
                    }
                }
            };
        }
        final Loaded known = loaded;
        if (known != null && known.tools().get(tool.name()) == tool) {
            return new Granting(known);
        }
        // A planner tool of a reading that was dropped since: its call is read anew.
        return new Cancellable() {
            @Override
            public Map<String, Object> call(
                    String method, Map<String, Object> parameters, Cancellation cancellation) {
                final Tool again = tool(tool.name(), cancellation);
                if (again == null) {
                    throw new CallFailed("the planner no longer offers " + tool.name());
                }
                return daemon(again).call(method, parameters, cancellation);
            }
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

    @Override
    public Set<String> refusals() {
        final Set<String> names = new HashSet<>(errors.keySet());
        final Loaded known = loaded;
        if (known != null) {
            names.addAll(known.refusals());
        }
        return names;
    }

    /** The planner's tools the grant allows now, asked anew. */
    private List<Tool> offered(Cancellation cancellation) {
        final Loaded read = load(cancellation);
        final Set<String> names = ask(read);
        if (names.isEmpty()) {
            final String why = "the task's grant allows no operation of the planner";
            failed(Planner.Reason.NOT_GRANTED + ": " + why, Planner.Reason.NOT_GRANTED.name());
            throw new Planner.Unavailable(Planner.Reason.NOT_GRANTED, why, null);
        }
        succeeded();
        return read.tools().values().stream().filter(tool -> names.contains(tool.name())).toList();
    }

    /** The names the grant allows, as last answered for this reading, else asked now. */
    private Set<String> known(Loaded read) {
        final Granted known = granted;
        try {
            return known != null && known.of() == read && known.failure() == null
                    ? known.names()
                    : ask(read);
        } catch (Planner.Unavailable ex) {
            throw new CallFailed(ex.reason() + ": " + ex.getMessage(), ex);
        }
    }

    /** Asks for the grant; a question that fails drops the grant known. */
    private Set<String> ask(Loaded read) {
        final long turn;
        synchronized (this) {
            turn = ++asked;
        }
        Granted answer;
        try {
            answer = new Granted(read, grant.of(read.forTasks()), null);
        } catch (Planner.Unavailable ex) {
            answer = new Granted(read, Set.of(), ex);
        }
        final Granted newest = newest(turn, answer);
        final Planner.@Nullable Unavailable failure = newest.failure();
        if (failure != null) {
            failed(failure.reason() + ": " + told(failure), failure.reason().name());
            throw failure;
        }
        if (newest.of() != read) {
            throw new Planner.Unavailable(
                    Planner.Reason.READING, "the planner's description was read anew", null);
        }
        return newest.names();
    }

    /** Keeps an answer unless a later question was answered first, and gives the one kept. */
    private synchronized Granted newest(long turn, Granted answer) {
        final Granted known = granted;
        if (known != null && turn < kept) {
            return known;
        }
        kept = turn;
        granted = answer;
        return answer;
    }

    /** A failure as standard error names it, with what broke underneath. */
    private static String told(Planner.Unavailable failure) {
        return failure.getCause() instanceof CallFailed broken && broken.refusal() == null
                ? failure.getMessage() + ": " + broken.getMessage()
                : String.valueOf(failure.getMessage());
    }

    private synchronized void succeeded() {
        lastFailure = null;
    }

    /** The planner's operations, read once they can be, by one look at a time. */
    private Loaded load(Cancellation cancellation) {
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
                    OpenApiTools.of(planner.openApi(cancellation)).fixing(PlannerDaemon.PROJECT);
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
                            description.operations(),
                            description.refusals(),
                            new PlannerDaemon(planner, description, transfers, signer::project));
            loaded = read;
            succeeded();
            return read;
        } catch (Planner.Unavailable ex) {
            if (!cancellation.cancelled()) {
                // One the agent took back says nothing about the planner.
                failed(ex.reason() + ": " + ex.getMessage(), ex.reason().name());
            }
            throw ex;
        } catch (IllegalArgumentException ex) {
            final String refused = "the planner's description is refused";
            failed(refused + ": " + ex.getMessage(), refused);
            throw ex;
        } finally {
            reading.set(false);
        }
    }

    /** Names a failure once, not at every look while it lasts. */
    private synchronized void failed(String why, String exported) {
        if (!why.equals(lastFailure)) {
            final String said = "porelo-mcp: no planner tools offered: ";
            err.say(said + why, said + exported);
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
            if (unavailable.getCause() instanceof CallFailed refused
                    && refused.refusal() instanceof String refusal) {
                status.put("refusal", refusal);
                final @Nullable Map<String, Object> parameters = refused.parameters();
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
                        "Why the planner's tools of this machine are not offered to this task. Call it to"
                                + " read again: once they can be offered, they are listed"
                                + " and this tool is gone.");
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
            case SOCKET_REFUSED ->
                    "the planner's socket could have been placed by another account, or its path is"
                            + " too long for a socket, so it is not used";
            case NOT_ACCEPTED -> "the planner refused the task's signed requests";
            case READING -> "the planner's description is being read right now; ask again";
            case NO_ANSWER ->
                    "the planner gave no answer that can be read in time; it may still carry out"
                            + " the call";
            case NO_DESCRIPTION -> "the planner did not answer its description";
            case NOT_SIGNED -> "porelod did not sign the task's request for the planner";
            case NOT_GRANTED ->
                    "the task's grant allows no operation of the planner, or porelod does not say"
                            + " what it allows";
        };
    }

    private record Loaded(
            Map<String, Tool> tools,
            List<OpenApiTools.Operation> operations,
            Set<String> refusals,
            PlannerDaemon daemon) {

        /** The operations no mark closes to a task. */
        List<OpenApiTools.Operation> forTasks() {
            return operations.stream().filter(each -> each.notForTasks() == null).toList();
        }

        /** Why no task may call an operation, or {@code null} when no mark says so. */
        @Nullable String notForTasks(String id) {
            return operations.stream()
                    .filter(each -> each.id().equals(id))
                    .findFirst()
                    .map(OpenApiTools.Operation::notForTasks)
                    .orElse(null);
        }
    }

    /** What the grant allows of one reading's operations, or why that is not known. */
    private record Granted(Loaded of, Set<String> names, Planner.@Nullable Unavailable failure) {}

    /** A backend that answers once and hears of a cancel whichever way it is called. */
    private interface Cancellable extends Daemon {

        @Override
        Map<String, Object> call(
                String method, Map<String, Object> parameters, Cancellation cancellation);

        @Override
        default Map<String, Object> call(String method, Map<String, Object> parameters) {
            return call(method, parameters, new Cancellation());
        }

        @Override
        default Map<String, Object> stream(
                String method,
                Map<String, Object> parameters,
                Consumer<Map<String, Object>> each,
                Cancellation cancellation) {
            final Map<String, Object> reply = call(method, parameters, cancellation);
            each.accept(reply);
            return reply;
        }
    }

    /** The planner, an operation the grant does not allow refused before it is signed. */
    private final class Granting implements Cancellable {

        private final Loaded read;

        Granting(Loaded read) {
            this.read = read;
        }

        @Override
        public Map<String, Object> call(
                String method, Map<String, Object> parameters, Cancellation cancellation) {
            final @Nullable String closed = read.notForTasks(method);
            if (closed != null) {
                throw new CallFailed(NOT_FOR_AGENTS, Map.of("operation", method, "why", closed));
            }
            if (!known(read).contains(method)) {
                throw new CallFailed(NOT_GRANTED, Map.of("operation", method));
            }
            if (cancellation.cancelled()) {
                // The question may have taken long; what was cancelled meanwhile is never sent.
                throw new CallFailed(PlannerClient.CANCELLED);
            }
            return read.daemon().call(method, parameters, cancellation);
        }
    }

    /** The planner, its reading dropped when a call finds it no longer running. */
    private final class Forgetting implements Planner {

        private final Planner planner;

        Forgetting(Planner planner) {
            this.planner = planner;
        }

        @Override
        public String openApi(Cancellation cancellation) {
            return planner.openApi(cancellation);
        }

        @Override
        public Answer call(Request request, Cancellation cancellation) {
            return forgetting(() -> planner.call(request, cancellation));
        }

        @Override
        public Answer attach(
                Request request, long length, InputStream content, Cancellation cancellation) {
            return forgetting(() -> planner.attach(request, length, content, cancellation));
        }

        @Override
        public Answer fetch(Request request, long most, Sink sink, Cancellation cancellation) {
            return forgetting(() -> planner.fetch(request, most, sink, cancellation));
        }

        private Answer forgetting(Supplier<Answer> call) {
            try {
                return call.get();
            } catch (Unavailable ex) {
                if (ex.reason() == Reason.NOT_RUNNING) {
                    loaded = null;
                }
                throw ex;
            }
        }
    }
}
