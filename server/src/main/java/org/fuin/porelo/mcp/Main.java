package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.jspecify.annotations.Nullable;

/**
 * The {@code porelo-mcp} command. Its arguments, exit codes and start order are the contract with
 * the daemon that starts it, written in {@code doc/binding.md}.
 */
public final class Main {

    /** Stopped on {@code SIGTERM} or {@code SIGINT}. */
    static final int STOPPED = 0;

    /** Failed after {@code ready}. */
    static final int FAILED = 1;

    /** Refused at start: wrong arguments, a refused token, or a socket place refused. */
    static final int REFUSED = 2;

    /** The daemon socket was not reachable, or its interface not readable, before {@code ready}. */
    static final int NO_DAEMON = 3;

    /** Refused at start for its limits line, as every program the daemon starts refuses one. */
    static final int LIMITS_REFUSED = 64;

    /** The interface whose methods are the tools. */
    static final String INTERFACE = "org.fuin.porelo.Tasks1";

    /** How long one connection may take, head and body, before the services factor. */
    static final Duration DEADLINE = Duration.ofSeconds(30);

    private Main() {}

    /**
     * Runs the command and exits with its code.
     *
     * @param args The arguments.
     */
    public static void main(String[] args) {
        System.exit(run(args, System.in, System.out, System.err, System.getenv()));
    }

    /**
     * Runs the command.
     *
     * @param args The arguments.
     * @param in Standard input, where the token comes from.
     * @param out Standard output, where {@code ready} goes.
     * @param err Standard error, for every other word.
     * @param environment The environment, where the daemon's default socket comes from.
     * @return The exit code.
     */
    static int run(
            String[] args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        final String mode = args.length == 0 ? "" : args[0];
        if (!Set.of("serve", "tasks", "planner", "--check").contains(mode)) {
            err.println(
                    "porelo-mcp: usage: porelo-mcp serve --task <container> --socket <path> --daemon-socket <path>"
                            + " [--limits <line>]");
            err.println("       porelo-mcp tasks [--daemon-socket <path>] [--limits <line>]");
            err.println("       porelo-mcp planner [--limits <line>]");
            err.println("       porelo-mcp --check [--daemon-socket <path>] [--limits <line>]");
            return REFUSED;
        }
        final Arguments arguments;
        try {
            arguments = Arguments.of(List.of(args).subList(1, args.length));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return REFUSED;
        } catch (IllegalArgumentException ex) {
            err.println("porelo-mcp: " + LimitFactors.OPTION + ": " + ex.getMessage());
            return LIMITS_REFUSED;
        }
        return switch (mode) {
            case "--check" -> check(arguments.rest(), out, err, environment);
            case "tasks" -> tasks(arguments.rest(), in, out, err, environment);
            case "planner" -> planner(arguments, in, out, err, environment);
            default -> serve(arguments, in, out, err, environment);
        };
    }

    /**
     * The arguments after the mode: the limits line, taken out wherever it stands, and the rest.
     *
     * @param limits The factors the line names, all four at 1.0 when none is given.
     * @param rest The other arguments, in their order.
     */
    record Arguments(LimitFactors limits, List<String> rest) {

        /**
         * Takes the limits line out of the arguments, which come in {@code --name value} pairs.
         *
         * @param given The arguments after the mode.
         * @return The factors and the other arguments.
         * @throws StartRefused When the option has no value or is given twice.
         * @throws IllegalArgumentException When the line is refused, naming what is wrong.
         */
        static Arguments of(List<String> given) throws StartRefused {
            @Nullable LimitFactors limits = null;
            final List<String> rest = new java.util.ArrayList<>();
            for (int i = 0; i < given.size(); i += 2) {
                if (!given.get(i).equals(LimitFactors.OPTION)) {
                    rest.addAll(given.subList(i, Math.min(i + 2, given.size())));
                    continue;
                }
                if (i + 1 == given.size()) {
                    throw new StartRefused(LimitFactors.OPTION + " needs a value");
                }
                if (limits != null) {
                    throw new StartRefused(LimitFactors.OPTION + " is given twice");
                }
                limits = LimitFactors.parse(given.get(i + 1));
            }
            return new Arguments(limits == null ? LimitFactors.DEFAULT : limits, rest);
        }
    }

