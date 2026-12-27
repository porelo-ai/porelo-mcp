package org.fuin.porelo.mcp;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** {@code porelo-mcp --check}: whether the daemon is reached, and the tools it offers. */
final class CheckCommand {

    private CheckCommand() {}

    /**
     * Says whether the daemon is reached: its version, then each method offered as a tool, one per
     * line.
     */
    static int run(
            Main.Arguments arguments,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        final Path socket;
        try {
            socket = Commands.personsSocket(arguments.rest(), environment);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return ex instanceof Commands.NoDaemonSocket ? Main.NO_DAEMON : Main.REFUSED;
        }
        final SocketDaemon daemon = new SocketDaemon(socket, arguments.limits());
        final List<Tool> tools;
        try {
            tools = daemon.describe(Lines.printed(err)).tools();
        } catch (CallFailed ex) {
            err.println(
                    "porelo-mcp: GET /openapi on "
                            + socket
                            + " was not answered: "
                            + ex.getMessage());
            return Main.NO_DAEMON;
        } catch (IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: the description on "
                            + socket
                            + " is not porelod's: "
                            + ex.getMessage());
            return Main.NO_DAEMON;
        }
        final Object version;
        try {
            version = daemon.ask(OpenApiTools.INFO, Map.of()).get("version");
        } catch (CallFailed ex) {
            err.println("porelo-mcp: Info on " + socket + " was not answered: " + ex.getMessage());
            return Main.NO_DAEMON;
        }
        if (!(version instanceof String named) || named.isBlank()) {
            err.println("porelo-mcp: Info on " + socket + " named no version");
            return Main.NO_DAEMON;
        }
        out.println("porelo-mcp reaches porelod " + version + " at " + socket);
        for (final Tool tool : tools) {
            out.println(tool.name());
        }
        out.flush();
        return Main.STOPPED;
    }
}
