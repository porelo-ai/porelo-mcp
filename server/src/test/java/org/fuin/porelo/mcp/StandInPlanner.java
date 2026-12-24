package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.http.HttpClient.Header;
import org.fuin.porelo.contracts.http.standin.Answering;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.contracts.http.standin.Received;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;

/**
 * A planner for the tests, on its two Unix sockets as the planner makes them: {@code planner.sock}
 * takes the person's calls unsigned, {@code tasks.sock} answers {@code GET /run} and takes only a
 * call whose task signature {@code ssh-keygen} verifies over the run it binds, answering 401 to any
 * other. Each part a test may break.
 */
final class StandInPlanner implements AutoCloseable {

    private static final Pattern TASK_SIGNED =
            Pattern.compile(
                    Pattern.quote(TaskKeys.LABEL)
                            + ";t=([0-9]+);n=([A-Za-z0-9_-]{22});s=([A-Za-z0-9_-]+)");

    /** An issue's text write that sets a topic label and a platform label. */
    static final String LABELLED =
            "{\"labels\":[\"tests\",\"windows\"],"
                    + "\"seen\":{\"issue-a\":\"22f8c4760d180eaf1435779952d963d3f67b99cd6525f80a6fd00542d987b746\"}}";

    private final SecureRandom random = new SecureRandom();

    private final Path runtime;

    private final Path directory;

    private final List<HttpStandIn> servers = new ArrayList<>();

    /**
     * Every request that reached it: the socket ({@code planner} or {@code tasks}), method, target,
     * headers and body.
     */
    final List<String> seen = Collections.synchronizedList(new ArrayList<>());

    /**
     * Every request's body as it came, by its socket, method and target as {@link #seen} starts.
     */
    final List<Map.Entry<String, String>> bodies = Collections.synchronizedList(new ArrayList<>());

    /** Every request's body in bytes, by its socket, method and target. */
    final List<Map.Entry<String, byte[]>> files = Collections.synchronizedList(new ArrayList<>());

    /** The file it answers a GET of a planted path with, or {@code null} to answer as any. */
    volatile byte[] file;

    /** The headers that say what the file is. */
    volatile List<Header> fileHeaders = List.of();

    /** The trace each request that named one carried, by its socket, method and target. */
    final List<Map.Entry<String, String>> traces = Collections.synchronizedList(new ArrayList<>());

    /** Whether it sends the head of its answer and then stops sending. */
    volatile boolean stalls;

    /** Whether its answers are framed in chunks, as Tomcat frames a stream. */
    volatile boolean chunked;

    /** The status it answers a call with. */
    volatile int status = 200;

    /** The body it answers a call with; the request's own body when {@code null}. */
    volatile String body = "{\"ok\":true}";

    /** The Retry-After header it sends with an answer, or {@code null} for none. */
    volatile String retryAfter;

    /** The description it answers {@code GET /openapi} with, or {@code null} to answer as any. */
    volatile String openApi;

    /**
     * The allowed-signers file a task's call is verified against; none taken while {@code null}.
     */
    volatile Path certifiers;

    /** Where a task signature's verification writes its scratch files. */
    volatile Path scratch;

