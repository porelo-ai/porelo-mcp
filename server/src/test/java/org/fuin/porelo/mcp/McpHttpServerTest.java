package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MCP over HTTP on the task's socket answers only the person's own user holding the token, within
 * fixed bounds.
 */
class McpHttpServerTest {

    static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";

    /** How long a stopped server waits for its connections. */
    static final Duration PATIENCE = Duration.ofMillis(300);

    @TempDir Path directory;

    private Path socket;
    private McpHttpServer server;
    private Thread serving;
    private final AtomicBoolean peerIsOwnUser = new AtomicBoolean(true);
    private final List<String> called = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** What the session's call throws, made where it is thrown, so its stack is the call's. */
    private final java.util.concurrent.atomic.AtomicReference<
                    java.util.function.Supplier<Throwable>>
            fault = new java.util.concurrent.atomic.AtomicReference<>();

    private final java.io.ByteArrayOutputStream errors = new java.io.ByteArrayOutputStream();
    private final java.io.PrintStream err =
            new java.io.PrintStream(errors, true, StandardCharsets.UTF_8);

    @BeforeEach
    void start() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        socket = directory.resolve("task.sock");
        BearerToken token =
                BearerToken.read(
                        new ByteArrayInputStream(
                                (TOKEN + "\n").getBytes(StandardCharsets.US_ASCII)));
        McpSession session =
                new McpSession(
                        Tool.of(VarlinkIdl.parse(StandInDaemon.tasks1())),
                        (method, parameters) -> {
                            called.add(method);
                            var failing = fault.get();
                            if (failing != null) {
                                Throwable thrown = failing.get();
                                if (thrown instanceof Error error) {
                                    throw error;
                                }
                                throw (RuntimeException) thrown;
                            }
                            return Map.of();
                        },
                        "0");
        server =
                new McpHttpServer(
                        socket,
                        token,
                        session,
                        client -> peerIsOwnUser.get(),
                        Duration.ofMillis(800),
                        PATIENCE,
                        "t-1",
                        err);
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

    @AfterEach
    void stop() throws Exception {
        server.close();
        serving.join(5_000);
    }

    // Harm: a tool called by a process that does not hold the token.
    @Test
    void aRequestWithoutTheRightTokenGetsUnauthorizedAndTheRightOneListsTheTools()
            throws Exception {
        assertThat(status(exchange(post(LIST, null)))).as("no token").isEqualTo(401);
        assertThat(status(exchange(post(LIST, "Bearer wrong")))).as("a wrong token").isEqualTo(401);
        assertThat(status(exchange(post(LIST, "Bearer ")))).as("an empty bearer").isEqualTo(401);
        assertThat(status(exchange(post(LIST, "Bearer " + TOKEN + "0"))))
                .as("a token one byte longer")
                .isEqualTo(401);
        assertThat(status(exchange(post(LIST, "Basic " + TOKEN))))
                .as("the token under another scheme")
                .isEqualTo(401);

        String answer = exchange(post(LIST, "Bearer " + TOKEN));

        assertThat(status(answer)).as("the right token").isEqualTo(200);
        assertThat(answer).as("the tools of the interface").contains("\"name\":\"List\"");
    }

    // Harm: a request without the token learning which paths or methods exist.
    @Test
    void withoutTheTokenAnyPathAndMethodGetsUnauthorizedFirst() throws Exception {
        String other = "GET /other HTTP/1.1\r\nHost: x\r\n\r\n";

        assertThat(status(exchange(other)))
                .as("the token is checked before path and method")
                .isEqualTo(401);
        assertThat(
                        status(
                                exchange(
                                        "GET /mcp HTTP/1.1\r\nAuthorization: Bearer "
                                                + TOKEN
                                                + "\r\n\r\n")))
                .as("with the token, GET is not allowed")
                .isEqualTo(405);
        assertThat(
                        status(
                                exchange(
                                        "POST /other HTTP/1.1\r\nAuthorization: Bearer "
                                                + TOKEN
                                                + "\r\nContent-Length: 0\r\n\r\n")))
                .as("with the token, another path is not found")
                .isEqualTo(404);
    }

