package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.VarlinkException;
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
            PrintStream err,
            Map<String, String> environment) {
        final Map<String, String> options;
        try {
            options =
                    Commands.options(
                            arguments.rest(), Set.of("--task", "--socket", "--daemon-socket"));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return Main.REFUSED;
        }
        final String task = java.util.Objects.requireNonNull(options.get("--task"));
        final Path socket;
        final SocketDaemon daemon;
        try {
            socket = Commands.path("--socket", options.get("--socket"));
            daemon =
                    new SocketDaemon(
                            Commands.path("--daemon-socket", options.get("--daemon-socket")));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return Main.REFUSED;
        }
        final BearerToken token;
        try {
            token = BearerToken.read(in);
            in.close();
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return Main.REFUSED;
        } catch (IOException ex) {
            err.println(
                    "porelo-mcp: " + task + ": standard input cannot be read: " + ex.getMessage());
            return Main.REFUSED;
        }
        final Toolbox toolbox;
        try {
            final String description = daemon.describe(Commands.INTERFACE);
            final List<Tool> tools = withoutSigning(Commands.toolsOf(description, err), err);
            toolbox =
                    looksForPlanner(description)
                            ? taskTools(
                                    tools,
                                    description,
                                    daemon,
                                    task,
                                    arguments.limits(),
                                    err,
                                    environment)
                            : Toolbox.of(tools, daemon, true);
        } catch (VarlinkException | IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: "
                            + task
                            + ": the daemon at "
                            + daemon.socket()
                            + " gave no interface: "
                            + ex.getMessage());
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
                            new McpSession(toolbox, Commands.version()),
                            McpHttpServer.sameUserAs(SocketPlace.check(socket)),
                            arguments.limits().services(DEADLINE),
                            arguments.limits().machines(PATIENCE),
                            task,
                            err);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return Main.REFUSED;
        } catch (IOException ex) {
            err.println(
                    "porelo-mcp: "
                            + task
                            + ": the socket "
                            + socket
                            + " cannot be bound: "
                            + ex.getMessage());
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
            err.println("porelo-mcp: " + task + ": serving failed: " + ex.getMessage());
            return Main.FAILED;
        } finally {
            // On this thread too, so the process cannot exit before the path is gone.
            server.close();
        }
        return stopped.get() ? Main.STOPPED : Main.FAILED;
    }

    /**
     * Whether the task's daemon socket may sign planner requests for the task: it describes {@code
     * SignFor} only while the task's signed project file names a signed service, and refuses a
     * service it does not name, which the status tool then shows.
     */
    private static boolean looksForPlanner(String description) {
        return VarlinkIdl.parse(description).methods().stream()
                .anyMatch(method -> method.name().equals(TaskSigner.NAME));
    }

    /**
     * The tools but {@code SignFor}, which signs any request form of a listed service it is given
     * and is this program's own call: a marker that offers it is named and refused here too.
     */
    static List<Tool> withoutSigning(List<Tool> tools, PrintStream err) {
        final List<Tool> kept = new ArrayList<>();
        for (final Tool tool : tools) {
            if (tool.name().equals(TaskSigner.NAME)) {
                err.println(
                        "porelo-mcp: "
                                + tool.name()
                                + " is marked for agents, yet it is porelo-mcp's own call: no tool");
            } else {
                kept.add(tool);
            }
        }
        err.flush();
        return List.copyOf(kept);
    }

    /** The daemon's tools and the planner's, each planner request signed by the task's key. */
    private static Toolbox taskTools(
            List<Tool> tools,
            String description,
            SocketDaemon daemon,
            String task,
            LimitFactors limits,
            PrintStream err,
            Map<String, String> environment) {
        final TaskSigner signer = new TaskSigner(daemon, task);
        return new TaskTools(
                tools,
                daemon,
                PlannerClient.of(environment, limits, signer),
                signer,
                err,
                TaskTools.errors(description));
    }
}
