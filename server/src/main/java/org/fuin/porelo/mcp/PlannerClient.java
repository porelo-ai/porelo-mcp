package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.HttpClient;
import org.fuin.porelo.contracts.http.HttpClient.Header;
import org.fuin.porelo.contracts.http.HttpClient.PlainAnswer;
import org.fuin.porelo.contracts.http.HttpClient.PlainRequest;
import org.fuin.porelo.contracts.http.Limits;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The planner of this account on this machine, reached over its sockets, which the planner's own
 * client finds and checks. A person's call goes to {@code planner.sock}, whose mode and folder are
 * the access, unsigned; a task's call goes to {@code tasks.sock} alone, signed by the task's key
 * over the planner's run read for each call. The sockets are found anew for every call, so a
 * planner started anew is reached at the next one.
 */
final class PlannerClient implements Planner {

    /** The longest wait a planner's {@code Retry-After} is believed to ask for, in seconds. */
    static final int MOST_RETRY_AFTER = 3600;

    /** How long one reading request may take, before the services factor. */
    static final Duration READ = Duration.ofSeconds(30);

    /**
     * How long one writing request may take, before the services factor: a board change over a
     * large board takes the planner minutes, and a write cut off has an unknown outcome. A file
     * takes as long either way, since the planner exchanges it with the forge meanwhile.
     */
    static final Duration WRITE = Duration.ofMinutes(10);

    /** The most bytes of one answer. */
    static final int MOST_ANSWER = 16 * 1024 * 1024;

    /** The most of a refused description's body its words show. */
    private static final int SHOWN = 512;

    private static final String JSON = "application/json";

    /** The field of a save's body that carries its caller's key, as the planner names it. */
    private static final String ANY = "*/*";

    private static final String REQUEST_KEY = "requestKey";

    /** What a call cancelled before its request was sent ends with. */
    static final String CANCELLED = "the call was cancelled before it was sent";

    private final Supplier<PlannerSockets> sockets;

    private final Connector connector;

    private final LimitFactors limits;

    private final Clock clock;

    private final @Nullable Signer signer;

    private final Tracing tracing;

    private final SecureRandom random = new SecureRandom();

    /** One socket of the planner. */
    @FunctionalInterface
    interface Socket {

        /**
         * One request and its answer, on a connection of its own.
         *
         * @param request The request.
         * @param limits How long and how much.
         * @return The planner's answer, whatever its status.
         * @throws CallFailedException When no whole answer came.
         */
        PlainAnswer call(PlainRequest request, Limits limits) throws CallFailedException;

        /**
         * One request whose body is read as it is sent, on a connection of its own.
         *
         * @param request The request, without a body.
         * @param length The body's bytes.
         * @param content The body.
         * @param limits How long, and how much of an answer.
         * @param cancellation Closes the connection when cancelled.
         * @return The planner's answer, whatever its status.
         * @throws CallFailedException When no whole answer came.
         * @throws IOException What the body's stream throws.
         */
        default PlainAnswer upload(
                PlainRequest request,
                long length,
                InputStream content,
                Limits limits,
                Cancellation cancellation)
                throws IOException {
            throw new UnsupportedOperationException("this socket takes no file");
        }

        /**
         * One request whose successful answer is handed on as it comes, on a connection of its own.
         *
         * @param request The request.
         * @param most The most bytes of a successful answer.
         * @param sink Takes a successful answer's body.
         * @param limits How long, and how much of any other answer.
         * @param cancellation Closes the connection when cancelled.
         * @return The answer, without a body when it was handed on.
         * @throws CallFailedException When no whole answer came.
         * @throws IOException What the sink throws.
         */
        default PlainAnswer download(
                PlainRequest request,
                long most,
                Sink sink,
                Limits limits,
                Cancellation cancellation)
                throws IOException {
            throw new UnsupportedOperationException("this socket gives no file");
        }
    }

    /** One connection per request; the socket's owner is checked where it is found. */
    private record Connected(Path path) implements Socket {

        @Override
        public PlainAnswer call(PlainRequest request, Limits limits) throws CallFailedException {
            try (HttpClient client = client(limits)) {
                return client.plain(request, limits);
            }
        }