    // Harm: another user's process on the host reaching the tools, a valid token or not.
    @Test
    void aPeerOfAnotherUserGetsNoAnswerEvenWithTheRightToken() throws Exception {
        peerIsOwnUser.set(false);

        assertThat(exchange(post(LIST, "Bearer " + TOKEN))).as("closed without a byte").isEmpty();
    }

    // Harm: a connection ended by a fault of porelo-mcp's own leaves porelod's log without a word
    // of where it failed, or the line carries the token or what the client sent.
    @Test
    void aConnectionEndedByAFaultOfItsOwnLeavesOneLineNamingTheClassAndWhereButNoMessage()
            throws Exception {
        fault.set(() -> new IllegalStateException("marker request " + TOKEN));
        String call =
                ContractToolsTest.request(
                        1, "tools/call", Map.of("name", "List", "arguments", Map.of()));

        exchange(post(call, "Bearer " + TOKEN));
        awaitALine();
        awaitAllPlacesFree();

        assertThat(called).as("the call reached the session").isNotEmpty();
        String line = errors.toString(StandardCharsets.UTF_8);
        assertThat(line)
                .as(
                        "one line: the task, the exception's class and where in porelo-mcp it was thrown")
                .matches(
                        "porelo-mcp: t-1: connection failed: java\\.lang\\.IllegalStateException at"
                                + " org\\.fuin\\.porelo\\.mcp\\.[^ ]+\\([^)]*\\)\n");
        assertThat(line)
                .as("nothing of the exception's message")
                .doesNotContain("marker request")
                .doesNotContain(TOKEN);
    }

    // Harm: a line for a client that closed while its call was being watched, so porelod's log
    // shows a fault where the client only left.
    @Test
    void aClientsCloseThatArrivesWrappedLeavesNoLine() throws Exception {
        fault.set(
                () ->
                        new java.io.UncheckedIOException(
                                "watching", new java.nio.channels.ClosedChannelException()));
        String call =
                ContractToolsTest.request(
                        1, "tools/call", Map.of("name", "List", "arguments", Map.of()));

        exchange(post(call, "Bearer " + TOKEN));
        awaitAllPlacesFree();
        // The wait for free places can end just before the connection's own end; this covers it.
        Thread.sleep(300);

        assertThat(called).as("the call reached the session").isNotEmpty();
        assertThat(errors.toString(StandardCharsets.UTF_8)).as("nothing written").isEmpty();
    }

    // Harm: an Error's message and causes printed whole by the thread's default handler, or a
    // fault without a frame of porelo-mcp's own named wrongly or not at all.
    @Test
    void anErrorAndAFaultWithoutAFrameOfItsOwnLeaveTheirOneLineToo() throws Exception {
        String error = lineFor(() -> new AssertionError("marker request " + TOKEN));
        String outside =
                lineFor(
                        () -> {
                            IllegalStateException thrown = new IllegalStateException(TOKEN);
                            thrown.setStackTrace(
                                    new StackTraceElement[] {
                                        new StackTraceElement(
                                                "java.util.List", "of", "List.java", 7)
                                    });
                            return thrown;
                        });
        String stackless =
                lineFor(
                        () -> {
                            IllegalStateException thrown = new IllegalStateException(TOKEN);
                            thrown.setStackTrace(new StackTraceElement[0]);
                            return thrown;
                        });

        assertThat(error)
                .as("an Error named as any fault, by its class and frame only")
                .matches(
                        "porelo-mcp: t-1: connection failed: java\\.lang\\.AssertionError at"
                                + " org\\.fuin\\.porelo\\.mcp\\.[^ ]+\\([^)]*\\)\n")
                .doesNotContain(TOKEN);
        assertThat(outside)
                .as("no frame of its own: the top frame")
                .isEqualTo(
                        "porelo-mcp: t-1: connection failed: java.lang.IllegalStateException at"
                                + " java.util.List.of(List.java:7)\n");
        assertThat(stackless)
                .as("no frame at all: the class alone")
                .isEqualTo("porelo-mcp: t-1: connection failed: java.lang.IllegalStateException\n");
    }

