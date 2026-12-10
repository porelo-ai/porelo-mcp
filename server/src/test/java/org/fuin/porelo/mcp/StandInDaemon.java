package org.fuin.porelo.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.fuin.porelo.wire.varlink.Allowed;
import org.fuin.porelo.wire.varlink.VarlinkServer;

/** A daemon for the tests: a real Varlink server on a Unix socket, serving a given description. */
final class StandInDaemon implements AutoCloseable {

    /**
     * The real interface as porelo describes it on a socket that signs for no service: the person's
     * own, or a task's whose project names none under {@code signed}.
     */
    static String tasks1() throws IOException {
        final String whole = tasks1Signing();
        final int method = whole.indexOf("\nmethod " + TaskSigner.NAME + "(");
        if (method < 0) {
            throw new IllegalStateException("Tasks1 declares no " + TaskSigner.NAME);
        }
        int start = method;
        while (start > 0 && whole.startsWith("\n#", whole.lastIndexOf('\n', start - 1))) {
            start = whole.lastIndexOf('\n', start - 1);
        }
        final int end = whole.indexOf('\n', method + 1);
        return whole.substring(0, start) + (end < 0 ? "" : whole.substring(end + 1));
    }

    /**
     * The real interface, as porelo served it at the commit named beside it, on a task's socket
     * whose project names a service under {@code signed}.
     */
    static String tasks1Signing() throws IOException {
        try (var in =
                StandInDaemon.class.getResourceAsStream(
                        "/varlink/org.fuin.porelo.Tasks1.varlink")) {
            if (in == null) {
                throw new IllegalStateException(
                        "The Tasks1 interface is not among the test resources");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * The real interface as porelo describes it on a task's socket whose project lists a service
     * under {@code signed} and has no {@code mcp} section: every method but {@code SignFor} left
     * out with its comment, every type and error kept.
     */
    static String tasks1SignForAlone() throws IOException {
        final String whole = tasks1Signing();
        final StringBuilder kept = new StringBuilder();
        int at = 0;
        while (true) {
            final int method = whole.indexOf("\nmethod ", at);
            if (method < 0) {
                kept.append(whole, at, whole.length());
                return kept.toString();
            }
            int start = method;
            while (start > 0 && whole.startsWith("\n#", whole.lastIndexOf('\n', start - 1))) {
                start = whole.lastIndexOf('\n', start - 1);
            }
            final int end = endOfMethod(whole, method + 1);
            final boolean signFor = whole.startsWith("method " + TaskSigner.NAME + "(", method + 1);
            kept.append(whole, at, signFor ? end : start);
            at = end;
        }
    }

    /**
     * Where a method's declaration ends: after its parameters and, when it has them, its replies.
     */
    private static int endOfMethod(String text, int from) {
        int at = closing(text, text.indexOf('(', from));
        int next = at;
        while (next < text.length() && Character.isWhitespace(text.charAt(next))) {
            next++;
        }
        if (text.startsWith("->", next)) {
            at = closing(text, text.indexOf('(', next));
        }
        final int line = text.indexOf('\n', at);
        return line < 0 ? text.length() : line;
    }

    /** The index just after the parenthesis that closes the one at {@code open}. */
    private static int closing(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            if (text.charAt(i) == '(') {
                depth++;
            } else if (text.charAt(i) == ')' && --depth == 0) {
                return i + 1;
            }
        }
        throw new IllegalStateException("An unclosed parenthesis in Tasks1 at " + open);
    }

    /**
     * The pinned Tasks1 with the named methods marked for agents, whatever the pin says of them:
     * for tests of the protocol, which need a streaming or writing tool, not of the markers.
     */
    static String tasks1Meant(String... names) throws IOException {
        String text = tasks1();
        for (String name : names) {
            String method = "\nmethod " + name + "(";
            int at = text.indexOf(method);
            if (at < 0) {
                throw new IllegalArgumentException("Tasks1 declares no method " + name);
            }
            int lineStart = text.lastIndexOf('\n', at - 1) + 1;
            String above = text.substring(lineStart, at);
            text =
                    above.startsWith("# " + AgentMarker.WORD + ":")
                            ? text.substring(0, lineStart) + "# x-mcp: true" + text.substring(at)
                            : text.substring(0, at) + "\n# x-mcp: true" + text.substring(at);
        }
        return text;
    }

    /** The methods a description marks for agents, read from its text alone. */
    static List<String> meantIn(String description) {
        List<String> meant = new java.util.ArrayList<>();
        java.util.regex.Matcher marked =
                java.util.regex.Pattern.compile("\n# x-mcp: true\nmethod (\\w+)\\(")
                        .matcher(description);
        while (marked.find()) {
            meant.add(marked.group(1));
        }
        return meant;
    }

    /** The calls the stand-in received, as method and parameters. */
    final List<Map.Entry<String, Map<String, Object>>> calls = new CopyOnWriteArrayList<>();

    private final VarlinkServer server;
    private final Thread thread;
    private final Path socket;

    /** Serves a description, with handlers by method name without the interface. */
    StandInDaemon(Path directory, String description, Map<String, VarlinkServer.Method> methods) {
        this(directory, "org.fuin.porelo.Tasks1", description, "9.9.9-standin", methods);
    }

    /** Serves a description under an interface name, reporting a version. */
    StandInDaemon(
            Path directory,
            String interfaceName,
            String description,
            String version,
            Map<String, VarlinkServer.Method> methods) {
        socket = directory.resolve("daemon.sock");
        server =
                new VarlinkServer(socket, interfaceName)
                        .describedBy(description)
                        .reporting(version);
        for (Map.Entry<String, VarlinkServer.Method> method : methods.entrySet()) {
            final String name = method.getKey();
            final VarlinkServer.Method handler = method.getValue();
            // porelo-mcp runs under the account that owns the stand-in's socket, so every caller
            // here is its owner, whether the test plays the person's socket or a task's.
            server.method(
                    name,
                    Allowed.OWNER,
                    (caller, parameters, replies) -> {
                        calls.add(Map.entry("org.fuin.porelo.Tasks1." + name, parameters));
                        handler.call(caller, parameters, replies);
                    });
        }
        thread = new Thread(server, "stand-in daemon");
        thread.setDaemon(true);
        thread.start();
    }

    Path socket() {
        return socket;
    }

    @Override
    public void close() throws InterruptedException {
        server.close();
        thread.join(5_000);
    }
}