    /** Counted down when a call arrives while {@link #release} holds the answers. */
    final java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);

    /** When set, each call but the run's and the description's waits for it before its answer. */
    volatile java.util.concurrent.CountDownLatch release;

    /** The principal of each task call it accepted, in order. */
    final List<String> callers = Collections.synchronizedList(new ArrayList<>());

    private volatile byte[] run = new byte[PlannerSignature.RUN_BYTES];

    /**
     * Starts listening in {@code <parent>/run/porelo-planner}.
     *
     * @param parent A directory of the test's own.
     */
    StandInPlanner(Path parent) throws IOException {
        this.runtime = owned(Files.createDirectories(parent.resolve("run")));
        this.directory = owned(Files.createDirectories(runtime.resolve(PlannerSockets.DIRECTORY)));
        random.nextBytes(run);
        listen(PlannerSockets.PLANNER, false);
        listen(PlannerSockets.TASKS, true);
    }

    /** The runtime directory the planner's sockets lie under, for {@code XDG_RUNTIME_DIR}. */
    Path runtime() {
        return runtime;
    }

    /** A new run, as a planner started anew has: signatures over the old one no longer hold. */
    void startAnew() {
        final byte[] fresh = new byte[PlannerSignature.RUN_BYTES];
        random.nextBytes(fresh);
        run = fresh;
    }

    /**
     * The body of the one request that came as the given socket, method and target, such as {@code
     * tasks PUT /projects/p/issues/i/text}; fails unless exactly one came so.
     */
    String bodyOf(String request) {
        final List<String> matching;
        synchronized (bodies) {
            matching =
                    bodies.stream()
                            .filter(each -> each.getKey().equals(request))
                            .map(Map.Entry::getValue)
                            .toList();
        }
        if (matching.size() != 1) {
            throw new AssertionError(
                    "one request " + request + " expected, " + matching.size() + " came");
        }
        return matching.get(0);
    }

    @Override
    public void close() {
        servers.forEach(HttpStandIn::close);
    }

    static Path owned(Path folder) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        return folder;
    }

    private void listen(String name, boolean tasks) throws IOException {
        final HttpStandIn server = HttpStandIn.at(directory.resolve(name));
        Files.setPosixFilePermissions(
                server.socket(), PosixFilePermissions.fromString("rw-------"));
        servers.add(server.otherwise((request, answering) -> serve(request, answering, tasks)));
    }

    private void serve(Received request, Answering answering, boolean tasks) throws IOException {
        final String line =
                (tasks ? "tasks " : "planner ") + request.method() + " " + request.target();
        final String sent = new String(request.body(), StandardCharsets.UTF_8);
        seen.add(line + " " + request.headers() + " " + sent);
        bodies.add(Map.entry(line, sent));
        files.add(Map.entry(line, request.body()));
        final String trace = request.header("traceparent");
        if (trace != null) {
            traces.add(Map.entry(line, trace));
        }
        if (request.target().equals("/run")) {
            if (tasks && request.method().equals("GET")) {
                answer(answering, 200, "application/octet-stream", run.clone());
            } else {
                answer(answering, 404, "application/json", new byte[0]);
            }
            return;
        }
        try {
            if (tasks && !verified(request)) {
                answer(answering, 401, "application/problem+json", new byte[0]);
                return;
            }
            if (stalls) {
                answering.raw(
                        200,
                        List.of(new Header("Content-Length", "100")),
                        "0123456789".getBytes(StandardCharsets.US_ASCII));
                answering.nothing();
                return;
            }
            final String described = openApi;
            if (described != null && request.target().equals("/openapi")) {
                answer(
                        answering,
                        200,
                        "application/json",
                        described.getBytes(StandardCharsets.UTF_8));
                return;
            }
            final java.util.concurrent.CountDownLatch held = release;
            if (held != null) {
                arrived.countDown();
                held.await();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        }
        final byte[] given = file;
        if (given != null && request.method().equals("GET")) {
            answering.raw(200, fileHeaders, given);
            return;
        }
        final String answered = body;
        answer(
                answering,
                status,
                "application/json",
                answered == null ? request.body() : answered.getBytes(StandardCharsets.UTF_8));
    }

    /** Whether a task's call carries a signature {@code ssh-keygen} verifies over today's run. */
    private boolean verified(Received request) throws IOException, InterruptedException {
        final Path allowed = certifiers;
        final String header = request.header(PlannerSignature.TASK_HEADER);
        final Matcher signed = header == null ? null : TASK_SIGNED.matcher(header);
        if (allowed == null || signed == null || !signed.matches()) {
            return false;
        }
        final String type = request.header("Content-Type");
        final String host = request.header("Host");
        final byte[] bytes =
                PlannerSignature.taskRequestBytes(
                        new PlannerSignature.Request(
                                request.method(),
                                request.target(),
                                host == null ? "" : host,
                                type == null ? "" : type,
                                request.body(),
                                Long.parseLong(signed.group(1)),
                                Base64.getUrlDecoder().decode(signed.group(2))),
                        run);
        final String armored =
                "-----BEGIN SSH SIGNATURE-----\n"
                        + Base64.getMimeEncoder(70, "\n".getBytes(StandardCharsets.US_ASCII))
                                .encodeToString(Base64.getUrlDecoder().decode(signed.group(3)))
                        + "\n-----END SSH SIGNATURE-----\n";
        final String principal = TaskKeys.verified(allowed, scratch, bytes, armored);
        if (principal == null) {
            return false;
        }
        callers.add(principal);
        return true;
    }

    private void answer(Answering answering, int code, String type, byte[] bytes)
            throws IOException {
        final List<Header> headers = new ArrayList<>(List.of(new Header("Content-Type", type)));
        final String retry = retryAfter;
        if (retry != null) {
            headers.add(new Header("Retry-After", retry));
        }
        if (chunked) {
            headers.add(new Header("Transfer-Encoding", "chunked"));
        }
        answering.raw(code, headers, chunked ? inChunks(bytes) : bytes);
    }

    /** A body as chunks of seven bytes. */
    private static byte[] inChunks(byte[] bytes) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int at = 0; at < bytes.length; at += 7) {
            final int size = Math.min(7, bytes.length - at);
            out.write((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(bytes, at, size);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }
}