    /** The line one call that throws what it is given leaves, on standard error emptied first. */
    private String lineFor(java.util.function.Supplier<Throwable> thrown) throws Exception {
        errors.reset();
        fault.set(thrown);
        String call =
                ContractToolsTest.request(
                        1, "tools/call", Map.of("name", "List", "arguments", Map.of()));
        exchange(post(call, "Bearer " + TOKEN));
        awaitALine();
        awaitAllPlacesFree();
        return errors.toString(StandardCharsets.UTF_8);
    }

    // Harm: porelod's log filled with a line for everything a client does: closing mid-request,
    // stalling past its deadline, or simply being answered.
    @Test
    void aClientThatClosesMidRequestStallsOrIsAnsweredLeavesNoLine() throws Exception {
        String head = post(LIST, "Bearer " + TOKEN);
        try (SocketChannel client = connect()) {
            client.write(
                    ByteBuffer.wrap(
                            head.substring(0, head.length() - 5).getBytes(StandardCharsets.UTF_8)));
        }
        try (SocketChannel stalled = connect()) {
            Thread.sleep(1_200);
        }
        assertThat(status(exchange(post(LIST, "Bearer " + TOKEN))))
                .as("answered normally")
                .isEqualTo(200);
        awaitAllPlacesFree();
        // Silence cannot be awaited: a line written late would come within this.
        Thread.sleep(300);

        assertThat(errors.toString(StandardCharsets.UTF_8)).as("nothing written").isEmpty();
    }