        @Override
        public PlainAnswer upload(
                PlainRequest request,
                long length,
                InputStream content,
                Limits limits,
                Cancellation cancellation)
                throws IOException {
            try (HttpClient client = client(limits)) {
                cancellation.onCancel(client::close);
                return client.upload(request, new HttpClient.Upload(length, content), limits);
            }
        }

        @Override
        public PlainAnswer download(
                PlainRequest request,
                long most,
                Sink sink,
                Limits limits,
                Cancellation cancellation)
                throws IOException {
            try (HttpClient client = client(limits)) {
                cancellation.onCancel(client::close);
                return client.download(
                        request, most, (status, headers) -> sink.into(given(headers)), limits);
            }
        }

        private HttpClient client(Limits limits) {
            return HttpClient.of(
                    new HttpClient.Settings(
                            path, Objects.requireNonNullElse(limits.whole(), READ), null));
        }
    }

    /** Reaches a socket by its path. */
    @FunctionalInterface
    interface Connector {

        /**
         * The socket at a path.
         *
         * @param path The socket's path.
         * @return The socket.
         */
        Socket at(Path path);

        /** The socket itself. */
        Connector CLIENT = Connected::new;
    }

    /** Signs a task's request over the planner's run. */
    @FunctionalInterface
    interface Signer {

        /**
         * The headers that sign one request.
         *
         * @param request What is signed.
         * @param run The planner's run its eighth field binds.
         * @param cancellation Ends the signing when cancelled.
         * @return The headers, by name.
         * @throws Planner.Unavailable When the request cannot be signed.
         */
        Map<String, String> sign(
                PlannerSignature.Request request, byte[] run, Cancellation cancellation);
    }

    /**
     * Calls the planner the sockets lead to.
     *
     * @param sockets Finds the sockets, throwing {@link PlannerSockets.Unreachable} when it cannot.
     * @param connector Reaches a socket.
     * @param limits The factors the limits follow.
     * @param clock The clock a task's requests are signed by.
     * @param signer Signs a task's request, which then goes to the tasks' socket; {@code null} for
     *     the person's own calls on the planner's socket.
     */
    PlannerClient(
            Supplier<PlannerSockets> sockets,
            Connector connector,
            LimitFactors limits,
            Clock clock,
            @Nullable Signer signer) {
        this(sockets, connector, limits, clock, signer, Tracing.NONE);
    }

    /**
     * Calls the planner the sockets lead to, each request of a tool call recorded.
     *
     * @param sockets As above.
     * @param connector As above.
     * @param limits As above.
     * @param clock As above.
     * @param signer As above.
     * @param tracing Records the requests and gives each its trace.
     */
    PlannerClient(
            Supplier<PlannerSockets> sockets,
            Connector connector,
            LimitFactors limits,
            Clock clock,
            @Nullable Signer signer,
            Tracing tracing) {
        this.sockets = sockets;
        this.connector = connector;
        this.limits = limits;
        this.clock = clock;
        this.signer = signer;
        this.tracing = tracing;
    }

    /**
     * Calls the planner of this account as the person, on {@code planner.sock}.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @param tracing Records the requests.
     * @return The client.
     */
    static PlannerClient of(Map<String, String> environment, LimitFactors limits, Tracing tracing) {
        return new PlannerClient(
                () -> sockets(environment),
                Connector.CLIENT,
                limits,
                Clock.systemUTC(),
                null,
                tracing);
    }

    /**
     * Calls the planner of this account as a task, on {@code tasks.sock}, each request signed.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @param signer Signs each request.
     * @param tracing Records the requests.
     * @return The client.
     */
    static PlannerClient of(
            Map<String, String> environment, LimitFactors limits, Signer signer, Tracing tracing) {
        return new PlannerClient(
                () -> sockets(environment),
                Connector.CLIENT,
                limits,
                Clock.systemUTC(),
                signer,
                tracing);
    }

