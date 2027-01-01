package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.telemetry.Telemetry;
import org.fuin.porelo.wire.LimitFactors;

/** {@code porelo-mcp planner}: the running planner's tools for a person's own MCP client. */
final class PlannerCommand {

    private PlannerCommand() {}

    /**
     * Serves a person's own MCP client over standard input and output with the operations the
     * planner of the person's account on this machine marks for agents, each call sent as the
     * planner's REST request on its own socket. A planner that is not running, or whose description
     * does not parse, is named on standard error, and the client is offered no tools.
     */
    static int run(
            Main.Arguments arguments,
            InputStream in,
            PrintStream out,
            Map<String, String> environment,
            Telemetry telemetry) {
        final Lines err = Commands.lines(telemetry);
        if (!arguments.rest().isEmpty()) {
            final String said = "porelo-mcp: planner takes no argument but " + LimitFactors.OPTION;
            err.say(said, said);
            return Main.REFUSED;
        }
        final Tracing tracing =
                new Tracing(
                        telemetry, Tracing.Mode.PLANNER, null, environment.get(Tracing.STARTED_IN));
        final PlannerClient client = PlannerClient.of(environment, arguments.limits(), tracing);
        List<Tool> tools = List.of();
        Set<String> refusals = Set.of();
        Daemon daemon =
                (method, parameters) -> {
                    throw new CallFailed("the planner offers no tools");
                };
        try {
            final OpenApiTools.Description description =
                    OpenApiTools.of(client.openApi(new Cancellation()));
            tools = description.tools();
            refusals = description.refusals();
            daemon =
                    new PlannerDaemon(
                            client,
                            description,
                            Transfers.of(
                                    WorkingFolder.of(
                                            Path.of("").toAbsolutePath(), homes(environment)),
                                    arguments.limits().services(PlannerClient.WRITE)));
        } catch (Planner.Unavailable ex) {
            final String said = "porelo-mcp: no tools offered: " + ex.reason();
            err.say(said + ": " + ex.getMessage(), said);
        } catch (IllegalArgumentException ex) {
            final String said =
                    "porelo-mcp: no tools offered: the planner's description is refused";
            err.say(said + ": " + ex.getMessage(), said);
        }
        // The planner's "result" is its own, never a run's.
        final McpSession session =
                new McpSession(
                        Toolbox.of(tools, daemon, false, refusals), Commands.version(), tracing);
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

    /** The person's home folder, as the account and as the environment name it. */
    private static List<Path> homes(Map<String, String> environment) {
        final List<Path> homes = new ArrayList<>();
        homes.add(Path.of(System.getProperty("user.home")));
        final String named = environment.get("HOME");
        if (named != null && !named.isBlank()) {
            homes.add(Path.of(named));
        }
        return homes;
    }
}
