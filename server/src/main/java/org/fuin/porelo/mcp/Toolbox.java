package org.fuin.porelo.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
     * @return The tool, or {@code null} when there is none of that name.
     * @throws org.fuin.porelo.wire.varlink.VarlinkException Without an error name when a backend
     *     that may hold it cannot be reached.
     */
    @Nullable Tool tool(String name);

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
     * A fixed set of tools, all calls to one backend.
     *
     * @param tools The tools, by their order.
     * @param daemon Where every call goes.
     * @param runResults Whether a reply's {@code result} is a run's.
     * @return The toolbox.
     * @throws IllegalArgumentException When two tools share a name.
     */
    static Toolbox of(List<Tool> tools, Daemon daemon, boolean runResults) {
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
            public @Nullable Tool tool(String name) {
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
        };
    }
}
