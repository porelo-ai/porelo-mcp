package org.fuin.porelo.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** The tools a session offers and where each one's call goes. */
interface Toolbox {

    /**
     * The tools offered now, by their order.
     *
     * @return The tools.
     */
    List<Tool> tools();

    /**
     * One tool by its name.
     *
     * @param name The tool's name.
     * @param cancellation Ends the asking of a backend when cancelled.
     * @return The tool, or {@code null} when there is none of that name.
     * @throws CallFailed Without an error name when a backend that may hold it cannot be reached.
     */
    @Nullable Tool tool(String name, Cancellation cancellation);

    /**
     * Whether finding a tool may first ask a backend, which takes time a client may not wait out.
     *
     * @param name The tool's name.
     * @return Whether a backend may be asked.
     */
    default boolean reads(String name) {
        return false;
    }

    /**
     * Where a tool's call goes.
     *
     * @param tool One of the tools.
     * @return Its backend.
     */
    Daemon daemon(Tool tool);

    /**
     * Whether a tool's reply {@code result} is the daemon's run result, shown first; another
     * backend's reply is shown whole, as it came.
     *
     * @param tool One of the tools.
     * @return Whether its {@code result} is a run's.
     */
    boolean runResults(Tool tool);

    /**
     * Whether the tools may change while the session runs, so a client must not keep the list.
     *
     * @return Whether they may change.
     */
    boolean changes();

    /**
     * The names of the refusals its backends' descriptions name.
     *
     * @return The names known now.
     */
    default Set<String> refusals() {
        return Set.of();
    }

    /**
     * A fixed set of tools, all calls to one backend.
     *
     * @param tools The tools, by their order.
     * @param daemon Where every call goes.
     * @param runResults Whether a reply's {@code result} is a run's.
     * @return The toolbox.
     * @throws IllegalArgumentException When two tools share a name.
     */
    static Toolbox of(List<Tool> tools, Daemon daemon, boolean runResults) {
        return of(tools, daemon, runResults, Set.of());
    }

    /**
     * A fixed set of tools, all calls to one backend, and the refusals it describes.
     *
     * @param tools As above.
     * @param daemon As above.
     * @param runResults As above.
     * @param refusals The names of the refusals the backend's description names.
     * @return The toolbox.
     * @throws IllegalArgumentException When two tools share a name.
     */
    static Toolbox of(List<Tool> tools, Daemon daemon, boolean runResults, Set<String> refusals) {
        final Map<String, Tool> named = new LinkedHashMap<>();
        for (final Tool tool : tools) {
            if (named.put(tool.name(), tool) != null) {
                throw new IllegalArgumentException("Two tools are named '" + tool.name() + "'");
            }
        }
        final List<Tool> listed = List.copyOf(named.values());
        return new Toolbox() {
            @Override
            public List<Tool> tools() {
                return listed;
            }

            @Override
            public @Nullable Tool tool(String name, Cancellation cancellation) {
                return named.get(name);
            }

            @Override
            public Daemon daemon(Tool tool) {
                return daemon;
            }

            @Override
            public boolean runResults(Tool tool) {
                return runResults;
            }

            @Override
            public boolean changes() {
                return false;
            }

            @Override
            public Set<String> refusals() {
                return refusals;
            }
        };
    }
}