    /** Waits for the line, which is written after the client already saw the connection close. */
    private void awaitALine() throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!errors.toString(StandardCharsets.UTF_8).endsWith("\n")
                && System.nanoTime() < until) {
            Thread.sleep(20);
        }
    }

    /** Waits until no connection holds a place; the accepting loop may hold one for the next. */
    private void awaitAllPlacesFree() throws InterruptedException {
        int idle = McpHttpServer.MAX_CONNECTIONS - 1;
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (server.freePlaces() < idle && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertThat(server.freePlaces()).as("every connection done").isGreaterThanOrEqualTo(idle);
    }

    // Harm: a second request smuggled behind the first on one connection, framed otherwise than a
    // gateway framed it.
    @Test
    void aSecondRequestOnTheSameConnectionIsNeverAnswered() throws Exception {
        String twice =
                post(LIST, "Bearer " + TOKEN)
                        + post(LIST.replace("\"id\":1", "\"id\":2"), "Bearer " + TOKEN);

        String answer = exchange(twice);

        assertThat(answer)
                .as("one answer, then the connection closes")
                .contains("\"id\":1")
                .doesNotContain("\"id\":2");
        assertThat(answer.split("HTTP/1.1 ", -1)).as("one status line").hasSize(2);
        assertThat(answer).as("the server says it closes").contains("Connection: close");
    }

    // Harm: a framing two readers could take differently, which is how a request is smuggled.
    @Test
    void everyFramingAReaderCouldTakeOtherwiseIsRefused() throws Exception {
        String auth = "Authorization: Bearer " + TOKEN + "\r\n";
        Map<String, String> refused = new java.util.LinkedHashMap<>();
        refused.put(
                "Transfer-Encoding",
                "POST /mcp HTTP/1.1\r\n" + auth + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
        refused.put(
                "two Content-Lengths",
                "POST /mcp HTTP/1.1\r\n"
                        + auth
                        + "Content-Length: 2\r\nContent-Length: 2\r\n\r\n{}");
        refused.put(
                "Content-Length +10",
                "POST /mcp HTTP/1.1\r\n" + auth + "Content-Length: +2\r\n\r\n{}");
        refused.put(
                "two Authorizations",
                "POST /mcp HTTP/1.1\r\n" + auth + auth + "Content-Length: 2\r\n\r\n{}");
        refused.put("a bare LF", "POST /mcp HTTP/1.1\n" + auth + "Content-Length: 2\r\n\r\n{}");
        refused.put(
                "a folded line",
                "POST /mcp HTTP/1.1\r\n" + auth + "X-A: b\r\n c\r\nContent-Length: 2\r\n\r\n{}");
        refused.put(
                "space before a colon",
                "POST /mcp HTTP/1.1\r\n" + auth + "Content-Length : 2\r\n\r\n{}");
        refused.put(
                "a short body", "POST /mcp HTTP/1.1\r\n" + auth + "Content-Length: 50\r\n\r\n{}");
        refused.put(
                "a control byte around a value",
                "POST /mcp HTTP/1.1\r\n" + auth + "Content-Length: \u000b2\r\n\r\n{}");
        refused.put(
                "a control byte inside a value",
                "POST /mcp HTTP/1.1\r\n" + auth + "X-A: a\u0001b\r\nContent-Length: 2\r\n\r\n{}");
        refused.put(
                "two Hosts",
                "POST /mcp HTTP/1.1\r\nHost: a\r\nHost: b\r\n"
                        + auth
                        + "Content-Length: 2\r\n\r\n{}");

        for (Map.Entry<String, String> each : refused.entrySet()) {
            assertThat(status(exchange(each.getValue(), true))).as(each.getKey()).isEqualTo(400);
        }
        assertThat(status(exchange("POST /mcp HTTP/1.1\r\n" + auth + "\r\n")))
                .as("no Content-Length")
                .isEqualTo(400);
    }

    // Harm: a peer making the process read or hold without bound.
    @Test
    void aHeadOrABodyBeyondItsBoundIsRefused() throws Exception {
        String auth = "Authorization: Bearer " + TOKEN + "\r\n";
        String longHead =
                "POST /mcp HTTP/1.1\r\nX-Long: "
                        + "a".repeat(HttpRequestHead.MAX_HEAD)
                        + "\r\n\r\n";
        StringBuilder manyLines = new StringBuilder("POST /mcp HTTP/1.1\r\n");
        for (int i = 0; i <= HttpRequestHead.MAX_LINES; i++) {
            manyLines.append("X-").append(i).append(": a\r\n");
        }
        manyLines.append("\r\n");
        String bigBody =
                "POST /mcp HTTP/1.1\r\n"
                        + auth
                        + "Content-Length: "
                        + (HttpRequestHead.MAX_BODY + 1)
                        + "\r\n\r\n";

        assertThat(status(exchange(longHead))).as("a head over 16 KiB").isEqualTo(431);
        assertThat(status(exchange(manyLines.toString())))
                .as("more than 64 header lines")
                .isEqualTo(431);
        assertThat(status(exchange(bigBody)))
                .as("a body over its bound, refused before it is read")
                .isEqualTo(413);
    }

    // Harm: a call the daemon accepts, such as a hand-in part of the size its contract recommends,
    // refused here before the daemon sees it.
    @Test
    void aHandInPartOfTwoMebibytesReachesTheDaemon() throws Exception {
        String call =
                ContractToolsTest.request(
                        1, "tools/call", Map.of("name", "HandIn", "arguments", handInPart()));
        // A deadline that writing and parsing megabytes on a loaded machine does not reach.
        try (Running big =
                running(directory.resolve("big.sock"), client -> true, Duration.ofSeconds(30))) {
            String answer = exchange(big.socket(), post(call, "Bearer " + TOKEN), false);

            assertThat(status(answer))
                    .as("answered: %s", answer.lines().findFirst())
                    .isEqualTo(200);
        }
        assertThat(called)
                .as("the daemon got the call")
                .containsExactly("org.fuin.porelo.Tasks1.HandIn");
    }

    /** A hand-in part of 2 MiB decoded, the most the daemon's contract recommends. */
    static Map<String, Object> handInPart() {
        byte[] bytes = new byte[2 * 1024 * 1024];
        return Map.of(
                "task",
                "t-1",
                "name",
                "big.bin",
                "bytes",
                bytes.length,
                "sha256",
                "0".repeat(64),
                "offset",
                0,
                "part",
                java.util.Base64.getEncoder().encodeToString(bytes));
    }

    // Harm: one stalled peer, without the token, holding every other connection up.
    @Test
    @org.junit.jupiter.api.Timeout(15)
    void aStalledPeerIsClosedAfterTheDeadlineWhileAnotherIsAnswered() throws Exception {
        try (SocketChannel stalled = connect()) {
            stalled.write(
                    ByteBuffer.wrap(
                            "POST /mcp HTTP/1.1\r\nX-Half".getBytes(StandardCharsets.US_ASCII)));

            assertThat(status(exchange(post(LIST, "Bearer " + TOKEN))))
                    .as("another connection meanwhile")
                    .isEqualTo(200);

            long start = System.nanoTime();
            int read = stalled.read(ByteBuffer.allocate(64));
            assertThat(read).as("the stalled connection is closed, not answered").isEqualTo(-1);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .as("within the deadline and a margin")
                    .isLessThan(Duration.ofSeconds(5));
        }
    }

    // Harm: a socket another user on the host could open.
    @Test
    void theSocketHasModeSixHundred() throws Exception {
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(socket)))
                .as("only the owner may open it")
                .isEqualTo("rw-------");
    }

    // Harm: a client that offers only MCP 2026-07-28 never reaching the tools over a task's socket.
    @Test
    void aModernRequestWhoseHeadersMatchItsBodyIsServed() throws Exception {
        String answer =
                exchange(modern("2026-07-28", "server/discover", null, discover("2026-07-28")));

        assertThat(status(answer)).as("served").isEqualTo(200);
        assertThat(body(answer)).as("a complete discovery").contains("\"resultType\":\"complete\"");
    }

    // Harm: a proxy routing by header to one place while the server does another thing, or a
    // client's request taken for another version than its own.
    @Test
    void aHeaderThatDiffersFromTheBodyIsAFourHundredHeaderMismatch() throws Exception {
        String call =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"List\","
                        + "\"arguments\":{},\"_meta\":"
                        + META
                        + "}}";

        String method = exchange(modern("2026-07-28", "tools/list", null, discover("2026-07-28")));
        String name = exchange(modern("2026-07-28", "tools/call", "Get", call));
        String nameMissing = exchange(modern("2026-07-28", "tools/call", null, call));
        String version =
                exchange(modern("2025-11-25", "server/discover", null, discover("2026-07-28")));
        String methodOnly = exchange(modern(null, "server/discover", null, "{}"));

        assertThat(status(method)).as("another method").isEqualTo(400);
        assertThat(body(method)).as("HeaderMismatch").contains("-32020");
        assertThat(status(name)).as("another tool").isEqualTo(400);
        assertThat(body(name)).as("HeaderMismatch").contains("-32020");
        assertThat(status(nameMissing)).as("no tool header").isEqualTo(400);
        assertThat(body(nameMissing)).as("HeaderMismatch").contains("-32020");
        assertThat(status(version)).as("another version").isEqualTo(400);
        assertThat(body(version)).as("HeaderMismatch").contains("-32020");
        assertThat(status(methodOnly)).as("a method header on a body without one").isEqualTo(400);
        assertThat(body(methodOnly)).as("HeaderMismatch").contains("-32020");
        String firstEraBody = exchange(modern(null, "tools/list", null, LIST));
        assertThat(status(firstEraBody)).as("Mcp-Method on a first-era body").isEqualTo(400);
        assertThat(body(firstEraBody)).as("HeaderMismatch").contains("-32020");
        String batch = exchange(modern("2026-07-28", "tools/call", "List", "[" + call + "]"));
        assertThat(status(batch)).as("a batch").isEqualTo(400);
        assertThat(body(batch)).as("HeaderMismatch").contains("-32020");
        String nameOnAList =
                exchange(
                        modern(
                                "2026-07-28",
                                "tools/list",
                                "List",
                                discover("2026-07-28").replace("server/discover", "tools/list")));
        assertThat(status(nameOnAList)).as("a tool name on a list").isEqualTo(400);
        assertThat(body(nameOnAList)).as("HeaderMismatch").contains("-32020");
        String nullVersion =
                exchange(
                        post(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":"
                                        + "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":null}}}",
                                "Bearer " + TOKEN));
        assertThat(status(nullVersion)).as("a version of null, without headers").isEqualTo(400);
        String noHeaders = exchange(post(discover("2026-07-28"), "Bearer " + TOKEN));
        assertThat(status(noHeaders)).as("a modern body without its headers").isEqualTo(400);
        assertThat(body(noHeaders)).as("HeaderMismatch").contains("-32020");
        assertThat(status(exchange(modern("2026-07-28", "tools/call", "List", call))))
                .as("the same call with matching headers")
                .isEqualTo(200);
    }

    // Harm: a modern client's cancel refused, so the call it ends runs on; or one of a version not
    // spoken taken in.
    @Test
    void aModernNotificationIsTakenWithoutItsVersionInMetaButNotOfAVersionNotSpoken()
            throws Exception {
        String cancel =
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}";

        assertThat(status(exchange(modern("2026-07-28", "notifications/cancelled", null, cancel))))
                .as("taken")
                .isEqualTo(202);
        String unknown = exchange(modern("2099-01-01", "notifications/cancelled", null, cancel));
        assertThat(status(unknown)).as("a version not spoken").isEqualTo(400);
        assertThat(body(unknown)).as("UnsupportedProtocolVersion").contains("-32022");
    }

    // Harm: a client of an unknown version told nothing it could fall back to.
    @Test
    void aVersionNotSpokenIsAFourHundredNamingTheVersionsThatAre() throws Exception {
        String answer =
                exchange(modern("2099-01-01", "server/discover", null, discover("2099-01-01")));

        assertThat(status(answer)).as("refused").isEqualTo(400);
        assertThat(body(answer))
                .as("UnsupportedProtocolVersion")
                .contains("-32022")
                .contains("2026-07-28");
    }

    // Harm: a client of the first era cut off by the second.
    @Test
    void aRequestOfTheFirstEraIsServedAsBefore() throws Exception {
        String current =
                "POST /mcp HTTP/1.1\r\nAuthorization: Bearer "
                        + TOKEN
                        + "\r\nMCP-Protocol-Version: 2025-11-25\r\n"
                        + "Content-Length: "
                        + LIST.length()
                        + "\r\n\r\n"
                        + LIST;

        assertThat(status(exchange(current))).as("a version it speaks").isEqualTo(200);
        assertThat(status(exchange(post(LIST, "Bearer " + TOKEN))))
                .as("no version header")
                .isEqualTo(200);
    }

    private static final String META =
            "{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private static String discover(String version) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{\"_meta\":"
                + "{\"io.modelcontextprotocol/protocolVersion\":\""
                + version
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

    private static String modern(
            @org.jspecify.annotations.Nullable String version,
            String method,
            @org.jspecify.annotations.Nullable String name,
            String json) {
        return "POST /mcp HTTP/1.1\r\nAuthorization: Bearer "
                + TOKEN
                + "\r\n"
                + (version == null ? "" : "MCP-Protocol-Version: " + version + "\r\n")
                + "Mcp-Method: "
                + method
                + "\r\n"
                + (name == null ? "" : "Mcp-Name: " + name + "\r\n")
                + "Content-Length: "
                + json.getBytes(StandardCharsets.UTF_8).length
                + "\r\n\r\n"
                + json;
    }

    private static String body(String answer) {
        return answer.substring(answer.indexOf("\r\n\r\n") + 4);
    }

    // Harm: every answered connection held until its deadline by a client that keeps its end open.
    @Test
    @org.junit.jupiter.api.Timeout(15)
    void anAnsweredConnectionIsLetGoRightAfterItsAnswerWhileTheClientStillHoldsIt()
            throws Exception {
        try (Running slow =
                        running(
                                directory.resolve("slow.sock"),
                                client -> true,
                                Duration.ofSeconds(10));
                SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(slow.socket()));
            client.write(
                    ByteBuffer.wrap(
                            post(LIST, "Bearer " + TOKEN).getBytes(StandardCharsets.UTF_8)));
            var answer = new java.io.ByteArrayOutputStream();
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            while (client.read(buffer) >= 0) {
                answer.write(buffer.array(), 0, buffer.position());
                buffer.clear();
            }
            Thread.sleep(300);

            assertThat(status(answer.toString(StandardCharsets.UTF_8)))
                    .as("answered")
                    .isEqualTo(200);
            assertThat(slow.server().pendingDeadlines())
                    .as("the server is done with it, though the client has not closed")
                    .isZero();
        }
    }

    // Harm: deadlines of finished connections piling up in memory, one per connection made.
    @Test
    void aFinishedConnectionLeavesNoDeadlineBehind() throws Exception {
        for (int i = 0; i < 20; i++) {
            exchange(post(LIST, "Bearer " + TOKEN));
        }
        // The client's read ends with the server's shutdownOutput, just before the server cancels
        // the deadline. The wait stays well below the 800 ms deadline, so one left behind is still
        // queued and seen, not run out.
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200);
        while (server.pendingDeadlines() > 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }

        assertThat(server.pendingDeadlines()).as("no deadline left queued").isZero();
    }

    // Harm: one peer opening connection after connection until the process has no descriptor left.
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void atMostSixtyFourConnectionsAreServedAtOnceAndTheNextWaitsForAPlace() throws Exception {
        List<SocketChannel> stalled = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < McpHttpServer.MAX_CONNECTIONS; i++) {
                SocketChannel each = connect();
                each.write(
                        ByteBuffer.wrap(
                                "POST /mcp HTTP/1.1\r\nX-Half"
                                        .getBytes(StandardCharsets.US_ASCII)));
                stalled.add(each);
            }
            Thread.sleep(200);
            long start = System.nanoTime();

            String answer = exchange(post(LIST, "Bearer " + TOKEN));

            assertThat(status(answer)).as("answered once a place is free").isEqualTo(200);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .as("only after a stalled connection reached its 800 ms deadline")
                    .isGreaterThan(Duration.ofMillis(400));
        } finally {
            for (SocketChannel each : stalled) {
                each.close();
            }
        }
    }

    // Harm: a task that cannot be stopped, because one client connected and never sent its request.
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void aStopWaitsNoLongerThanItsPatienceForAClientThatSendsNothing() throws Exception {
        try (Running stalled =
                        running(
                                directory.resolve("stalled.sock"),
                                client -> true,
                                Duration.ofSeconds(30));
                SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(stalled.socket()));
            while (stalled.server().freePlaces() > McpHttpServer.MAX_CONNECTIONS - 2) {
                Thread.sleep(5);
            }

            stalled.server().close();
            stalled.thread().join(5_000);

            assertThat(stalled.thread().isAlive())
                    .as("still waiting, long before the connection's 30 s deadline")
                    .isFalse();
        }
    }

    // Harm: the kernel's peer check passing another user, which no stand-in predicate would show.
    @Test
    void theKernelsPeerCheckAnswersTheOwnerAndNoOtherUser() throws Exception {
        var users = directory.getFileSystem().getUserPrincipalLookupService();
        var owner = Files.getOwner(directory);
        var root = users.lookupPrincipalByName("root");
        try (Running own =
                        running(
                                directory.resolve("own.sock"),
                                McpHttpServer.sameUserAs(owner),
                                Duration.ofSeconds(5));
                Running other =
                        running(
                                directory.resolve("other.sock"),
                                McpHttpServer.sameUserAs(root),
                                Duration.ofSeconds(5))) {
            assertThat(owner).as("the test does not run as root").isNotEqualTo(root);

            assertThat(status(exchange(own.socket(), post(LIST, "Bearer " + TOKEN), false)))
                    .as("the owner")
                    .isEqualTo(200);
            assertThat(exchange(other.socket(), post(LIST, "Bearer " + TOKEN), false))
                    .as("another user gets nothing")
                    .isEmpty();
        }
    }

    // Harm: the token printed wherever a request's head is logged or shown in an exception.
    @Test
    void aRequestsHeadNeverShowsItsHeaderValuesAsText() throws Exception {
        HttpRequestHead head =
                HttpRequestHead.read(
                        new ByteArrayInputStream(
                                ("POST /mcp HTTP/1.1\r\nAuthorization: Bearer "
                                                + TOKEN
                                                + "\r\n\r\n")
                                        .getBytes(StandardCharsets.US_ASCII)));

        assertThat(head.toString())
                .as("no token in its text")
                .doesNotContain(TOKEN)
                .doesNotContain(TOKEN.substring(0, 16));
    }

    /** A second server for one test, on a socket of its own. */
    record Running(McpHttpServer server, Thread thread, Path socket) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            server.close();
            thread.join(5_000);
        }
    }

    private Running running(
            Path at, java.util.function.Predicate<SocketChannel> peer, Duration deadline)
            throws Exception {
        BearerToken token =
                BearerToken.read(
                        new ByteArrayInputStream(
                                (TOKEN + "\n").getBytes(StandardCharsets.US_ASCII)));
        McpSession session =
                new McpSession(
                        Tool.of(VarlinkIdl.parse(StandInDaemon.tasks1())),
                        (method, parameters) -> {
                            called.add(method);
                            return Map.of();
                        },
                        "0");
        McpHttpServer started =
                new McpHttpServer(at, token, session, peer, deadline, PATIENCE, "t-1", err);
        Thread thread =
                Thread.ofPlatform()
                        .daemon()
                        .start(
                                () -> {
                                    try {
                                        started.serve();
                                    } catch (IOException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                });
        return new Running(started, thread, at);
    }

    static String post(String json, String authorization) {
        return "POST /mcp HTTP/1.1\r\nHost: porelo\r\nContent-Type: application/json\r\n"
                + (authorization == null ? "" : "Authorization: " + authorization + "\r\n")
                + "Content-Length: "
                + json.getBytes(StandardCharsets.UTF_8).length
                + "\r\n\r\n"
                + json;
    }

    private String exchange(String request) throws IOException {
        return exchange(request, false);
    }

    /** Sends a request and reads everything until the server closes. */
    private String exchange(String request, boolean halfClose) throws IOException {
        return exchange(socket, request, halfClose);
    }

    private static String exchange(Path at, String request, boolean halfClose) throws IOException {
        try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(at));
            try {
                client.write(ByteBuffer.wrap(request.getBytes(StandardCharsets.UTF_8)));
                if (halfClose) {
                    client.shutdownOutput();
                }
            } catch (IOException closed) {
                // A server that closes at once, as for a peer of another user, may do so before
                // the whole request is written: a broken pipe here, and what it sent is read below.
            }
            var answer = new java.io.ByteArrayOutputStream();
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            try {
                while (client.read(buffer) >= 0) {
                    answer.write(buffer.array(), 0, buffer.position());
                    buffer.clear();
                }
            } catch (IOException reset) {
                // A connection closed without an answer may arrive as a reset; what was read
                // stands.
            }
            return answer.toString(StandardCharsets.UTF_8);
        }
    }

    private SocketChannel connect() throws IOException {
        SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX);
        client.connect(UnixDomainSocketAddress.of(socket));
        return client;
    }

    static int status(String answer) {
        assertThat(answer).as("an HTTP answer").startsWith("HTTP/1.1 ");
        return Integer.parseInt(answer.substring(9, 12));
    }
}
