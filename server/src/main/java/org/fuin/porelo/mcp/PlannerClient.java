package org.fuin.porelo.mcp;

import java.io.IOException;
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
import java.util.function.Supplier;
import org.fuin.porelo.planner.client.PlannerClient.Call;
import org.fuin.porelo.planner.client.PlannerClient.Header;
import org.fuin.porelo.planner.client.PlannerClient.NoAnswer;
import org.fuin.porelo.planner.client.PlannerClient.NotConnected;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.wire.Json;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The planner of this account on this machine, reached over its sockets through the planner's own
 * client, which holds the sockets' checks and HTTP over them. A person's call goes to {@code
 * planner.sock}, whose mode and folder are the access, unsigned; a task's call goes to {@code
 * tasks.sock} alone, signed by the task's key over the planner's run read for each call. The
 * sockets are found anew for every call, so a planner started anew is reached at the next one.
 */
final class PlannerClient implements Planner {

    /** The longest wait a planner's {@code Retry-After} is believed to ask for, in seconds. */
    static final int MOST_RETRY_AFTER = 3600;

    /** How long one reading request may take, before the services factor. */
    static final Duration READ = Duration.ofSeconds(30);

    /**
     * How long one writing request may take, before the services factor: a board change over a
     * large board takes the planner minutes, and a write cut off has an unknown outcome.
     */
    static final Duration WRITE = Duration.ofMinutes(10);

    /** The most of a refused description's body its words show. */
    private static final int SHOWN = 512;

    private static final String JSON = "application/json";

    /** The field of a save's body that carries its caller's key, as the planner names it. */
    private static final String REQUEST_KEY = "requestKey";

    private final Supplier<PlannerSockets> sockets;

    private final Connector connector;

    private final LimitFactors limits;

    private final Clock clock;

    private final @Nullable Signer signer;

    private final SecureRandom random = new SecureRandom();

    /** One socket of the planner, reached within a deadline per exchange. */
    interface Socket {

        /**
         * One call and its answer.
         *
         * @param call The call.
         * @param deadline How long it may take.
         * @return The planner's answer, whatever its status.
         * @throws NotConnected When no byte was written.
         * @throws NoAnswer When a byte was written but no answer can be read.
         */
        org.fuin.porelo.planner.client.PlannerClient.Answer call(Call call, Duration deadline)
                throws NotConnected, NoAnswer;

        /**
         * The planner's run, {@code GET /run} on the tasks' socket.
         *
         * @param deadline How long it may take.
         * @return Its {@value PlannerSignature#RUN_BYTES} bytes.
         * @throws NotConnected When no byte was written.
         * @throws NoAnswer When a byte was written but no answer can be read.
         */
        byte[] run(Duration deadline) throws NotConnected, NoAnswer;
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

        /** Through the planner's own client, one connection per exchange. */
        Connector CLIENT =
                path ->
                        new Socket() {
                            @Override
                            public org.fuin.porelo.planner.client.PlannerClient.Answer call(
                                    Call call, Duration deadline) throws NotConnected, NoAnswer {
                                return new org.fuin.porelo.planner.client.PlannerClient(
                                                path, deadline)
                                        .call(call);
                            }

                            @Override
                            public byte[] run(Duration deadline) throws NotConnected, NoAnswer {
                                return new org.fuin.porelo.planner.client.PlannerClient(
                                                path, deadline)
                                        .run();
                            }
                        };
    }

    /** Signs a task's request over the planner's run. */
    @FunctionalInterface
    interface Signer {

        /**
         * The headers that sign one request.
         *
         * @param request What is signed.
         * @param run The planner's run its eighth field binds.
         * @return The headers, by name.
         * @throws Planner.Unavailable When the request cannot be signed.
         */
        Map<String, String> sign(PlannerSignature.Request request, byte[] run);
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
        this.sockets = sockets;
        this.connector = connector;
        this.limits = limits;
        this.clock = clock;
        this.signer = signer;
    }

    /**
     * Calls the planner of this account as the person, on {@code planner.sock}.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @return The client.
     */
    static PlannerClient of(Map<String, String> environment, LimitFactors limits) {
        return new PlannerClient(
                () -> sockets(environment), Connector.CLIENT, limits, Clock.systemUTC(), null);
    }