    /**
     * The sockets of this account's planner, under the runtime directory the environment names, or
     * {@code /run/user/<uid>} when it names none.
     */
    static PlannerSockets sockets(Map<String, String> environment) {
        final long own;
        try {
            own = SocketPlace.ownUid();
        } catch (IOException | RuntimeException ex) {
            throw new Unavailable(
                    Reason.SOCKET_REFUSED, "this account's uid is unknown: " + ex.getMessage(), ex);
        }
        final Path runtime;
        try {
            runtime = PlannerSockets.runtimeDirectory(environment, own);
        } catch (InvalidPathException ex) {
            throw new Unavailable(
                    Reason.SOCKET_REFUSED,
                    "XDG_RUNTIME_DIR is no usable path: " + ex.getReason(),
                    ex);
        }
        return PlannerSockets.find(runtime, own);
    }

    @Override
    public String openApi(Cancellation cancellation) {
        final Planner.Answer answer = call(new Request("GET", "/openapi", null), cancellation);
        if (answer.status() != 200) {
            final String body = answer.body();
            throw new Unavailable(
                    Reason.NO_DESCRIPTION,
                    "the planner answered its description with "
                            + answer.status()
                            + ": "
                            + (body.length() > SHOWN ? body.substring(0, SHOWN) + "..." : body),
                    null);
        }
        return answer.body();
    }

    @Override
    public Planner.Answer call(Request request, Cancellation cancellation) {
        final byte @Nullable [] body = request.body() == null ? null : body(request);
        return exchanged(
                request,
                new Sending(
                        JSON,
                        body == null ? null : JSON,
                        limits.services(request.method().equals("GET") ? READ : WRITE),
                        (socket, sent, limits) ->
                                socket.call(
                                        new PlainRequest(
                                                sent.method(), sent.target(), sent.headers(), body),
                                        limits)),
                cancellation);
    }

    @Override
    public Planner.Answer attach(
            Request request, long length, InputStream content, Cancellation cancellation) {
        if (signer != null) {
            // The signature covers a body whole, and a task sends no file.
            throw new Unavailable(
                    Reason.NOT_SIGNED, "a request that carries a file is not signed", null);
        }
        return exchanged(
                request,
                new Sending(
                        JSON,
                        "application/octet-stream",
                        limits.services(WRITE),
                        (socket, sent, limits) ->
                                socket.upload(sent, length, content, limits, cancellation)),
                cancellation);
    }

    @Override
    public Planner.Answer fetch(Request request, long most, Sink sink, Cancellation cancellation) {
        return exchanged(
                request,
                new Sending(
                        ANY,
                        null,
                        limits.services(WRITE),
                        (socket, sent, limits) ->
                                socket.download(sent, most, sink, limits, cancellation)),
                cancellation);
    }

    /** What an answer's headers say of the file it holds. */
    static Given given(List<Header> headers) {
        final @Nullable String length = first(headers, "Content-Length");
        return new Given(
                Objects.requireNonNullElse(first(headers, "Content-Type"), ""),
                length != null && length.matches("[0-9]{1,18}") ? Long.valueOf(length) : null,
                first(headers, "Content-Disposition"),
                Objects.requireNonNullElse(first(headers, "Content-Location"), ""));
    }

    /**
     * How one request goes out.
     *
     * @param accept Its {@code Accept}.
     * @param contentType Its body's type, or {@code null} for none.
     * @param limit How long it may take.
     * @param way Sends it.
     */
    private record Sending(String accept, @Nullable String contentType, Duration limit, Way way) {

        /** Whether an answer of this status is a file, which has a bound of its own. */
        boolean gives(@Nullable Integer status) {
            return accept.equals(ANY) && status != null && status / 100 == 2;
        }
    }

    /** Sends a request, its headers complete and its body left out, over a socket. */
    @FunctionalInterface
    private interface Way {
        PlainAnswer over(Socket socket, PlainRequest sent, Limits limits) throws IOException;
    }

