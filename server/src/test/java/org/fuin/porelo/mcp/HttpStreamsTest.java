package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A streamed call over a task's socket: a {@code tools/call} with a progress token, from a client
 * that takes {@code text/event-stream}, is answered as server-sent events, each progress one event
 * and the result the last; a client that closes the connection, or cancels by id, ends the daemon's
 * call.
 */
@org.junit.jupiter.api.Timeout(30)
class HttpStreamsTest {

    private static final String TOKEN = McpHttpServerTest.TOKEN;

    @TempDir Path directory;

    private StandInDaemon daemon;
    private McpHttpServer server;
    private Thread serving;
    private Path socket;

    @AfterEach
    void stop() throws Exception {
        if (server != null) {
            server.close();
            serving.join(5_000);
        }
        if (daemon != null) {
            daemon.close();
        }
    }

    // Harm: an agent in a task following a log sees nothing until it ends, or sees only its end.
    @Test
    void eachReplyIsAnEventAsItComesAndTheResultTheLast() throws Exception {
        CountDownLatch seen = new CountDownLatch(1);
        start(
                Map.of(
                        "Tail",
                        (parameters, replies) -> {
                            replies.more(Map.of("line", "one"));
                            // The next waits until the client has the first: nothing is held back.
                            try {
                                seen.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                            replies.last(Map.of("line", "two"));
                        }));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Tail", "p-1"), true);
            InputStream in = Channels.newInputStream(client);
            String head = head(in);
            InputStream body = new Dechunked(in);
            Map<String, Object> first = event(body);
            seen.countDown();
            Map<String, Object> second = event(body);
            Map<String, Object> answer = event(body);

            assertThat(head)
                    .as("an event stream")
                    .startsWith("HTTP/1.1 200 ")
                    .containsIgnoringCase("Content-Type: text/event-stream");
            assertThat(first.get("method")).as("a progress").isEqualTo("notifications/progress");
            assertThat(((Map<?, ?>) first.get("params")).get("message"))
                    .as("the first reply")
                    .isEqualTo("{\"line\":\"one\"}");
            assertThat(second.get("method"))
                    .as("the last reply as progress too")
                    .isEqualTo("notifications/progress");
            assertThat(((Map<?, ?>) answer.get("result")).get("structuredContent"))
                    .as("the result, last")
                    .isEqualTo(Map.of("line", "two"));
            assertThat(body.read()).as("then the stream's last chunk").isEqualTo(-1);
            assertThat(in.read()).as("and the connection ends").isEqualTo(-1);
        }
    }

