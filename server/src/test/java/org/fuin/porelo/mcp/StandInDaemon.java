package org.fuin.porelo.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.http.standin.Answering;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.contracts.http.standin.Received;
import org.fuin.porelo.wire.LimitFactors;

/** The daemon for the tests: porelo-contracts' stand-in with the daemon's own document. */
final class StandInDaemon implements AutoCloseable {

    /** One call of the daemon; a {@link CallFailed} with a refusal is answered as that error. */
    @FunctionalInterface
    interface Method {
        void call(Map<String, Object> parameters, Replies replies) throws IOException;
    }

    /** What a call answers, once or as a stream, as its caller asked. */
    static final class Replies {

        private final Received received;
        private final Answering answering;

        private Replies(Received received, Answering answering) {
            this.received = received;
            this.answering = answering;
        }

        boolean streaming() {
            return "text/event-stream".equals(received.header("Accept"));
        }

        void more(Map<String, Object> reply) throws IOException {
            answering.more(reply);
        }

        void last(Map<String, Object> reply) throws IOException {
            if (streaming()) {
                answering.last(reply);
            } else {
                answering.document(reply);
            }
        }

        /** Sends nothing further and returns once the caller closed its connection. */
        void awaitGone() {
            answering.nothing();
        }

        /** Answers 200 with a text that need not be JSON. */
        void text(String text) throws IOException {
            answering.raw(200, List.of(), text.getBytes(StandardCharsets.UTF_8));
        }

        /** Begins the stream and closes the connection within its first event. */
        void breakOffInFirstEvent() throws IOException {
            answering.breakOffInEvent("more", "{\"tasks\":[]}", 3);
        }

        /** Closes the connection with the answer or the stream unfinished. */
        void breakOff() {
            answering.breakOff();
        }
    }

    /** The calls a socket has only where a task may reach the planner. */
    static final Set<String> OF_THE_PLANNER = Set.of(TaskSigner.NAME, PlannerGrant.NAME);

    /** The daemon's document on a socket that signs for no service, the person's own among them. */
    static String document() throws IOException {
        return only((id, operation) -> !OF_THE_PLANNER.contains(id));
    }

    /** The document on a task's socket whose project names a service under {@code signed}. */
    static String signing() throws IOException {
        return whole("daemon-task.json");
    }

    /**
     * The document on a task's socket whose project lists a service under {@code signed} and has no
     * {@code mcp} section: no call but {@code SignFor} and {@code ToolsGranted}, every schema kept.
     */
    static String signForAlone() throws IOException {
        return only(
                "daemon-task.json",
                (id, operation) ->
                        OF_THE_PLANNER.contains(id)
                                || Set.of(OpenApiTools.INFO, "getDescription").contains(id));
    }

    /**
     * The document with the named calls marked for agents, whatever the contract says of them: for
     * tests of the protocol, which need a streaming or writing tool, not of the markers.
     */
    static String meant(String... names) throws IOException {
        final Set<String> wanted = Set.of(names);
        final Set<String> found = new java.util.HashSet<>();
        final String document =
                only(
                        (id, operation) -> {
                            if (wanted.contains(id)) {
                                operation.put("x-mcp", true);
                                found.add(id);
                            }
                            return !OF_THE_PLANNER.contains(id);
                        });
        if (!found.equals(wanted)) {
            throw new IllegalArgumentException("The contract has not all of " + wanted);
        }
        return document;
    }

    /** The calls a document marks for agents, read from the document alone. */
    static List<String> meantIn(String document) {
        return idsIn(document, operation -> Boolean.TRUE.equals(operation.get("x-mcp")));
    }

    /** Every operation of a document, by the name it is called with. */
    static List<String> idsIn(
            String document, java.util.function.Predicate<Map<String, Object>> which) {
        final List<String> ids = new java.util.ArrayList<>();
        for (final Object path :
                object(object(Json.parseDecimals(document)).get("paths")).values()) {
            for (final Object each : object(path).values()) {
                final Map<String, Object> operation = object(each);
                if (which.test(operation)) {
                    ids.add((String) operation.get("operationId"));
                }
            }
        }
        return ids;
    }

    /** A document's operations a test keeps, which may change each. */
    static String only(BiPredicate<String, Map<String, Object>> keep) throws IOException {
        return only("daemon.json", keep);
    }

    /** A task's document without its question for the grant, as a porelod before it serves it. */
    static String signingWithoutTheGrant() throws IOException {
        return only("daemon-task.json", (id, operation) -> !id.equals(PlannerGrant.NAME));
    }

    private static String only(String name, BiPredicate<String, Map<String, Object>> keep)
            throws IOException {
        final Map<String, Object> document = object(Json.parseDecimals(whole(name)));
        object(document.get("paths"))
                .values()
                .removeIf(
                        path ->
                                object(path).values().stream()
                                        .map(StandInDaemon::object)
                                        .noneMatch(
                                                each ->
                                                        keep.test(
                                                                (String) each.get("operationId"),
                                                                each)));
        return Json.write(document);
    }