    /** One request and its answer, signed and at most once repeated for a task. */
    private Planner.Answer exchanged(Request request, Sending sending, Cancellation cancellation) {
        method(request.method());
        target(request.target());
        final Signer signing = signer;
        if (signing == null) {
            final PlainAnswer answer =
                    send(connector.at(found().planner()), request, List.of(), sending);
            if (answer.status() == 401) {
                throw new Unavailable(
                        Reason.NOT_ACCEPTED, "the planner refused the person's request", null);
            }
            return answered(answer);
        }
        final Socket tasks = connector.at(found().tasks());
        final byte[] run = run(tasks);
        final PlainAnswer answer =
                send(tasks, request, signed(signing, request, run, cancellation), sending);
        if (answer.status() != 401) {
            return answered(answer);
        }
        // Only a planner started anew, under another run, is asked once more: on its socket as
        // found and checked anew, since a planner that started anew made it anew.
        final Socket anew = connector.at(found().tasks());
        final byte[] again = run(anew);
        if (Arrays.equals(run, again)) {
            throw refusedSigned();
        }
        final PlainAnswer retried =
                send(anew, request, signed(signing, request, again, cancellation), sending);
        if (retried.status() == 401) {
            throw refusedSigned();
        }
        return answered(retried);
    }

    /** The planner's sockets, found and checked now. */
    private PlannerSockets found() {
        try {
            return sockets.get();
        } catch (PlannerSockets.Unreachable ex) {
            throw new Unavailable(
                    switch (ex.reason()) {
                        case NOT_RUNNING -> Reason.NOT_RUNNING;
                        case REFUSED, TOO_LONG -> Reason.SOCKET_REFUSED;
                    },
                    String.valueOf(ex.getMessage()),
                    ex);
        }
    }

    /**
     * The headers that sign a task's request over a run, its time and nonce fresh; none once the
     * call was cancelled, so that nothing is sent for it.
     */
    private List<Header> signed(
            Signer signing, Request request, byte[] run, Cancellation cancellation) {
        unlessCancelled(cancellation);
        final byte[] nonce = new byte[PlannerSignature.NONCE];
        random.nextBytes(nonce);
        final Map<String, String> headers =
                signing.sign(
                        new PlannerSignature.Request(
                                request.method(),
                                request.target(),
                                PlannerSignature.HOST,
                                request.body() == null ? "" : JSON,
                                body(request),
                                clock.instant().getEpochSecond(),
                                nonce),
                        run,
                        cancellation);
        // A cancel can come when the signature is there already and its connection closed.
        unlessCancelled(cancellation);
        final List<Header> list = new ArrayList<>();
        headers.forEach((name, value) -> list.add(new Header(name, value)));
        return list;
    }

    private static void unlessCancelled(Cancellation cancellation) {
        if (cancellation.cancelled()) {
            throw new CallFailed(CANCELLED);
        }
    }

    /** The planner's run; nothing of the call has been sent when it fails. */
    private byte[] run(Socket tasks) {
        final Duration limit = limits.services(READ);
        final PlainAnswer answer;
        try {
            answer = tasks.call(new PlainRequest("GET", "/run", List.of(), null), bounded(limit));
        } catch (CallFailedException ex) {
            if (!ex.written()) {
                throw notRunning(ex);
            }
            throw noRun(limit, ex.why().toString(), ex);
        }
        if (answer.status() != 200 || answer.body().length != PlannerSignature.RUN_BYTES) {
            throw noRun(
                    limit,
                    "status " + answer.status() + ", " + answer.body().length + " bytes",
                    null);
        }
        return answer.body();
    }

    private static Unavailable noRun(Duration limit, String why, @Nullable Throwable cause) {
        return new Unavailable(
                Reason.NO_ANSWER,
                "the planner gave no run it can read within "
                        + limit.toSeconds()
                        + " s ("
                        + why
                        + "); the call itself was not sent",
                cause);
    }

    /** One deadline for the whole request, and the bound of its answer. */
    private static Limits bounded(Duration limit) {
        return new Limits(null, limit, null, MOST_ANSWER);
    }

