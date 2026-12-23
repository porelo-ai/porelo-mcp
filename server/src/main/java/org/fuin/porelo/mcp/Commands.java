package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.fuin.porelo.telemetry.Telemetry;
import org.jspecify.annotations.Nullable;

/** What the commands share: the daemon's tools, the options and paths, and the version. */
final class Commands {

    private Commands() {}

    /** No socket is named and none can be derived: the daemon cannot be reached. */
    static final class NoDaemonSocket extends StartRefused {

        private static final long serialVersionUID = 1L;

        NoDaemonSocket(String message) {
            super(message);
        }
    }

    /** The lines of a program whose telemetry is open. */
    static Lines lines(Telemetry telemetry) {
        return Lines.of(telemetry.logger("porelo-mcp"));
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
        try (@Nullable InputStream in =
                Commands.class.getResourceAsStream("porelo-mcp.properties")) {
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