    // Harm: porelo's gateway refuses an answer that declares neither a length nor chunks, so an
    // agent in a task gets a 502 for every streamed call.
    @Test
    void aStreamedAnswerIsFramedInChunksAndEndedByTheLastOne() throws Exception {
        start(Map.of("Tail", (parameters, replies) -> replies.last(Map.of("line", "only"))));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Tail", "p-1"), true);
            InputStream in = Channels.newInputStream(client);
            String head = head(in);
            InputStream body = new Dechunked(in);
            event(body);
            event(body);

            assertThat(head)
                    .as("chunks, and no length beside them")
                    .containsIgnoringCase("\r\nTransfer-Encoding: chunked\r\n")
                    .doesNotContainIgnoringCase("Content-Length");
            assertThat(body.read()).as("the last chunk after the result").isEqualTo(-1);
            assertThat(in.read()).as("nothing after it").isEqualTo(-1);
        }
    }

    // Harm: a client that takes JSON alone gets a stream it cannot read.
    @Test
    void aClientThatDoesNotTakeAnEventStreamGetsOneAnswer() throws Exception {
        start(
                Map.of(
                        "Tail",
                        (parameters, replies) -> {
                            if (replies.streaming()) {
                                replies.more(Map.of("line", "streamed"));
                            }
                            replies.last(Map.of("line", "once"));
                        }));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Tail", "p-1"), false);
            InputStream in = Channels.newInputStream(client);
            String answer = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(answer).as("JSON").containsIgnoringCase("Content-Type: application/json");
            assertThat(answer).as("one answer, without a stream").contains("\"line\":\"once\"");
        }
    }

    // Harm: an agent that stops watching leaves the daemon streaming to nobody until porelod ends.
    @Test
    void aClientThatClosesTheConnectionEndsTheDaemonsCall() throws Exception {
        CountDownLatch gone = new CountDownLatch(1);
        start(Map.of("Watch", endless(gone)));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Watch", "w"), true);
            InputStream in = Channels.newInputStream(client);
            head(in);
            event(new Dechunked(in));
        }

        assertThat(gone.await(10, TimeUnit.SECONDS)).as("the daemon's call ended").isTrue();
    }

    // Harm: a call answered once whose client is gone holding the daemon's connection and one of
    // the socket's places for as long as the daemon works, until no connection is served.
    @Test
    void aClientThatClosesTheConnectionEndsTheDaemonsCallAnsweredOnceAndFreesItsPlace()
            throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        CountDownLatch gone = new CountDownLatch(1);
        start(
                Map.of(
                        "Start",
                        (parameters, replies) -> {
                            working.countDown();
                            replies.awaitGone();
                            gone.countDown();
                        }));
        // The accept loop holds a place while it waits; what is free when idle is the measure.
        Thread.sleep(300);
        int idle = server.freePlaces();

        try (SocketChannel client = connect()) {
            send(client, onceCall(1, "Start"), false);
            assertThat(working.await(5, TimeUnit.SECONDS)).as("the daemon has the call").isTrue();
        }
        boolean ended = gone.await(10, TimeUnit.SECONDS);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.freePlaces() != idle && System.nanoTime() < until) {
            Thread.sleep(10);
        }

        assertThat(ended).as("the daemon's call ended with the client").isTrue();
        assertThat(server.freePlaces()).as("the connection's place is free").isEqualTo(idle);
    }

    // Harm: a cancel sent as MCP's notification leaving the stream it names running.
    @Test
    void aCancelOnAnotherConnectionEndsTheStreamItNamesWithoutAnAnswer() throws Exception {
        CountDownLatch gone = new CountDownLatch(1);
        start(Map.of("Watch", endless(gone)));

        try (SocketChannel client = connect()) {
            send(client, call(7, "Watch", "w"), true);
            InputStream in = Channels.newInputStream(client);
            head(in);
            event(new Dechunked(in));
            String cancelled;
            try (SocketChannel other = connect()) {
                send(
                        other,
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                + "\"params\":{\"requestId\":7}}",
                        false);
                cancelled =
                        new String(
                                Channels.newInputStream(other).readAllBytes(),
                                StandardCharsets.UTF_8);
            }
            String rest = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(cancelled).as("the cancel taken").startsWith("HTTP/1.1 202 ");
            assertThat(gone.await(10, TimeUnit.SECONDS)).as("the daemon's call ended").isTrue();
            assertThat(rest).as("nothing after the cancel, no result and no error").isEmpty();
        }
    }

    // Harm: a cancel before the first reply leaving the client an answer without a status line.
    @Test
    void aStreamCancelledBeforeItsFirstReplyHasAnsweredTwoHundredAlready() throws Exception {
        CountDownLatch gone = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean reached =
                new java.util.concurrent.atomic.AtomicBoolean();
        start(
                Map.of(
                        "Watch",
                        (parameters, replies) -> {
                            reached.set(true);
                            replies.awaitGone();
                            gone.countDown();
                        }));

        try (SocketChannel client = connect()) {
            send(client, call(3, "Watch", "w"), true);
            InputStream in = Channels.newInputStream(client);
            String head = head(in);
            try (SocketChannel other = connect()) {
                send(
                        other,
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                + "\"params\":{\"requestId\":3}}",
                        false);
                Channels.newInputStream(other).readAllBytes();
            }

            assertThat(head).as("answered at once").startsWith("HTTP/1.1 200 ");
            assertThat(in.readAllBytes()).as("and nothing after it").isEmpty();
            // The client's half-close may cancel the call before it reaches the daemon at all.
            assertThat(!reached.get() || gone.await(10, TimeUnit.SECONDS))
                    .as("a call that reached the daemon ended there")
                    .isTrue();
        }
    }

    // Harm: two clients of one socket streaming under one id, one of them out of a cancel's reach.
    @Test
    void aSecondStreamUnderAnIdStreamingOnAnotherConnectionIsRefused() throws Exception {
        start(Map.of("Watch", endless(new CountDownLatch(1))));

        try (SocketChannel first = connect();
                SocketChannel second = connect()) {
            send(first, call(9, "Watch", "a"), true);
            InputStream in = Channels.newInputStream(first);
            head(in);
            event(new Dechunked(in));
            send(second, call(9, "Watch", "b"), true);
            String refused =
                    new String(
                            Channels.newInputStream(second).readAllBytes(), StandardCharsets.UTF_8);

            assertThat(refused).as("one answer, refused").contains("\"code\":-32600");
        }
    }

    // Harm: a stream whose client stopped reading holding its connection's place for good, even
    // after a cancel.
    @Test
    void aCancelLetsGoOfAStreamWhoseClientStoppedReading() throws Exception {
        String line = "x".repeat(64 * 1024);
        start(
                Map.of(
                        "Tail",
                        (parameters, replies) -> {
                            while (true) {
                                replies.more(Map.of("line", line));
                            }
                        }));

        // The accept loop holds a place while it waits; what is free when idle is the measure.
        Thread.sleep(300);
        int idle = server.freePlaces();
        try (SocketChannel client = connect()) {
            send(client, call(4, "Tail", "t"), true);
            // Not read: the server's writes fill the socket and block.
            Thread.sleep(1_000);
            try (SocketChannel other = connect()) {
                send(
                        other,
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                + "\"params\":{\"requestId\":4}}",
                        false);
                Channels.newInputStream(other).readAllBytes();
            }
            boolean freed = false;
            for (int i = 0; i < 100 && !freed; i++) {
                freed = server.freePlaces() == idle;
                Thread.sleep(50);
            }

            assertThat(freed).as("every place free again, the client still not reading").isTrue();
        }
    }

    // Harm: a client that refuses an event stream given one, or one that takes it refused.
    @Test
    void acceptTakesAnEventStreamByItsMediaRangeAlone() {
        assertThat(McpEndpoint.takesEvents("application/json, text/event-stream")).isTrue();
        assertThat(McpEndpoint.takesEvents("Text/Event-Stream")).as("any case").isTrue();
        assertThat(McpEndpoint.takesEvents("text/event-stream;q=0.5")).isTrue();
        assertThat(McpEndpoint.takesEvents("text/event-stream; q=0")).as("refused").isFalse();
        assertThat(McpEndpoint.takesEvents("text/event-stream;q=0.000")).as("refused").isFalse();
        assertThat(McpEndpoint.takesEvents("text/event-stream-v2")).as("another type").isFalse();
        assertThat(McpEndpoint.takesEvents("application/json;profile=\"text/event-stream\""))
                .as("a parameter")
                .isFalse();
        assertThat(McpEndpoint.takesEvents(null)).isFalse();
    }

    // Harm: every stream cut off after the connection's deadline, which bounds only the request.
    @Test
    void theConnectionsDeadlineDoesNotCutAStream() throws Exception {
        start(
                Map.of(
                        "Tail",
                        (parameters, replies) -> {
                            replies.more(Map.of("line", "now"));
                            try {
                                Thread.sleep(1_500);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                            replies.last(Map.of("line", "later"));
                        }));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Tail", "p"), true);
            InputStream in = Channels.newInputStream(client);
            head(in);
            InputStream body = new Dechunked(in);
            List<Map<String, Object>> events = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                events.add(event(body));
            }

            assertThat(((Map<?, ?>) events.getLast().get("result")).get("structuredContent"))
                    .as("the result after the 800 ms deadline")
                    .isEqualTo(Map.of("line", "later"));
        }
    }

    // Harm: a call the daemon takes longer to answer than the connection's deadline closed without
    // a byte, which the task's gateway reports as a broken destination.
    @Test
    void theConnectionsDeadlineDoesNotCutACallWhileTheDaemonWorks() throws Exception {
        start(
                Map.of(
                        "Tail",
                        (parameters, replies) -> {
                            try {
                                Thread.sleep(1_500);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                            replies.last(Map.of("line", "later"));
                        }));

        try (SocketChannel client = connect()) {
            send(client, call(1, "Tail", "p"), false);
            InputStream in = Channels.newInputStream(client);
            String answer = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(answer)
                    .as("one JSON answer after the 800 ms deadline, not a closed connection")
                    .startsWith("HTTP/1.1 200")
                    .contains("\"line\":\"later\"");
        }
    }

    // Harm: the task's gateway takes a busy porelo-mcp for a dead one, since its ping finds no
    // place, and refuses calls that are alive.
    @Test
    void aPingIsAnsweredBesideEveryCallThatMayRunAndOneCallMoreIsRefusedAtOnce() throws Exception {
        start(Map.of("List", (parameters, replies) -> replies.awaitGone()));
        List<SocketChannel> calling = new ArrayList<>();
        try {
            for (int i = 1; i <= Streams.MAX_STREAMS; i++) {
                SocketChannel client = connect();
                calling.add(client);
                send(client, onceCall(i, "List"), false);
                if (i == 1) {
                    awaitCalls(1);
                    assertThat(ping()).as("beside one call").contains("\"result\":{}");
                }
            }
            awaitCalls(Streams.MAX_STREAMS);

            assertThat(ping()).as("beside as many as may run").contains("\"result\":{}");
            assertThat(asked(onceCall(1000, "List"))).as("one call more").contains("-32600");
        } finally {
            for (SocketChannel each : calling) {
                each.close();
            }
        }
    }

    // Harm: a client that can neither work on nor give up while one call waits for porelod.
    @Test
    void whileOneCallWaitsToBeTriedAgainOthersAreAnsweredAndACancelEndsIt() throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of("List", (parameters, replies) -> replies.last(Map.of("tasks", List.of())));
        // The first pause takes ten seconds.
        start(methods, LimitFactors.parse("services=4,retries=100"));
        daemon.close();

        try (SocketChannel waiting = connect()) {
            send(waiting, call(7, "List", "p-7"), true);
            InputStream in = Channels.newInputStream(waiting);
            head(in);
            Thread.sleep(500);
            daemon = new StandInDaemon(directory, StandInDaemon.document(), methods);

            assertThat(asked(onceCall(8, "List")))
                    .as("another call is answered meanwhile")
                    .contains("structuredContent");
            String cancelled =
                    asked(
                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                    + "\"params\":{\"requestId\":7}}");
            long begun = System.nanoTime();
            String rest = new String(in.readAllBytes(), StandardCharsets.UTF_8);

            assertThat(cancelled).as("the cancel taken").startsWith("HTTP/1.1 202 ");
            assertThat(rest).as("it waited until the cancel, and has no answer").isEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - begun))
                    .as("the waiting call ends at once")
                    .isLessThan(Duration.ofSeconds(4));
            assertThat(daemon.calls).as("the cancelled call was never sent").hasSize(1);
        }
    }

    private void awaitCalls(int count) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (daemon.calls.size() < count) {
            assertThat(System.nanoTime()).as("%d calls reach the daemon", count).isLessThan(end);
            Thread.sleep(10);
        }
    }

    /** A ping on a connection of its own, as the gateway sends it. */
    private String ping() throws Exception {
        return asked("{\"jsonrpc\":\"2.0\",\"id\":\"ping\",\"method\":\"ping\"}");
    }

    private String asked(String json) throws Exception {
        try (SocketChannel client = connect()) {
            send(client, json, false);
            return java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return new String(
                                            Channels.newInputStream(client).readAllBytes(),
                                            StandardCharsets.UTF_8);
                                } catch (IOException ex) {
                                    throw new java.io.UncheckedIOException(ex);
                                }
                            })
                    .get(5, TimeUnit.SECONDS);
        }
    }

    private void start(Map<String, StandInDaemon.Method> methods) throws Exception {
        start(methods, LimitFactors.DEFAULT);
    }

    private void start(Map<String, StandInDaemon.Method> methods, LimitFactors limits)
            throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Map<String, StandInDaemon.Method> all = new java.util.HashMap<>(methods);
        daemon = new StandInDaemon(directory, StandInDaemon.document(), all);
        socket = directory.resolve("task.sock");
        McpSession session = new McpSession(StandInDaemon.tools(), daemon.reached(limits), "0");
        server =
                new McpHttpServer(
                        socket,
                        BearerToken.read(
                                new ByteArrayInputStream(
                                        (TOKEN + "\n").getBytes(StandardCharsets.US_ASCII))),
                        session,
                        client -> true,
                        Duration.ofMillis(800),
                        McpHttpServerTest.PATIENCE,
                        "t-1",
                        Lines.printed(
                                new java.io.PrintStream(java.io.OutputStream.nullOutputStream())));
        serving =
                Thread.ofPlatform()
                        .daemon()
                        .start(
                                () -> {
                                    try {
                                        server.serve();
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
    }

    private static StandInDaemon.Method endless(CountDownLatch gone) {
        return (parameters, replies) -> {
            replies.more(Map.of("tasks", List.of()));
            replies.awaitGone();
            gone.countDown();
        };
    }

    private SocketChannel connect() throws IOException {
        SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX);
        client.connect(UnixDomainSocketAddress.of(socket));
        return client;
    }

    private static String call(int id, String tool, String token) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + id
                + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool
                + "\",\"arguments\":{\"task\":\"t-1\"},\"_meta\":{\"progressToken\":\""
                + token
                + "\"}}}";
    }

    private static String onceCall(int id, String tool) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + id
                + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool
                + "\",\"arguments\":{\"task\":\"t-1\"}}}";
    }

    private static void send(SocketChannel client, String json, boolean takesEvents)
            throws IOException {
        String request =
                "POST /mcp HTTP/1.1\r\nHost: porelo\r\nAuthorization: Bearer "
                        + TOKEN
                        + "\r\nContent-Type: application/json\r\nAccept: application/json"
                        + (takesEvents ? ", text/event-stream" : "")
                        + "\r\nContent-Length: "
                        + json.getBytes(StandardCharsets.UTF_8).length
                        + "\r\n\r\n"
                        + json;
        client.write(ByteBuffer.wrap(request.getBytes(StandardCharsets.UTF_8)));
    }

    /** Reads the answer's head, to its empty line. */
    private static String head(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            assertThat(b).as("a head before the end: %s", head).isNotEqualTo(-1);
            head.append((char) b);
        }
        return head.toString();
    }

    /** Reads one event, {@code data: <json>} and an empty line, as its message. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> event(InputStream in) throws IOException {
        StringBuilder event = new StringBuilder();
        while (!event.toString().endsWith("\n\n")) {
            int b = in.read();
            assertThat(b).as("an event before the end: %s", event).isNotEqualTo(-1);
            event.append((char) b);
        }
        String text = event.toString().strip();
        assertThat(text).as("one data line").startsWith("data: ");
        return (Map<String, Object>)
                Json.parseDecimals(
                        new String(
                                text.substring(6).getBytes(StandardCharsets.ISO_8859_1),
                                StandardCharsets.UTF_8));
    }

    /**
     * A chunked body as RFC 9112 frames it and porelo's gateway reads it: each chunk a size in hex,
     * its bytes and a line end, the last of size 0 and an empty line. Anything else fails.
     */
    private static final class Dechunked extends InputStream {

        private final InputStream in;
        private int left;
        private boolean ended;

        Dechunked(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            if (ended) {
                return -1;
            }
            if (left == 0) {
                String size = line();
                assertThat(size).as("a chunk's size in hex").matches("[0-9a-fA-F]{1,8}");
                left = Integer.parseInt(size, 16);
                if (left == 0) {
                    assertThat(line()).as("no trailer after the last chunk").isEmpty();
                    ended = true;
                    return -1;
                }
            }
            int b = in.read();
            assertThat(b).as("a chunk's byte before the end").isNotEqualTo(-1);
            if (--left == 0) {
                assertThat(line()).as("a chunk's line end").isEmpty();
            }
            return b;
        }

        private String line() throws IOException {
            StringBuilder line = new StringBuilder();
            while (!line.toString().endsWith("\r\n")) {
                int b = in.read();
                assertThat(b).as("a line before the end: %s", line).isNotEqualTo(-1);
                line.append((char) b);
            }
            return line.substring(0, line.length() - 2);
        }
    }
}