    /** One request and the planner's answer, whatever its status. */
    private PlainAnswer send(
            Socket socket, Request request, List<Header> signature, Sending sending) {
        final List<Header> headers = new ArrayList<>(signature);
        headers.add(new Header("Accept", sending.accept()));
        if (sending.contentType() != null) {
            headers.add(new Header("Content-Type", sending.contentType()));
        }
        final Duration limit = sending.limit();
        try (Tracing.Outgoing sent = tracing.toPlanner(request)) {
            // Outside the bytes a task signs, as every header but the signed ones.
            headers.addAll(sent.headers());
            return answered(sent, socket, request, headers, sending);
        } catch (CallFailedException ex) {
            if (!ex.written()) {
                throw notRunning(ex);
            }
            if (ex.why() == CallFailedException.Why.TOO_LARGE && sending.gives(ex.status())) {
                throw WorkingFolder.tooLarge("attachment");
            }
            throw new Unavailable(
                    Reason.NO_ANSWER,
                    "the planner got "
                            + request.method()
                            + " "
                            + request.target()
                            + " but gave no answer it can read within "
                            + limit.toSeconds()
                            + " s ("
                            + ex.why()
                            + "); it may still carry it out: "
                            + wayBack(request),
                    ex);
        } catch (IOException ex) {
            // The file's own side broke, not the planner.
            throw new UncheckedIOException(ex);
        }
    }

    /** The answer to a request, its span told how it went. */
    private static PlainAnswer answered(
            Tracing.Outgoing sent,
            Socket socket,
            Request request,
            List<Header> headers,
            Sending sending)
            throws IOException {
        try {
            final PlainAnswer answer =
                    sending.way()
                            .over(
                                    socket,
                                    new PlainRequest(
                                            request.method(),
                                            request.target(),
                                            List.copyOf(headers),
                                            null),
                                    bounded(sending.limit()));
            sent.answered(answer.status());
            return answer;
        } catch (CallFailedException ex) {
            sent.failed(ex.why().name());
            throw ex;
        } catch (IOException | RuntimeException ex) {
            sent.failed("FILE_NOT_CARRIED");
            throw ex;
        }
    }

    /** What a caller whose answer was lost does next, so that nothing is made twice. */
    private static String wayBack(Request request) {
        final String body = request.body();
        return body != null
                        && Json.parseDecimals(body) instanceof Map<?, ?> fields
                        && fields.get(REQUEST_KEY) != null
                ? "send the same call again with the same "
                        + REQUEST_KEY
                        + " and nothing else changed, and it is made once; when much time has passed"
                        + " or the planner was started anew, ask getSave with the key first"
                : "read what it holds before sending it again";
    }

    private static byte[] body(Request request) {
        final String body = request.body();
        return body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
    }

    private static Planner.Answer answered(PlainAnswer answer) {
        return new Planner.Answer(
                answer.status(),
                Objects.requireNonNullElse(first(answer.headers(), "Content-Type"), ""),
                new String(answer.body(), StandardCharsets.UTF_8),
                retryAfter(first(answer.headers(), "Retry-After")));
    }

    private static @Nullable String first(List<Header> headers, String name) {
        return headers.stream()
                .filter(header -> header.name().equalsIgnoreCase(name))
                .map(Header::value)
                .findFirst()
                .orElse(null);
    }

    /**
     * The seconds a {@code Retry-After} asks to wait, believed only as plain seconds up to an hour:
     * the planner never sends a date.
     */
    static @Nullable Integer retryAfter(@Nullable String header) {
        if (header == null
                || header.isEmpty()
                || header.length() > 4
                || !header.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return null;
        }
        final int seconds = Integer.parseInt(header);
        return seconds <= MOST_RETRY_AFTER ? seconds : null;
    }

    /** Refuses a method that is not one upper-case word, so it cannot break the request line. */
    private static void method(String method) {
        if (method.isEmpty() || !method.chars().allMatch(c -> c >= 'A' && c <= 'Z')) {
            throw new IllegalArgumentException("'" + method + "' is no request method");
        }
    }

    /**
     * Refuses a target that is not one path and query: no authority, no fragment, nothing but
     * visible ASCII, so it cannot break the request line or lead elsewhere.
     */
    private static void target(String target) {
        if (!target.startsWith("/")
                || target.startsWith("//")
                || target.contains("#")
                || !target.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new IllegalArgumentException("'" + target + "' is no request target");
        }
    }

    private static Unavailable notRunning(CallFailedException ex) {
        return new Unavailable(
                Reason.NOT_RUNNING,
                "no planner takes calls on its socket, so nothing was sent: " + ex.why(),
                ex);
    }

    private static Unavailable refusedSigned() {
        return new Unavailable(
                Reason.NOT_ACCEPTED, "the planner refused the task's signed request", null);
    }
}
