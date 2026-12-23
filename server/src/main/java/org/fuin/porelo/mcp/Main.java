package org.fuin.porelo.mcp;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.telemetry.Telemetry;
import org.fuin.porelo.wire.LimitFactors;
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

    private Main() {}

    /**
     * Runs the command and exits with its code.
     *
     * @param args The arguments.
     */
    public static void main(String[] args) {
        // In a native image a virtual thread waiting on a socket can hang for good when the JDK's
        // poller starts meanwhile (oracle/graal#15051); pollers on ordinary threads do not. Goes
        // with a GraalVM that has it repaired.
        if (System.getProperty("jdk.pollerMode") == null) {
            System.setProperty("jdk.pollerMode", "1");
        }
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
        return run(args, in, out, err, environment, Telemetry::service);
    }

    /** Opens what records the tool calls and the lines, as {@link Telemetry#service} does. */
    @FunctionalInterface
    interface Opening {
        Telemetry open(
                String name, String version, Map<String, String> environment, PrintStream lines);
    }

    /**
     * Runs the command, recording to what is opened once its arguments are taken.
     *
     * @param args The arguments.
     * @param in Standard input.
     * @param out Standard output.
     * @param err Standard error.
     * @param environment The environment, the telemetry's settings among it.
     * @param opening Opens the telemetry.
     * @return The exit code.
     */
    static int run(
            String[] args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Map<String, String> environment,
            Opening opening) {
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
        if (mode.equals("--check")) {
            return CheckCommand.run(arguments.rest(), out, err, environment);
        }
        // Closed on every way out, within its own bound.
        try (Telemetry telemetry =
                opening.open("porelo-mcp", Commands.version(), environment, err)) {
            return switch (mode) {
                case "tasks" -> TasksCommand.run(arguments.rest(), in, out, environment, telemetry);
                case "planner" -> PlannerCommand.run(arguments, in, out, environment, telemetry);
                default -> ServeCommand.run(arguments, in, out, environment, telemetry);
            };
        }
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
}
