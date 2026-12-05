package org.fuin.porelo.mcp;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.wire.varlink.VarlinkException;

/** {@code porelo-mcp --check}: whether the daemon is reached, and the tools it offers. */
final class CheckCommand {

    private CheckCommand() {}

    /**
     * Says whether the daemon is reached: its version, then each method offered as a tool, one per
     * line.
     */
    static int run(
            List<String> args, PrintStream out, PrintStream err, Map<String, String> environment) {
        final Path socket;
        try {
            socket = Commands.personsSocket(args, environment);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return ex instanceof Commands.NoDaemonSocket ? Main.NO_DAEMON : Main.REFUSED;
        }
        final SocketDaemon daemon = new SocketDaemon(socket);
        final Object version;
        try {
            version = daemon.ask("org.varlink.service.GetInfo", Map.of()).get("version");
            if (!(version instanceof String named) || named.isBlank()) {
                err.println("porelo-mcp: GetInfo on " + socket + " named no version");
                return Main.NO_DAEMON;
            }
        } catch (VarlinkException ex) {
            err.println(
                    "porelo-mcp: GetInfo on " + socket + " was not answered: " + ex.getMessage());
            return Main.NO_DAEMON;
        }
        final List<Tool> tools;
        try {
            tools = Commands.toolsOf(daemon.describe(Commands.INTERFACE), err);
        } catch (VarlinkException ex) {
            err.println(
                    "porelo-mcp: GetInterfaceDescription of "
                            + Commands.INTERFACE
                            + " on "
                            + socket
                            + " was not answered: "
                            + ex.getMessage());
            return Main.NO_DAEMON;
        } catch (IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: the description of "
                            + Commands.INTERFACE
                            + " on "
                            + socket
                            + " does not parse: "
                            + ex.getMessage());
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
