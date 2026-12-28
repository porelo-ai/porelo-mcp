package org.fuin.porelo.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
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
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The daemon on its Unix socket, a connection per call, so a daemon restarted between two calls is
 * reached again and a cancel closes exactly its own call. Where a call goes is what the daemon's
 * description says.
 */
public final class SocketDaemon implements Daemon {

    /**
     * How long a call may take, porelo-mcp's own questions among them, and how long a stream's
     * first answer may, before the services factor.
     */
    static final Duration ASK = Duration.ofSeconds(30);

    /**
     * How long a call may take that runs a program, or keeps a task's picture, before the larger of
     * the services and the machines factor.
     */
    private static final Duration WORK = Duration.ofSeconds(60);

    /** The calls {@link #WORK} bounds. */
    private static final Set<String> WORKING =
            Set.of("Stop", "Show", "WorkHeld", "Pending", "Review", "ReviewPage");

    /** The one call that takes as long as it takes, once porelod is shown to take calls. */
    private static final String START = "Start";

    private static final String JSON = "application/json";

    private static final String EVENTS = "text/event-stream";

    private final Path socket;

    private final LimitFactors limits;

    private final Tracing tracing;

    private final DaemonGuard guard;

    private volatile Map<String, OpenApiTools.Route> routes = Map.of();

    /** The names of the refusals the description names. */
    private volatile Set<String> refusals = Set.of();

    /**
     * Names the socket, each call tried once; nothing is connected yet.
     *
     * @param socket The daemon's socket.
     * @param limits The factors the limits follow.
     */
    public SocketDaemon(Path socket, LimitFactors limits) {
        this(socket, limits, Tracing.NONE, DaemonGuard.once(socket.toString(), limits));
    }

    /**
     * Names the socket, each call of a tool recorded, and each call that never left tried again.
     *
     * @param socket The daemon's socket.
     * @param limits The factors the limits follow.
     * @param tracing Records the calls and gives each its trace.
     * @param lines Where failed tries are said.
     */
    SocketDaemon(Path socket, LimitFactors limits, Tracing tracing, Lines lines) {
        this(socket, limits, tracing, DaemonGuard.trying(socket.toString(), limits, lines));
    }

