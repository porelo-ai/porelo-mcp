package org.fuin.porelo.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.JsonException;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.HttpClient;
import org.fuin.porelo.contracts.http.HttpClient.Header;
import org.fuin.porelo.contracts.http.HttpClient.PlainAnswer;
import org.fuin.porelo.contracts.http.HttpClient.PlainEvent;
import org.fuin.porelo.contracts.http.HttpClient.PlainRequest;
import org.fuin.porelo.contracts.http.Limits;

/**
 * The daemon on its Unix socket, a connection per call, so a daemon restarted between two calls is
 * reached again and a cancel closes exactly its own call. Where a call goes is what the daemon's
 * description says.
 */
public final class SocketDaemon implements Daemon {

    /** How long a connect and a question of porelo-mcp's own may take. */
    static final Duration ASK = Duration.ofSeconds(30);

    private static final String JSON = "application/json";

    private static final String EVENTS = "text/event-stream";

    private final Path socket;

    private final Tracing tracing;

    private volatile Map<String, OpenApiTools.Route> routes = Map.of();

    /** The names of the refusals the description names. */
    private volatile Set<String> refusals = Set.of();

    /**
     * Names the socket; nothing is connected yet.
     *
     * @param socket The daemon's socket.
     */
    public SocketDaemon(Path socket) {
        this(socket, Tracing.NONE);
    }

    /**
     * Names the socket, each call of a tool recorded.
     *
     * @param socket The daemon's socket.
     * @param tracing Records the calls and gives each its trace.
     */
    SocketDaemon(Path socket, Tracing tracing) {
        this.socket = socket;
        this.tracing = tracing;
    }

    /** The daemon's socket. */
    public Path socket() {
        return socket;
    }

    /**
     * Reads the daemon's description, by which every later call finds its way.
     *
     * @param err Where an operation that is no tool against its marker is named.
     * @return The description.
     * @throws CallFailed When the daemon cannot be reached or does not answer it.
     * @throws IllegalArgumentException When what it answers is no description of porelod's.
     */
    OpenApiTools.DaemonDescription describe(Lines err) {
        final PlainAnswer answer =
                once(
                        new PlainRequest(
                                "GET", "/openapi", List.of(new Header("Accept", JSON)), null),
                        Limits.within(ASK),
                        new Cancellation());
        if (answer.status() != 200) {
            throw new CallFailed(
                    "GET /openapi on " + socket + " was answered with " + answer.status());
        }
        final OpenApiTools.DaemonDescription described =
                OpenApiTools.ofDaemon(new String(answer.body(), StandardCharsets.UTF_8), err);
        routes = described.routes();
        refusals = described.errors().keySet();
        return described;
    }

    /**
     * Calls a method once and waits as long as the daemon works on it: only the daemon knows how
     * long a start or a stop may rightly take, and bounds it.
     */
    @Override
    public Map<String, Object> call(String method, Map<String, Object> parameters) {
        return call(method, parameters, new Cancellation());
    }

    @Override
    public Map<String, Object> call(
            String method, Map<String, Object> parameters, Cancellation cancellation) {
        final OpenApiTools.Route route = route(method);
        try (Tracing.Outgoing sent = sent(method, route)) {
            try {
                return reply(
                        once(
                                request(route, parameters, JSON, sent.headers()),
                                Limits.none(),
                                cancellation));
            } catch (CallFailed ex) {
                sent.failed(ErrorNames.ofDaemon(ex, refusals));
                throw ex;
            }
        }
    }

    /**
     * Asks the daemon a question of porelo-mcp's own, which it answers at once, waiting at most 30
     * seconds.
     *
     * @param method The call's name.
     * @param parameters The parameters.
     * @return The reply.
     * @throws CallFailed As {@link #call}, and when no reply came in time.
     */
    public Map<String, Object> ask(String method, Map<String, Object> parameters) {
        return reply(
                once(
                        request(route(method), parameters, JSON, List.of()),
                        Limits.within(ASK),
                        new Cancellation()));
    }

    @Override
    public Map<String, Object> stream(
            String method,
            Map<String, Object> parameters,
            Consumer<Map<String, Object>> each,
            Cancellation cancellation) {
        final OpenApiTools.Route route = route(method);
        if (!route.streams()) {
            final Map<String, Object> reply = call(method, parameters, cancellation);
            each.accept(reply);
            return reply;
        }
        try (Tracing.Outgoing sent = sent(method, route)) {
            try {
                return streamed(route, parameters, sent.headers(), each, cancellation);
            } catch (CallFailed ex) {
                sent.failed(ErrorNames.ofDaemon(ex, refusals));
                throw ex;
            }
        }
    }