    /** Serves one task's MCP socket, as the daemon starts it. */
    private static int serve(
            Arguments arguments,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        final Map<String, String> options;
        try {
            options = options(arguments.rest(), Set.of("--task", "--socket", "--daemon-socket"));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return REFUSED;
        }
        final String task = java.util.Objects.requireNonNull(options.get("--task"));
        final Path socket;
        final SocketDaemon daemon;
        try {
            socket = path("--socket", options.get("--socket"));
            daemon = new SocketDaemon(path("--daemon-socket", options.get("--daemon-socket")));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return REFUSED;
        }
        final BearerToken token;
        try {
            token = BearerToken.read(in);
            in.close();
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return REFUSED;
        } catch (IOException ex) {
            err.println(
                    "porelo-mcp: " + task + ": standard input cannot be read: " + ex.getMessage());
            return REFUSED;
        }
        final Toolbox toolbox;
        try {
            final String description = daemon.describe(INTERFACE);
            final List<Tool> tools = withoutSigning(toolsOf(description, err), err);
            toolbox =
                    signsForPlanner(description)
                            ? taskTools(tools, daemon, task, arguments.limits(), err, environment)
                            : Toolbox.of(tools, daemon, true);
        } catch (VarlinkException | IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: "
                            + task
                            + ": the daemon at "
                            + daemon.socket()
                            + " gave no interface: "
                            + ex.getMessage());
            return NO_DAEMON;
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
                            new McpSession(toolbox, version()),
                            McpHttpServer.sameUserAs(SocketPlace.check(socket)),
                            arguments.limits().services(DEADLINE));
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + task + ": " + ex.getMessage());
            return REFUSED;
        } catch (IOException ex) {
            err.println(
                    "porelo-mcp: "
                            + task
                            + ": the socket "
                            + socket
                            + " cannot be bound: "
                            + ex.getMessage());
            return REFUSED;
        }
        bound.set(server);
        if (stopped.get()) {
            // Stopped while binding: no ready, and the path is removed.
            server.close();
            return STOPPED;
        }
        out.println("ready");
        out.flush();
        try {
            server.serve();
        } catch (IOException ex) {
            err.println("porelo-mcp: " + task + ": serving failed: " + ex.getMessage());
            return FAILED;
        } finally {
            // On this thread too, so the process cannot exit before the path is gone.
            server.close();
        }
        return stopped.get() ? STOPPED : FAILED;
    }

    /**
     * Whether the task's daemon socket signs planner requests for the task: it describes {@code
     * SignForPlanner} only when the task's signed project file lets the task reach the planner.
     */
    static boolean signsForPlanner(String description) {
        return VarlinkIdl.parse(description).methods().stream()
                .anyMatch(method -> method.name().equals(TaskSigner.NAME));
    }

    /**
     * The tools but {@code SignForPlanner}, which signs whatever bytes it is given and is this
     * program's own call: a marker that offers it is named and refused here too.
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
            SocketDaemon daemon,
            String task,
            LimitFactors limits,
            PrintStream err,
            Map<String, String> environment) {
        final TaskSigner signer = new TaskSigner(daemon, task);
        return new TaskTools(
                tools, daemon, PlannerClient.of(environment, limits, signer), signer, err);
    }

    /**
     * Says whether the daemon is reached: its version, then each method offered as a tool, one per
     * line.
     */
    static int check(
            List<String> args, PrintStream out, PrintStream err, Map<String, String> environment) {
        final Path socket;
        try {
            socket = personsSocket(args, environment);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return ex instanceof NoDaemonSocket ? NO_DAEMON : REFUSED;
        }
        final SocketDaemon daemon = new SocketDaemon(socket);
        final Object version;
        try {
            version = daemon.ask("org.varlink.service.GetInfo", Map.of()).get("version");
            if (!(version instanceof String named) || named.isBlank()) {
                err.println("porelo-mcp: GetInfo on " + socket + " named no version");
                return NO_DAEMON;
            }
        } catch (VarlinkException ex) {
            err.println(
                    "porelo-mcp: GetInfo on " + socket + " was not answered: " + ex.getMessage());
            return NO_DAEMON;
        }
        final List<Tool> tools;
        try {
            tools = toolsOf(daemon.describe(INTERFACE), err);
        } catch (VarlinkException ex) {
            err.println(
                    "porelo-mcp: GetInterfaceDescription of "
                            + INTERFACE
                            + " on "
                            + socket
                            + " was not answered: "
                            + ex.getMessage());
            return NO_DAEMON;
        } catch (IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: the description of "
                            + INTERFACE
                            + " on "
                            + socket
                            + " does not parse: "
                            + ex.getMessage());
            return NO_DAEMON;
        }
        out.println("porelo-mcp reaches porelod " + version + " at " + socket);
        for (final Tool tool : tools) {
            out.println(tool.name());
        }
        out.flush();
        return STOPPED;
    }

    /**
     * Serves a person's own MCP client over standard input and output, one JSON-RPC message per
     * line, with only the tools the daemon's sets allow; nothing but protocol goes to standard
     * output.
     */
    static int tasks(
            List<String> args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        final Path socket;
        try {
            socket = personsSocket(args, environment);
        } catch (StartRefused ex) {
            err.println("porelo-mcp: " + ex.getMessage());
            return ex instanceof NoDaemonSocket ? NO_DAEMON : REFUSED;
        }
        final SocketDaemon daemon = new SocketDaemon(socket);
        final List<Tool> tools;
        try {
            tools = toolsOf(daemon.describe(INTERFACE), err);
        } catch (VarlinkException | IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: the daemon at "
                            + socket
                            + " gave no interface: "
                            + ex.getMessage());
            return NO_DAEMON;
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
                return NO_DAEMON;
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
        final McpSession session = new McpSession(offered, daemon, version());
        try {
            StdioLines.serve(session, in, out);
        } catch (IOException ex) {
            err.println("porelo-mcp: standard input or output failed: " + ex.getMessage());
            return FAILED;
        }
        return STOPPED;
    }

    /** No socket is named and none can be derived: the daemon cannot be reached. */
    static final class NoDaemonSocket extends StartRefused {

        private static final long serialVersionUID = 1L;

        NoDaemonSocket(String message) {
            super(message);
        }
    }

    /** The person's own daemon socket: as given, or by default under {@code XDG_RUNTIME_DIR}. */
    static Path personsSocket(List<String> args, Map<String, String> environment)
            throws StartRefused {
        if (!args.isEmpty()) {
            return path(
                    "--daemon-socket",
                    options(args, Set.of("--daemon-socket")).get("--daemon-socket"));
        }
        final String runtime = environment.get("XDG_RUNTIME_DIR");
        if (runtime == null || runtime.isEmpty()) {
            throw new NoDaemonSocket(
                    "XDG_RUNTIME_DIR is unset or empty, so the daemon's socket is unknown;"
                            + " name it with --daemon-socket");
        }
        try {
            return Path.of(runtime, "porelo", "porelod.sock");
        } catch (java.nio.file.InvalidPathException ex) {
            throw new NoDaemonSocket("XDG_RUNTIME_DIR is no usable path: " + ex.getMessage());
        }
    }

    /** An option's value as a path, refused when it is none. */
    static Path path(String option, @Nullable String value) throws StartRefused {
        try {
            return Path.of(java.util.Objects.requireNonNull(value));
        } catch (java.nio.file.InvalidPathException ex) {
            throw new StartRefused(option + " is no usable path: " + ex.getReason());
        }
    }

    /**
     * Serves a person's own MCP client over standard input and output with the operations the
     * person's running planner marks for agents, each call sent as the planner's signed REST
     * request. A planner that is not running, or whose description does not parse, is named on
     * standard error, and the client is offered no tools.
     */
    static int planner(
            Arguments arguments,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment) {
        if (!arguments.rest().isEmpty()) {
            err.println("porelo-mcp: planner takes no argument but " + LimitFactors.OPTION);
            return REFUSED;
        }
        final PlannerClient client = PlannerClient.of(environment, arguments.limits());
        List<Tool> tools = List.of();
        Daemon daemon =
                (method, parameters) -> {
                    throw new VarlinkException("the planner offers no tools");
                };
        try {
            final OpenApiTools.Description description = OpenApiTools.of(client.openApi());
            tools = description.tools();
            daemon = new PlannerDaemon(client, description);
        } catch (Planner.Unavailable ex) {
            err.println("porelo-mcp: no tools offered: " + ex.reason() + ": " + ex.getMessage());
        } catch (IllegalArgumentException ex) {
            err.println(
                    "porelo-mcp: no tools offered: the planner's description is refused: "
                            + ex.getMessage());
        }
        err.flush();
        // The planner's "result" is its own, never a run's.
        final McpSession session = new McpSession(tools, daemon, version(), false);
        try {
            StdioLines.serve(session, in, out);
        } catch (IOException ex) {
            err.println("porelo-mcp: standard input or output failed: " + ex.getMessage());
            return FAILED;
        }
        return STOPPED;
    }

    /**
     * The tools of a description, which must be of {@value #INTERFACE}: another interface's methods
     * are not the daemon's tools, whatever they are called. Only a method marked {@code x-mcp:
     * true} is a tool, its marker line left out of its description; one with no marker or a
     * malformed one is no tool either, and is named on standard error.
     */
    static List<Tool> toolsOf(String description, PrintStream err) {
        final VarlinkInterface described = VarlinkIdl.parse(description);
        if (!described.name().equals(INTERFACE)) {
            throw new IllegalArgumentException(
                    "it describes " + described.name() + ", not " + INTERFACE);
        }
        final List<Tool> tools = new ArrayList<>();
        for (final Tool tool : Tool.of(described)) {
            final AgentMarker marker = AgentMarker.of(tool.description());
            switch (marker.kind()) {
                case MEANT ->
                        tools.add(
                                new Tool(
                                        tool.name(),
                                        tool.method(),
                                        marker.description(),
                                        tool.inputSchema(),
                                        tool.outputSchema()));
                case NOT_MEANT -> {
                    // Not meant for agents, by the daemon's own word: nothing to say.
                }
                case MISSING, MALFORMED ->
                        err.println("porelo-mcp: " + tool.name() + " is no tool: " + marker.why());
            }
        }
        err.flush();
        return List.copyOf(tools);
    }

    /** Reads {@code --name value} pairs, each of the given names exactly once. */
    static Map<String, String> options(List<String> given, Set<String> names) throws StartRefused {
        final Map<String, String> options = new HashMap<>();
        for (int i = 0; i < given.size(); i += 2) {
            final String name = given.get(i);
            if (!names.contains(name)) {
                throw new StartRefused("Unknown argument '" + name + "'");
            }
            if (i + 1 == given.size() || given.get(i + 1).isEmpty()) {
                throw new StartRefused(name + " needs a value");
            }
            if (options.put(name, given.get(i + 1)) != null) {
                throw new StartRefused(name + " is given twice");
            }
        }
        for (final String name : names) {
            if (!options.containsKey(name)) {
                throw new StartRefused(name + " is missing");
            }
        }
        return options;
    }

    /** This program's version, as the build wrote it. */
    static String version() {
        final Properties properties = new Properties();
        try (@Nullable InputStream in = Main.class.getResourceAsStream("porelo-mcp.properties")) {
            if (in == null) {
                throw new IllegalStateException("porelo-mcp.properties is not on the classpath");
            }
            properties.load(in);
        } catch (IOException ex) {
            throw new IllegalStateException("porelo-mcp.properties cannot be read", ex);
        }
        return properties.getProperty("version", "unknown");
    }
}
