package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.wire.varlink.VarlinkException;

/** {@code porelo-mcp tasks}: the daemon's tools for a person's own MCP client over stdio. */
final class TasksCommand {

    private TasksCommand() {}

    /**
     * Serves a person's own MCP client over standard input and output, one JSON-RPC message per
     * line, with only the tools the daemon's sets allow; nothing but protocol goes to standard
     * output.
     */
    static int run(
            List<String> args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        final Path socket;
        try {
            socket = Commands.personsSocket(args, environment);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return ex instanceof Commands.NoDaemonSocket ? Main.NO_DAEMON : Main.REFUSED;
        }
        final SocketDaemon daemon = new SocketDaemon(socket);
        final List<Tool> tools;
        try {
            tools = Commands.toolsOf(daemon.describe(Commands.INTERFACE), err);
        } catch (VarlinkException | IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: the daemon at "
                            + socket
                            + " gave no interface: "
                            + ex.getMessage());
            return Main.NO_DAEMON;
        }
        List<Tool> offered;
        try {
            offered = McpMethods.of(daemon::ask).offered(tools, err);
        } catch (VarlinkException ex) {
            if (ex.getErrorName() == null) {
                err.println(
                        "porelo-mcp: the daemon at "
                                + socket
                                + " was not reached: "
                                + ex.getMessage());
                return Main.NO_DAEMON;
            }
            err.println(
                    "porelo-mcp: no tools offered: the daemon answered McpMethods with "
                            + ex.getErrorName());
            offered = List.of();
        } catch (IllegalArgumentException ex) {
            err.println("porelo-mcp: no tools offered: " + ex.getMessage());
            offered = List.of();
        }
        err.flush();
        final McpSession session = new McpSession(offered, daemon, Commands.version());
        try {
            StdioLines.serve(session, in, out);
        } catch (IOException ex) {
            err.println("porelo-mcp: standard input or output failed: " + ex.getMessage());
            return Main.FAILED;
        }
        return Main.STOPPED;
    }
}