    private SocketDaemon(Path socket, LimitFactors limits, Tracing tracing, DaemonGuard guard) {
        this.socket = socket;
        this.limits = limits;
        this.tracing = tracing;
        this.guard = guard;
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
                        "openapi",
                        new PlainRequest(
                                "GET", "/openapi", List.of(new Header("Accept", JSON)), null),
                        asking(),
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
     * Calls a method once and waits for its answer within the call's limit; a start waits as long
     * as it takes, once the daemon is shown to take calls.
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
                final PlainRequest request = request(route, parameters, JSON, sent.headers());
                if (method.equals(START)) {
                    return reply(started(route, request, cancellation));
                }
                return reply(once(method, request, limit(method), cancellation));
            } catch (CallFailed ex) {
                sent.failed(ErrorNames.ofDaemon(ex, refusals));
                throw ex;
            }
        }
    }

    /**
     * Asks the daemon a question of porelo-mcp's own, which it answers at once, waiting at most 30
     * seconds times the services factor.
     *
     * @param method The call's name.
     * @param parameters The parameters.
     * @return The reply.
     * @throws CallFailed As {@link #call}, and when no reply came in time.
     */
    public Map<String, Object> ask(String method, Map<String, Object> parameters) {
        return ask(method, parameters, new Cancellation());
    }

    /** Asks as {@link #ask(String, Map)} does, ended when cancelled. */
    Map<String, Object> ask(
            String method, Map<String, Object> parameters, Cancellation cancellation) {
        return reply(
                once(
                        method,
                        request(route(method), parameters, JSON, List.of()),
                        asking(),
                        cancellation));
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
            try (DaemonGuard.Admission admission = guard.admit()) {
                if (method.equals(START)) {
                    takesCalls(route, admission, cancellation);
                }
                final Duration limit = asking();
                final PlainRequest request = request(route, parameters, EVENTS, sent.headers());
                try {
                    return admission.tried(
                            method,
                            limit,
                            cancellation,
                            left -> {
                                final FirstAnswer first = new FirstAnswer();
                                if (method.equals(START)) {
                                    first.came();
                                }
                                return streamed(
                                        request, left, each, cancellation, first, admission);
                            });
                } catch (CallFailedException ex) {
                    throw broken(route.path(), limit, ex, ex.written());
                }
            } catch (CallFailed ex) {
                sent.failed(ErrorNames.ofDaemon(ex, refusals));
                throw ex;
            }
        }
    }

    /** How long a question the daemon answers at once may take. */
    private Duration asking() {
        return limits.services(ASK);
    }

    /** How long a call answered once may take; one the contract gains gets the shorter limit. */
    private Duration limit(String method) {
        if (!WORKING.contains(method)) {
            return asking();
        }
        final Duration services = limits.services(WORK);
        final Duration machines = limits.machines(WORK);
        return services.compareTo(machines) > 0 ? services : machines;
    }

    /**
     * Has the daemon answer {@code Info} before a start is sent to it, whatever the answer. That a
     * connect and a write succeed shows nothing: the kernel takes both for a daemon that hangs.
     */
    private void takesCalls(
            OpenApiTools.Route start, DaemonGuard.Admission admission, Cancellation cancellation) {
        final PlainRequest info = request(route(OpenApiTools.INFO), Map.of(), JSON, List.of());
        final Duration limit = asking();
        try {
            admission.tried(
                    OpenApiTools.INFO,
                    limit,
                    cancellation,
                    left -> plain(info, Limits.within(left), left, cancellation));
            admission.answered();
        } catch (CallFailedException ex) {
            throw broken(start.path(), limit, ex, false);
        }
    }

    /** The span of a tool's call; the signing of a request is part of that request. */
    private Tracing.Outgoing sent(String method, OpenApiTools.Route route) {
        return method.equals(TaskSigner.NAME) ? Tracing.none() : tracing.toDaemon(route.path());
    }

    /** One try of a stream, to its end. */
    private Map<String, Object> streamed(
            PlainRequest request,
            Duration limit,
            Consumer<Map<String, Object>> each,
            Cancellation cancellation,
            FirstAnswer first,
            DaemonGuard.Admission admission)
            throws CallFailedException {
        final AtomicReference<Map<String, Object>> last = new AtomicReference<>(Map.of());
        try (HttpClient client = client(limit)) {
            // The library's own limit for an answer holds for each, and would end a quiet stream.
            first.within(limit, client::close);
            // A cancel closes the connection, which ends a read that waits for the next change.
            cancellation.onCancel(client::close);
            final PlainAnswer instead =
                    client.plainStream(
                            request,
                            Limits.none(),
                            event -> {
                                if (!first.came() || cancellation.cancelled()) {
                                    return false;
                                }
                                admission.answered();
                                final Map<String, Object> reply = reply(event);
                                last.set(reply);
                                each.accept(reply);
                                return true;
                            });
            if (instead != null) {
                admission.answered();
                final Map<String, Object> reply = reply(instead);
                each.accept(reply);
                return reply;
            }
            if (first.late()) {
                throw late(true, null);
            }
        } catch (CallFailedException ex) {
            throw first.late() ? late(ex.written(), ex) : ex;
        } finally {
            first.came();
        }
        return Objects.requireNonNull(last.get());
    }

    /** A stream whose first answer did not come in time, told as any call out of its time. */
    private static CallFailedException late(boolean written, @Nullable Throwable cause) {
        return new CallFailedException(
                CallFailedException.Why.WHOLE_DEADLINE,
                written,
                null,
                "No first answer within the limit",
                cause);
    }

    /**
     * The wait for a stream's first answer, which ends by that answer or, once its limit is over,
     * by the closing of the connection; whichever comes first counts.
     */
    private static final class FirstAnswer {

        private enum State {
            WAITING,
            CAME,
            LATE
        }

        private final AtomicReference<State> state = new AtomicReference<>(State.WAITING);

        private volatile @Nullable Thread timer;

        /** Starts the wait, unless nothing is waited for any more. */
        void within(Duration limit, Runnable onLate) {
            if (state.get() != State.WAITING) {
                return;
            }
            timer =
                    Thread.ofVirtual()
                            .name("mcp-first-answer")
                            .start(
                                    () -> {
                                        try {
                                            Thread.sleep(limit);
                                        } catch (InterruptedException ex) {
                                            return;
                                        }
                                        if (state.compareAndSet(State.WAITING, State.LATE)) {
                                            onLate.run();
                                        }
                                    });
        }

        /** Ends the wait; {@code false} when its limit was over before. */
        boolean came() {
            final Thread waiting = timer;
            if (state.compareAndSet(State.WAITING, State.CAME) && waiting != null) {
                waiting.interrupt();
            }
            return state.get() == State.CAME;
        }

        boolean late() {
            return state.get() == State.LATE;
        }
    }

    private HttpClient client(Duration connect) {
        // No check of the socket's owner: porelod or the person names the socket.
        return HttpClient.of(new HttpClient.Settings(socket, connect, null));
    }

    private PlainAnswer once(
            String name, PlainRequest request, Duration limit, Cancellation cancellation) {
        try (DaemonGuard.Admission admission = guard.admit()) {
            final PlainAnswer answer =
                    admission.tried(
                            name,
                            limit,
                            cancellation,
                            left -> plain(request, Limits.within(left), left, cancellation));
            admission.answered();
            return answer;
        } catch (CallFailedException ex) {
            throw broken(request.target(), limit, ex, ex.written());
        }
    }

    /** Sends a start, whose answer may take as long as it takes. */
    private PlainAnswer started(
            OpenApiTools.Route route, PlainRequest request, Cancellation cancellation) {
        final Duration connect = asking();
        try (DaemonGuard.Admission admission = guard.admit()) {
            takesCalls(route, admission, cancellation);
            return admission.tried(
                    START,
                    connect,
                    cancellation,
                    left -> plain(request, Limits.none(), left, cancellation));
        } catch (CallFailedException ex) {
            throw broken(request.target(), connect, ex, ex.written());
        }
    }

    private PlainAnswer plain(
            PlainRequest request, Limits limits, Duration connect, Cancellation cancellation)
            throws CallFailedException {
        try (HttpClient client = client(connect)) {
            cancellation.onCancel(client::close);
            return client.plain(request, limits);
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

    /**
     * A call without a whole answer.
     *
     * @param limit What it had, named when that was over.
     * @param sent Whether the call itself may have run.
     */
    private CallFailed broken(String target, Duration limit, CallFailedException ex, boolean sent) {
        if (ex.why() == CallFailedException.Why.WHOLE_DEADLINE
                || (ex.why() == CallFailedException.Why.NOT_CONNECTED
                        && ex.getCause() instanceof TimeoutException)) {
            return unanswered(target, limit, sent, ex);
        }
        return new CallFailed(
                "The daemon at "
                        + socket
                        + " gave no whole answer to "
                        + target
                        + ": "
                        + ex.why()
                        + ran(sent),
                ex);
    }

    private CallFailed unanswered(
            String target, Duration limit, boolean sent, CallFailedException ex) {
        return new CallFailed(
                "porelod did not answer within "
                        + DaemonGuard.seconds(limit)
                        + " seconds at "
                        + socket
                        + " to "
                        + target
                        + ran(sent),
                ex);
    }

    private static String ran(boolean sent) {
        return sent ? "; the call was sent, so it may have run" : "; the call was not sent";
    }
}
