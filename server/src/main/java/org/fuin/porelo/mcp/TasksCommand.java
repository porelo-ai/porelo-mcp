package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.telemetry.Telemetry;

/** {@code porelo-mcp tasks}: the daemon's tools for a person's own MCP client over stdio. */
final class TasksCommand {

    private TasksCommand() {}

    /**
     * Serves a person's own MCP client over standard input and output, one JSON-RPC message per
     * line, with only the tools the daemon's sets allow; nothing but protocol goes to standard
     * output.
     */
    static int run(
            Main.Arguments arguments,
            InputStream in,
            PrintStream out,
            Map<String, String> environment,
            Telemetry telemetry) {
        final Lines err = Commands.lines(telemetry);
        final Path socket;
        try {
            socket = Commands.personsSocket(arguments.rest(), environment);
        } catch (StartRefused ex) {
            err.say("porelo-mcp: " + ex.getMessage(), "porelo-mcp: the start was refused");
            return ex instanceof Commands.NoDaemonSocket ? Main.NO_DAEMON : Main.REFUSED;
        }
        final Tracing tracing =
                new Tracing(
                        telemetry, Tracing.Mode.TASKS, null, environment.get(Tracing.STARTED_IN));
        final SocketDaemon daemon =
                new SocketDaemon(
                        socket,
                        arguments.limits(),
                        tracing,
                        (printed, exported) ->
                                err.say("porelo-mcp: " + printed, "porelo-mcp: " + exported));
        final OpenApiTools.DaemonDescription description;
        try {
            description = daemon.describe(err);
        } catch (CallFailed | IllegalArgumentException ex) {
            err.say(
                    "porelo-mcp: the daemon at "
                            + socket
                            + " gave no description: "
                            + ex.getMessage(),
                    "porelo-mcp: the daemon gave no description");
            return Main.NO_DAEMON;
        }
        List<Tool> offered;
        try {
            offered = McpMethods.of(daemon::ask).offered(description.tools(), err);
        } catch (CallFailed ex) {
            if (ex.refusal() == null) {
                err.say(
                        "porelo-mcp: the daemon at "
                                + socket
                                + " was not reached: "
                                + ex.getMessage(),
                        "porelo-mcp: the daemon was not reached");
                return Main.NO_DAEMON;
            }
            err.say(
                    "porelo-mcp: no tools offered: McpMethods was refused: " + ex.getMessage(),
                    "porelo-mcp: no tools offered: McpMethods was refused");
            offered = List.of();
        } catch (IllegalArgumentException ex) {
            err.say(
                    "porelo-mcp: no tools offered: " + ex.getMessage(),
                    "porelo-mcp: no tools offered: McpMethods answered no set");
            offered = List.of();
        }
        final McpSession session =
                new McpSession(
                        Toolbox.of(offered, daemon, true, description.errors().keySet()),
                        Commands.version(),
                        tracing);
        try {
            StdioLines.serve(session, in, out);
        } catch (IOException ex) {
            err.say(
                    "porelo-mcp: standard input or output failed: " + ex.getMessage(),
                    "porelo-mcp: standard input or output failed");
            return Main.FAILED;
        }
        return Main.STOPPED;
    }
}