    /** The span of a tool's call; the signing of a request is part of that request. */
    private Tracing.Outgoing sent(String method, OpenApiTools.Route route) {
        return method.equals(TaskSigner.NAME) ? Tracing.none() : tracing.toDaemon(route.path());
    }

    private Map<String, Object> streamed(
            OpenApiTools.Route route,
            Map<String, Object> parameters,
            List<Header> trace,
            Consumer<Map<String, Object>> each,
            Cancellation cancellation) {
        final AtomicReference<Map<String, Object>> last = new AtomicReference<>(Map.of());
        try (HttpClient client = client()) {
            // A cancel closes the connection, which ends a read that waits for the next change.
            cancellation.onCancel(client::close);
            final PlainAnswer instead =
                    client.plainStream(
                            request(route, parameters, EVENTS, trace),
                            Limits.none(),
                            event -> {
                                if (cancellation.cancelled()) {
                                    return false;
                                }
                                final Map<String, Object> reply = reply(event);
                                last.set(reply);
                                each.accept(reply);
                                return true;
                            });
            if (instead != null) {
                final Map<String, Object> reply = reply(instead);
                each.accept(reply);
                return reply;
            }
        } catch (CallFailedException ex) {
            throw broken(route.path(), ex);
        }
        return Objects.requireNonNull(last.get());
    }

    private HttpClient client() {
        // No check of the socket's owner: porelod or the person names the socket.
        return HttpClient.of(new HttpClient.Settings(socket, ASK, null));
    }

    private PlainAnswer once(PlainRequest request, Limits limits, Cancellation cancellation) {
        try (HttpClient client = client()) {
            cancellation.onCancel(client::close);
            return client.plain(request, limits);
        } catch (CallFailedException ex) {
            throw broken(request.target(), ex);
        }
    }

    /** Where a call goes; one the description lacks is refused as the daemon refuses it. */
    private OpenApiTools.Route route(String method) {
        final OpenApiTools.Route route = routes.get(method);
        if (route == null) {
            throw new CallFailed("MethodNotFound", Map.of("method", method));
        }
        return route;
    }

    private static PlainRequest request(
            OpenApiTools.Route route,
            Map<String, Object> parameters,
            String accept,
            List<Header> trace) {
        final List<Header> headers = new ArrayList<>(trace);
        headers.add(new Header("Accept", accept));
        headers.add(new Header("Content-Type", JSON));
        return new PlainRequest(
                "POST",
                route.path(),
                List.copyOf(headers),
                Json.write(parameters).getBytes(StandardCharsets.UTF_8));
    }

    /** The reply of an answer, or the refusal it is. */
    private Map<String, Object> reply(PlainAnswer answer) {
        final Map<String, Object> body =
                document(new String(answer.body(), StandardCharsets.UTF_8));
        if (answer.status() == 200) {
            return body;
        }
        throw refusal(body);
    }

    private Map<String, Object> reply(PlainEvent event) {
        final Map<String, Object> body = document(event.data());
        return switch (event.name()) {
            case "more", "last" -> body;
            case "error" -> throw refusal(body);
            default -> throw unreadable("an event of no name it has");
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> document(String text) {
        final Object parsed;
        try {
            parsed = Json.parseDecimals(text);
        } catch (JsonException ex) {
            throw unreadable("no JSON");
        }
        if (parsed instanceof Map<?, ?> body) {
            return (Map<String, Object>) body;
        }
        throw unreadable("no JSON object");
    }

    @SuppressWarnings("unchecked")
    private CallFailed refusal(Map<String, Object> body) {
        final Object parameters = body.getOrDefault("parameters", Map.of());
        if (body.get("error") instanceof String name
                && !name.isBlank()
                && parameters instanceof Map<?, ?> with) {
            return new CallFailed(name, (Map<String, Object>) with);
        }
        return unreadable("an error without its name");
    }

    /** An answer the contract does not know; what it holds is never quoted. */
    private CallFailed unreadable(String what) {
        return new CallFailed(
                "The daemon at " + socket + " answered " + what + "; the call may have run");
    }

    private CallFailed broken(String target, CallFailedException ex) {
        return new CallFailed(
                "The daemon at "
                        + socket
                        + " gave no whole answer to "
                        + target
                        + ": "
                        + ex.why()
                        + (ex.written()
                                ? "; the call was sent, so it may have run"
                                : "; nothing was sent"),
                ex);
    }
}