    /**
     * Calls the planner of this account as a task, on {@code tasks.sock}, each request signed.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @param signer Signs each request.
     * @return The client.
     */
    static PlannerClient of(Map<String, String> environment, LimitFactors limits, Signer signer) {
        return new PlannerClient(
                () -> sockets(environment), Connector.CLIENT, limits, Clock.systemUTC(), signer);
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
    public String openApi() {
        final Planner.Answer answer = call(new Request("GET", "/openapi", null));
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
    public Planner.Answer call(Request request) {
        method(request.method());
        target(request.target());
        final Signer signing = signer;
        if (signing == null) {
            final org.fuin.porelo.planner.client.PlannerClient.Answer answer =
                    send(connector.at(found().planner()), request, List.of());
            if (answer.status() == 401) {
                throw new Unavailable(
                        Reason.NOT_ACCEPTED, "the planner refused the person's request", null);
            }
            return answered(answer);
        }
        final Socket tasks = connector.at(found().tasks());
        final byte[] run = run(tasks);
        final org.fuin.porelo.planner.client.PlannerClient.Answer answer =
                send(tasks, request, signed(signing, request, run));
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
        final org.fuin.porelo.planner.client.PlannerClient.Answer retried =
                send(anew, request, signed(signing, request, again));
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

    /** The headers that sign a task's request over a run, its time and nonce fresh. */
    private List<Header> signed(Signer signing, Request request, byte[] run) {
        final byte[] nonce = new byte[PlannerSignature.NONCE];
        random.nextBytes(nonce);
        final Map<String, String> headers =
                signing.sign(
                        new PlannerSignature.Request(
                                request.method(),
                                request.target(),
                                org.fuin.porelo.planner.client.PlannerClient.HOST,
                                request.body() == null ? "" : JSON,
                                body(request),
                                clock.instant().getEpochSecond(),
                                nonce),
                        run);
        final List<Header> list = new ArrayList<>();
        headers.forEach((name, value) -> list.add(new Header(name, value)));
        return list;
    }

    /** The planner's run; nothing of the call has been sent when it fails. */
    private byte[] run(Socket tasks) {
        final Duration limit = limits.services(READ);
        try {
            return tasks.run(limit);
        } catch (NotConnected ex) {
            throw notRunning(ex);
        } catch (NoAnswer ex) {
            throw new Unavailable(
                    Reason.NO_ANSWER,
                    "the planner gave no run it can read within "
                            + limit.toSeconds()
                            + " s ("
                            + ex.reason()
                            + "); the call itself was not sent",
                    ex);
        }
    }

    /** One request and the planner's answer, whatever its status. */
    private org.fuin.porelo.planner.client.PlannerClient.Answer send(
            Socket socket, Request request, List<Header> signature) {
        final List<Header> headers = new ArrayList<>(signature);
        headers.add(new Header("Accept", JSON));
        final Duration limit = limits.services(request.method().equals("GET") ? READ : WRITE);
        try {
            return socket.call(
                    new Call(
                            request.method(),
                            request.target(),
                            List.copyOf(headers),
                            request.body() == null ? null : JSON,
                            body(request)),
                    limit);
        } catch (NotConnected ex) {
            throw notRunning(ex);
        } catch (NoAnswer ex) {
            throw new Unavailable(
                    Reason.NO_ANSWER,
                    "the planner got "
                            + request.method()
                            + " "
                            + request.target()
                            + " but gave no answer it can read within "
                            + limit.toSeconds()
                            + " s ("
                            + ex.reason()
                            + "); it may still carry it out: "
                            + wayBack(request),
                    ex);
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

    private static Planner.Answer answered(
            org.fuin.porelo.planner.client.PlannerClient.Answer answer) {
        final List<String> types = answer.values("Content-Type");
        final List<String> waits = answer.values("Retry-After");
        return new Planner.Answer(
                answer.status(),
                types.isEmpty() ? "" : types.get(0),
                new String(answer.body(), StandardCharsets.UTF_8),
                retryAfter(waits.isEmpty() ? null : waits.get(0)));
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

    private static Unavailable notRunning(NotConnected ex) {
        return new Unavailable(
                Reason.NOT_RUNNING,
                "no planner takes calls on its socket, so nothing was sent: " + ex.getMessage(),
                ex);
    }

    private static Unavailable refusedSigned() {
        return new Unavailable(
                Reason.NOT_ACCEPTED, "the planner refused the task's signed request", null);
    }
}
