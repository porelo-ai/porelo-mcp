package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    private static final int MOST_HEAD = 64 * 1024;

    /** An issue's text write that sets a topic label and a platform label. */
    static final String LABELLED =
            "{\"labels\":[\"tests\",\"windows\"],"
                    + "\"seen\":{\"issue-a\":\"22f8c4760d180eaf1435779952d963d3f67b99cd6525f80a6fd00542d987b746\"}}";

    private final SecureRandom random = new SecureRandom();

    private final Path runtime;

    private final Path directory;

    private final List<ServerSocketChannel> listeners = new ArrayList<>();

    /**
     * Every request that reached it: the socket ({@code planner} or {@code tasks}), method, target,
     * headers and body.
     */
    final List<String> seen = Collections.synchronizedList(new ArrayList<>());

    /**
     * Every request's body as it came, by its socket, method and target as {@link #seen} starts.
     */
    final List<Map.Entry<String, String>> bodies = Collections.synchronizedList(new ArrayList<>());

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
        for (final ServerSocketChannel listener : listeners) {
            try {
                listener.close();
            } catch (IOException ex) {
                // Closing a test's listener; the socket's file goes below.
            }
        }
        for (final String name : List.of(PlannerSockets.PLANNER, PlannerSockets.TASKS)) {
            try {
                Files.deleteIfExists(directory.resolve(name));
            } catch (IOException ex) {
                // The temporary directory goes with the test.
            }
        }
    }

    static Path owned(Path folder) throws IOException {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        return folder;
    }

    private void listen(String name, boolean tasks) throws IOException {
        final Path path = directory.resolve(name);
        final ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        listener.bind(UnixDomainSocketAddress.of(path));
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        listeners.add(listener);
        Thread.ofVirtual()
                .start(
                        () -> {
                            while (listener.isOpen()) {
                                final SocketChannel channel;
                                try {
                                    channel = listener.accept();
                                } catch (IOException ex) {
                                    return;
                                }
                                // A stalled answer holds its own thread, never the listener's.
                                Thread.ofVirtual().start(() -> serve(channel, tasks));
                            }
                        });
    }

    private void serve(SocketChannel channel, boolean tasks) {
        try (channel;
                InputStream in = Channels.newInputStream(channel);
                OutputStream out = Channels.newOutputStream(channel)) {
            final Received request = read(in);
            seen.add(
                    (tasks ? "tasks " : "planner ")
                            + request.method
                            + " "
                            + request.target
                            + " "
                            + request.headers
                            + " "
                            + new String(request.body, StandardCharsets.UTF_8));
            bodies.add(
                    Map.entry(
                            (tasks ? "tasks " : "planner ") + request.method + " " + request.target,
                            new String(request.body, StandardCharsets.UTF_8)));
            if (request.target.equals("/run")) {
                if (tasks && request.method.equals("GET")) {
                    answer(out, 200, "application/octet-stream", run.clone());
                } else {
                    answer(out, 404, "application/json", new byte[0]);
                }
                return;
            }
            if (tasks && !verified(request)) {
                answer(out, 401, "application/problem+json", new byte[0]);
                return;
            }
            if (stalls) {
                out.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789"
                                .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                Thread.sleep(60_000);
                return;
            }
            final String described = openApi;
            if (described != null && request.target.equals("/openapi")) {
                answer(out, 200, "application/json", described.getBytes(StandardCharsets.UTF_8));
                return;
            }
            final java.util.concurrent.CountDownLatch held = release;
            if (held != null) {
                arrived.countDown();
                held.await();
            }
            final String answered = body;
            answer(
                    out,
                    status,
                    "application/json",
                    answered == null ? request.body : answered.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            // The caller went away; its test sees what it got.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** Whether a task's call carries a signature {@code ssh-keygen} verifies over today's run. */
    private boolean verified(Received request) throws IOException, InterruptedException {
        final Path allowed = certifiers;
        final String header =
                request.headers.get(PlannerSignature.TASK_HEADER.toLowerCase(Locale.ROOT));
        final Matcher signed = header == null ? null : TASK_SIGNED.matcher(header);
        if (allowed == null || signed == null || !signed.matches()) {
            return false;
        }
        final String type = request.headers.get("content-type");
        final byte[] bytes =
                PlannerSignature.taskRequestBytes(
                        new PlannerSignature.Request(
                                request.method,
                                request.target,
                                request.headers.getOrDefault("host", ""),
                                type == null ? "" : type,
                                request.body,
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

    private void answer(OutputStream out, int code, String type, byte[] bytes) throws IOException {
        final StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(" X\r\n");
        head.append("Content-Type: ").append(type).append("\r\n");
        final String retry = retryAfter;
        if (retry != null) {
            head.append("Retry-After: ").append(retry).append("\r\n");
        }
        head.append("Connection: close\r\n");
        if (chunked) {
            head.append("Transfer-Encoding: chunked\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            for (int at = 0; at < bytes.length; at += 7) {
                final int size = Math.min(7, bytes.length - at);
                out.write((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(bytes, at, size);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        } else {
            head.append("Content-Length: ").append(bytes.length).append("\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(bytes);
        }
        out.flush();
    }

    /** One request: its head up to the empty line, then the body its Content-Length names. */
    private static Received read(InputStream in) throws IOException {
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            final int next = in.read();
            if (next < 0 || head.size() > MOST_HEAD) {
                throw new IOException("no whole request head");
            }
            head.write(next);
            matched =
                    (next == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : next == '\r' ? 1 : 0;
        }
        final List<String> lines = List.of(head.toString(StandardCharsets.US_ASCII).split("\r\n"));
        final String[] start = lines.get(0).split(" ");
        final Map<String, String> headers = new LinkedHashMap<>();
        for (final String line : lines.subList(1, lines.size())) {
            final int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(
                        line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        final int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        return new Received(start[0], start[1], headers, in.readNBytes(length));
    }

    private record Received(
            String method, String target, Map<String, String> headers, byte[] body) {}
}
