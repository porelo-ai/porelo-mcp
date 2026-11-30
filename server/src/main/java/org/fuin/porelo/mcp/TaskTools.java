package org.fuin.porelo.mcp;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.jspecify.annotations.Nullable;

/**
 * A task's tools on its own socket: the daemon's, and the person's planner's operations that take a
 * project, each signed by the task's key through the daemon. The planner's description is read at
 * the first look at the tools and again while it could not be read, so a planner started after the
 * task is offered; until then its tools are absent and the daemon's keep working. A planner found
 * gone by a call is read anew at the next look, so its tools are absent again while it does not
 * run. One read runs at a time, outside any lock: a look that comes while it runs is told so at
 * once and never waits on a listener that does not answer.
 */
final class TaskTools implements Toolbox {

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
     */
    TaskTools(
            List<Tool> daemonTools,
            Daemon daemon,
            Planner planner,
            TaskSigner signer,
            PrintStream err) {
        for (final Tool tool : daemonTools) {
            if (this.daemonTools.put(tool.name(), tool) != null) {
                throw new IllegalArgumentException("Two tools are named '" + tool.name() + "'");
            }
        }
        this.daemon = daemon;
        this.planner = new Forgetting(planner);
        this.signer = signer;
        this.err = err;
    }

    @Override
    public List<Tool> tools() {
        final List<Tool> tools = new ArrayList<>(daemonTools.values());
        try {
            tools.addAll(load().tools().values());
        } catch (RuntimeException ex) {
            // Named by load; the daemon's tools are offered without the planner's.
        }
        return List.copyOf(tools);
    }

    @Override
    public @Nullable Tool tool(String name) {
        final Tool own = daemonTools.get(name);
        if (own != null) {
            return own;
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
                    Planner.Reason.UNREACHABLE,
                    "the planner's description is still being read",
                    null);
        }
        try {
            final OpenApiTools.Description description =
                    OpenApiTools.of(planner.openApi()).fixing(PlannerDaemon.PROJECT);
            final Map<String, Tool> tools = new LinkedHashMap<>();
            for (final Tool tool : description.tools()) {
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