    /** {@code ToolsGranted} for a grant that allows what the given test allows, by its name. */
    static Method granting(java.util.function.Predicate<String> allowed) {
        return (parameters, replies) ->
                replies.last(
                        Map.of(
                                "granted",
                                ((List<?>) parameters.get("operations"))
                                        .stream()
                                                .map(StandInDaemon::object)
                                                .filter(
                                                        each ->
                                                                allowed.test(
                                                                        (String) each.get("name")))
                                                .map(
                                                        each ->
                                                                Map.of(
                                                                        "name",
                                                                        each.get("name"),
                                                                        "kind",
                                                                        each.get("kind")))
                                                .toList()));
    }

    /** A document as porelo-mcp reads it. */
    static OpenApiTools.DaemonDescription read(String document) {
        return OpenApiTools.ofDaemon(document, Lines.printed(System.err));
    }

    /**
     * Every call of the daemon as a tool, whatever its marker: for tests of the protocol, which
     * call what they need.
     */
    static List<Tool> tools() throws IOException {
        return read(only(
                        (id, operation) -> {
                            operation.put("x-mcp", true);
                            return !OF_THE_PLANNER.contains(id);
                        }))
                .tools();
    }

    private static String whole(String name) throws IOException {
        try (var in = StandInDaemon.class.getResourceAsStream("/porelo-contracts/" + name)) {
            if (in == null) {
                throw new IllegalStateException("The daemon's document is not on the class path");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    /** The calls the stand-in received, as name and parameters. */
    final List<Map.Entry<String, Map<String, Object>>> calls = new CopyOnWriteArrayList<>();

    /** The same calls and {@code Info}, each with its request, headers among it. */
    final List<Map.Entry<String, Received>> received = new CopyOnWriteArrayList<>();

    private final HttpStandIn server;

    /** Serves a document, with what answers each call by its name. */
    StandInDaemon(Path directory, String document, Map<String, Method> methods) throws IOException {
        this(directory, document, "9.9.9-standin", methods);
    }

    /** Serves a document, its {@code Info} naming a version. */
    StandInDaemon(Path directory, String document, String version, Map<String, Method> methods)
            throws IOException {
        server = HttpStandIn.at(directory.resolve("daemon.sock")).describing(document);
        final Map<String, OpenApiTools.Route> routes = routes(document);
        on(
                routes,
                OpenApiTools.INFO,
                (parameters, replies) -> replies.last(Map.of("version", version)));
        methods.forEach((name, method) -> on(routes, name, counted(name, method)));
    }

    private static Map<String, OpenApiTools.Route> routes(String document) {
        try {
            return read(document).routes();
        } catch (IllegalArgumentException ex) {
            // A test serves what is no description; then there is nothing to call.
            return Map.of();
        }
    }

    private Method counted(String name, Method method) {
        return (parameters, replies) -> {
            calls.add(Map.entry(name, parameters));
            method.call(parameters, replies);
        };
    }

    private void on(Map<String, OpenApiTools.Route> routes, String name, Method method) {
        final OpenApiTools.Route route = routes.get(name);
        if (route == null) {
            return;
        }
        server.on(
                "POST",
                route.path(),
                (request, answering) -> {
                    received.add(Map.entry(name, request));
                    try {
                        method.call(
                                object(
                                        Json.parseDecimals(
                                                new String(
                                                        request.body(), StandardCharsets.UTF_8))),
                                new Replies(request, answering));
                    } catch (CallFailed ex) {
                        final String refusal = ex.refusal();
                        final Map<String, Object> parameters = ex.parameters();
                        if (refusal == null || parameters == null) {
                            throw ex;
                        }
                        answering.error(refusal, 409, parameters);
                    }
                });
    }

    /** The daemon as porelo-mcp reaches it, its description read. */
    SocketDaemon reached() {
        return reached(Tracing.NONE);
    }

    /** The same, its calls recorded. */
    SocketDaemon reached(Tracing tracing) {
        return reached(LimitFactors.DEFAULT, tracing);
    }

    /** The same, its limits times the given factors. */
    SocketDaemon reached(LimitFactors limits) {
        return reached(limits, Tracing.NONE);
    }

    /** The same, its calls recorded and its limits times the given factors. */
    SocketDaemon reached(LimitFactors limits, Tracing tracing) {
        final SocketDaemon daemon =
                new SocketDaemon(socket(), limits, tracing, Lines.printed(System.err));
        daemon.describe(Lines.printed(System.err));
        return daemon;
    }

    Path socket() {
        return server.socket();
    }

    @Override
    public void close() {
        server.close();
    }
}
