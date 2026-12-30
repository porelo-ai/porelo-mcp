package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.telemetry.Telemetry;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/** {@code porelo-mcp serve}: one task's MCP socket, as the daemon starts it. */
final class ServeCommand {

    /** How long one connection may take, head and body, before the services factor. */
    private static final Duration DEADLINE = Duration.ofSeconds(30);

    /**
     * How long a stop waits for answers under way, before the machines factor: well below the ten
     * seconds porelod gives the process to exit, by the same factor.
     */
    private static final Duration PATIENCE = Duration.ofSeconds(2);

    private ServeCommand() {}

    /** Serves one task's MCP socket, as the daemon starts it. */
    static int run(
            Main.Arguments arguments,
            InputStream in,
            PrintStream out,
            Map<String, String> environment,
            Telemetry telemetry) {
        final Lines err = Commands.lines(telemetry);
        final Map<String, String> options;
        try {
            options =
                    Commands.options(
                            arguments.rest(), Set.of("--task", "--socket", "--daemon-socket"));
        } catch (StartRefused ex) {
            err.say("porelo-mcp: " + ex.getMessage(), "porelo-mcp: the start was refused");
            return Main.REFUSED;
        }
        final String task = java.util.Objects.requireNonNull(options.get("--task"));
        final String named = "porelo-mcp: " + task + ": ";
        final Tracing tracing =
                new Tracing(
                        telemetry, Tracing.Mode.SERVE, task, environment.get(Tracing.STARTED_IN));
        final @Nullable String principal;
        try {
            principal = TaskSigner.expected(environment);
        } catch (StartRefused ex) {
            err.say(named + ex.getMessage(), named + "the task's principal was refused");
            return Main.REFUSED;
        }
        final Path socket;
        final SocketDaemon daemon;
        try {
            socket = Commands.path("--socket", options.get("--socket"));
            daemon =
                    new SocketDaemon(
                            Commands.path("--daemon-socket", options.get("--daemon-socket")),
                            arguments.limits(),
                            tracing,
                            (printed, exported) -> err.say(named + printed, named + exported));
        } catch (StartRefused ex) {
            err.say(named + ex.getMessage(), named + "a socket's path was refused");
            return Main.REFUSED;
        }
        final BearerToken token;
        try {
            token = BearerToken.read(in);
            in.close();
        } catch (StartRefused ex) {
            err.say(named + ex.getMessage(), named + "the token was refused");
            return Main.REFUSED;
        } catch (IOException ex) {
            err.say(
                    named + "standard input cannot be read: " + ex.getMessage(),
                    named + "standard input cannot be read");
            return Main.REFUSED;
        }
        final Toolbox toolbox;
        try {
            final OpenApiTools.DaemonDescription description = daemon.describe(err);
            // SignFor is described only while the task's signed project file names a signed
            // service.
            toolbox =
                    description.routes().containsKey(TaskSigner.NAME)
                            ? taskTools(
                                    description,
                                    daemon,
                                    new TaskSigner(daemon, task, principal),
                                    arguments.limits(),
                                    err,
                                    environment,
                                    tracing)
                            : Toolbox.of(
                                    description.tools(),
                                    daemon,
                                    true,
                                    description.errors().keySet());
        } catch (CallFailed | IllegalArgumentException ex) {
            err.say(
                    named
                            + "the daemon at "
                            + daemon.socket()
                            + " gave no description: "
                            + ex.getMessage(),
                    named + "the daemon gave no description");
            return Main.NO_DAEMON;
        }
        // Handled from here on, so a stop while binding still removes the path and exits 0.
        final java.util.concurrent.atomic.AtomicBoolean stopped =
                new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<@Nullable McpHttpServer> bound =
                new java.util.concurrent.atomic.AtomicReference<>();
        final Runnable stop =
                () -> {
                    stopped.set(true);
                    final McpHttpServer running = bound.get();
                    if (running != null) {
                        running.close();
                    }
                };
        sun.misc.Signal.handle(new sun.misc.Signal("TERM"), signal -> stop.run());
        sun.misc.Signal.handle(new sun.misc.Signal("INT"), signal -> stop.run());
        final McpHttpServer server;
        try {
            server =
                    new McpHttpServer(
                            socket,
                            token,
                            new McpSession(toolbox, Commands.version(), tracing),
                            McpHttpServer.sameUserAs(SocketPlace.check(socket)),
                            arguments.limits().services(DEADLINE),
                            arguments.limits().machines(PATIENCE),
                            task,
                            err);
        } catch (StartRefused ex) {
            err.say(named + ex.getMessage(), named + "the socket's place was refused");
            return Main.REFUSED;
        } catch (IOException ex) {
            err.say(
                    named + "the socket " + socket + " cannot be bound: " + ex.getMessage(),
                    named + "the socket cannot be bound");
            return Main.REFUSED;
        }
        bound.set(server);
        if (stopped.get()) {
            // Stopped while binding: no ready, and the path is removed.
            server.close();
            return Main.STOPPED;
        }
        out.println("ready");
        out.flush();
        try {
            server.serve();
        } catch (IOException ex) {
            err.say(named + "serving failed: " + ex.getMessage(), named + "serving failed");
            return Main.FAILED;
        } finally {
            // On this thread too, so the process cannot exit before the path is gone.
            server.close();
        }
        return stopped.get() ? Main.STOPPED : Main.FAILED;
    }

    /** The daemon's tools and the planner's, each planner request signed by the task's key. */
    private static Toolbox taskTools(
            OpenApiTools.DaemonDescription description,
            SocketDaemon daemon,
            TaskSigner signer,
            LimitFactors limits,
            Lines err,
            Map<String, String> environment,
            Tracing tracing) {
        return new TaskTools(
                description.tools(),
                daemon,
                PlannerClient.of(environment, limits, signer, tracing),
                signer,
                new PlannerGrant(daemon::ask),
                Transfers.of(new TaskFiles(daemon::ask), limits.services(PlannerClient.WRITE)),
                err,
                description.errors());
    }
}
