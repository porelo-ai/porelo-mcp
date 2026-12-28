package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The native executable serves as the classes do: a native image drops what it was not told it
 * needs.
 */
class NativeServeIT {

    @TempDir Path directory;

    // Harm: a native build whose peer check, token or signal handling was left out, found only on a
    // machine.
    @Test
    void serveAnswersTheOwnUserWithTheTokenAndStopsOnSigterm() throws Exception {
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            Path mcp = Files.createDirectory(directory.resolve("mcp"));
            Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
            Path socket = mcp.resolve("t.sock");
            Process process =
                    new ProcessBuilder(
                                    executable(),
                                    "serve",
                                    "--task",
                                    "porelo-walk357_t-1",
                                    "--socket",
                                    socket.toString(),
                                    "--daemon-socket",
                                    daemon.socket().toString())
                            .start();
            try (OutputStream in = process.getOutputStream()) {
                in.write((McpHttpServerTest.TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            try {
                ServeCommandTest.Started started = new ServeCommandTest.Started(process);
                started.awaitReady();

                String answer =
                        request(
                                socket,
                                McpHttpServerTest.post(
                                        McpHttpServerTest.LIST,
                                        "Bearer " + McpHttpServerTest.TOKEN));
                String refused =
                        request(
                                socket,
                                McpHttpServerTest.post(McpHttpServerTest.LIST, "Bearer wrong"));
                process.destroy();

                assertThat(McpHttpServerTest.status(answer))
                        .as("the tools, for the own user with the token")
                        .isEqualTo(200);
                assertThat(answer).as("listed from the description").contains("\"name\":\"List\"");
                assertThat(McpHttpServerTest.status(refused)).as("a wrong token").isEqualTo(401);
                assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
                assertThat(process.exitValue()).as("stopped on SIGTERM").isEqualTo(0);
                assertThat(Files.exists(socket)).as("its socket removed").isFalse();
            } finally {
                // Ended whatever an assertion above saw, so no serve outlives the test.
                process.destroyForcibly();
            }
        }
    }

    // Harm: a native stdio that writes something else than protocol, offers tools it should not,
    // names no version, or fails at its end.
    @Test
    void stdioNamesItsVersionListsOnlyTheMethodsMarkedForAgentsAndEndsWithItsInput()
            throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "McpMethods",
                        (parameters, replies) ->
                                replies.last(StdioCommandTest.never(java.util.List.of("Panic"))));
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            Process process =
                    new ProcessBuilder(
                                    executable(),
                                    "tasks",
                                    "--daemon-socket",
                                    daemon.socket().toString())
                            .start();
            try (OutputStream in = process.getOutputStream()) {
                String initialize =
                        ContractToolsTest.request(
                                1,
                                "initialize",
                                Map.of(
                                        "protocolVersion",
                                        "2025-11-25",
                                        "capabilities",
                                        Map.of(),
                                        "clientInfo",
                                        Map.of("name", "test", "version", "0")));
                String list = ContractToolsTest.request(2, "tools/list", Map.of());
                in.write((initialize + "\n" + list + "\n").getBytes(StandardCharsets.UTF_8));
            }
            String out =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it ends with its input").isTrue();
            assertThat(process.exitValue()).as("and exits 0 then").isZero();
            List<String> lines = out.lines().toList();
            assertThat(lines).as("one line of protocol per request").hasSize(2);
            @SuppressWarnings("unchecked")
            Map<String, Object> initialized =
                    (Map<String, Object>)
                            org.fuin.porelo.contracts.base.Json.parseDecimals(lines.get(0));
            @SuppressWarnings("unchecked")
            Map<String, Object> answer =
                    (Map<String, Object>)
                            org.fuin.porelo.contracts.base.Json.parseDecimals(lines.get(1));
            assertThat(
                            ((Map<?, ?>) ((Map<?, ?>) initialized.get("result")).get("serverInfo"))
                                    .get("version"))
                    .as("the version the build gave it")
                    .isEqualTo(System.getProperty("mcp.version"));
            assertThat(StdioCommandTest.toolNames(answer))
                    .as("the calls the document marks for agents")
                    .containsExactlyElementsOf(StandInDaemon.meantIn(StandInDaemon.document()));
        }
    }

    // Harm: a native build that lacks a part of the exporter records nothing, and nobody is told.
    @Test
    void aCallsSpanMeasureAndTraceReachTheCollectorTheEnvironmentNames() throws Exception {
        Map<String, String> sent = new java.util.concurrent.ConcurrentHashMap<>();
        var collector =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress(
                                java.net.InetAddress.getLoopbackAddress(), 0),
                        0);
        collector.createContext(
                "/",
                exchange -> {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    if ("gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
                        body =
                                new java.util.zip.GZIPInputStream(
                                                new java.io.ByteArrayInputStream(body))
                                        .readAllBytes();
                    }
                    sent.merge(
                            exchange.getRequestURI().getPath(),
                            new String(body, StandardCharsets.ISO_8859_1),
                            String::concat);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });
        collector.start();
        Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "McpMethods",
                        (parameters, replies) ->
                                replies.last(StdioCommandTest.never(List.of("Panic"))),
                        "List",
                        (parameters, replies) -> replies.last(Map.of("tasks", List.of())));
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            ProcessBuilder builder =
                    new ProcessBuilder(
                            executable(), "tasks", "--daemon-socket", daemon.socket().toString());
            builder.environment().remove("OTEL_SDK_DISABLED");
            builder.environment()
                    .put(
                            "OTEL_EXPORTER_OTLP_ENDPOINT",
                            "http://127.0.0.1:" + collector.getAddress().getPort());
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = builder.start();
            try (OutputStream in = process.getOutputStream()) {
                in.write(
                        (ContractToolsTest.request(1, "tools/call", Map.of("name", "List")) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
            }
            String out =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it ends with its input").isTrue();
            assertThat(out).as("the call is answered").contains("\"isError\":false");
            assertThat(sent.get("/v1/traces"))
                    .as("the span and its service")
                    .contains("tools/call List")
                    .contains("porelo-mcp");
            assertThat(sent.get("/v1/metrics"))
                    .as("the duration")
                    .contains("mcp.server.operation.duration");
            assertThat(
                            daemon.received.stream()
                                    .filter(each -> each.getKey().equals("List"))
                                    .findFirst()
                                    .orElseThrow()
                                    .getValue()
                                    .header("traceparent"))
                    .as("the daemon gets the trace")
                    .isNotNull();
        } finally {
            collector.stop(0);
        }
    }

    // Harm: a collector that takes connections and never answers holds a call back, or holds the
    // stop until porelod kills the process.
    @Test
    void aCollectorThatNeverAnswersHoldsNeitherACallNorTheStop() throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of("List", (parameters, replies) -> replies.last(Map.of("tasks", List.of())));
        try (var silent =
                        new java.net.ServerSocket(
                                0, 50, java.net.InetAddress.getLoopbackAddress());
                var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            Path mcp = Files.createDirectory(directory.resolve("mcp"));
            Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
            Path socket = mcp.resolve("t.sock");
            ProcessBuilder builder =
                    new ProcessBuilder(
                            executable(),
                            "serve",
                            "--task",
                            "porelo-walk357_t-1",
                            "--socket",
                            socket.toString(),
                            "--daemon-socket",
                            daemon.socket().toString());
            builder.environment().remove("OTEL_SDK_DISABLED");
            builder.environment()
                    .put(
                            "OTEL_EXPORTER_OTLP_ENDPOINT",
                            "http://127.0.0.1:" + silent.getLocalPort());
            Process process = builder.start();
            try (OutputStream in = process.getOutputStream()) {
                in.write((McpHttpServerTest.TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            try {
                new ServeCommandTest.Started(process).awaitReady();

                String answer =
                        request(
                                socket,
                                McpHttpServerTest.post(
                                        ContractToolsTest.request(
                                                1, "tools/call", Map.of("name", "List")),
                                        "Bearer " + McpHttpServerTest.TOKEN));
                process.destroy();

                assertThat(answer).as("the call is answered").contains("\"isError\":false");
                assertThat(process.waitFor(9, TimeUnit.SECONDS))
                        .as("it exits below the ten seconds porelod gives it")
                        .isTrue();
                assertThat(process.exitValue()).as("stopped on SIGTERM").isZero();
            } finally {
                process.destroyForcibly();
            }
        }
    }

    // Harm: a native build whose planner client - its sockets, its HTTP - was left out.
    @Test
    void plannerOffersThePlannersOperationsMarkedForAgentsAndCallsThem() throws Exception {
        String described = PlannerCommandTest.description();
        try (StandInPlanner planner = new StandInPlanner(directory)) {
            planner.openApi = described;
            planner.body = "{\"id\":\"p#1\"}";
            Path runtime = planner.runtime();

            PlannerCommandTest.Ran ran =
                    PlannerCommandTest.run(
                            List.of(executable(), "planner"),
                            runtime,
                            ContractToolsTest.request(1, "tools/list", Map.of()),
                            ContractToolsTest.request(
                                    2,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getIssue",
                                            "arguments",
                                            Map.of("project", "p", "issue", "p#1"))));

            assertThat(StdioCommandTest.toolNames(ran.answers().get(0)))
                    .as("the operations marked for agents: %s", ran.err())
                    .containsExactlyInAnyOrderElementsOf(PlannerCommandTest.meant(described));
            assertThat(((Map<?, ?>) ran.answers().get(1).get("result")).get("structuredContent"))
                    .as("the planner's answer")
                    .isEqualTo(Map.of("id", "p#1"));
            assertThat(planner.seen)
                    .as("every request on the person's socket, none on the tasks'")
                    .allMatch(line -> line.startsWith("planner "));
            assertThat(planner.seen)
                    .as("the call went to the issue's path, its segment encoded")
                    .anyMatch(line -> line.startsWith("planner GET /projects/p/issues/p%231 "));
            assertThat(ran.code()).as("the process ended well: %s", ran.err()).isZero();
        }
    }

    // Harm: a native build whose task signer or planner routing was left out, found only on a
    // machine.
    @Test
    void serveOffersThePlannerSignedByTheTaskKeyWhenTheDaemonSignsForIt() throws Exception {
        List<Process> processes = new java.util.ArrayList<>();
        try {
            ServeCommandTest.servesThePlannerSignedByTheTaskKey(
                    directory, List.of(executable()), processes);
        } finally {
            for (Process process : processes) {
                process.destroyForcibly();
            }
        }
    }

    // Harm: a connection that arrives as the server starts and is never answered, since the JDK's
    // default poller can lose a wake-up in a native image.
    @Test
    void connectionsAreWaitedForByPollersOnOrdinaryThreads() throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of("List", (parameters, replies) -> replies.awaitGone());
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            Path mcp = Files.createDirectory(directory.resolve("mcp"));
            Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
            Path socket = mcp.resolve("t.sock");
            Process process =
                    new ProcessBuilder(
                                    executable(),
                                    "serve",
                                    "--task",
                                    "porelo-walk357_t-1",
                                    "--socket",
                                    socket.toString(),
                                    "--daemon-socket",
                                    daemon.socket().toString())
                            .start();
            try (OutputStream in = process.getOutputStream()) {
                in.write((McpHttpServerTest.TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            try (SocketChannel waiting = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                new ServeCommandTest.Started(process).awaitReady();

                // While its call waits, the watch of its client waits in the poller.
                waiting.connect(UnixDomainSocketAddress.of(socket));
                waiting.write(
                        ByteBuffer.wrap(
                                McpHttpServerTest.post(
                                                ContractToolsTest.request(
                                                        1, "tools/call", Map.of("name", "List")),
                                                "Bearer " + McpHttpServerTest.TOKEN)
                                        .getBytes(StandardCharsets.UTF_8)));

                assertThat(pollers(process))
                        .as("the threads that wait for the sockets")
                        .anyMatch(name -> name.startsWith("Read-Poller"))
                        .noneMatch(name -> name.startsWith("MasterPoller"));
            } finally {
                process.destroyForcibly();
            }
        }
    }

    // Harm: a hang of porelo-mcp nobody can look into, or a look at it that ends every call under
    // way.
    @Test
    void sigquitShowsWhereAWaitingCallStandsAndTheProcessServesOn() throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of("List", (parameters, replies) -> replies.awaitGone());
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            Path mcp = Files.createDirectory(directory.resolve("mcp"));
            Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
            Path socket = mcp.resolve("t.sock");
            Process process =
                    new ProcessBuilder(
                                    executable(),
                                    "serve",
                                    "--task",
                                    "porelo-walk357_t-1",
                                    "--socket",
                                    socket.toString(),
                                    "--daemon-socket",
                                    daemon.socket().toString())
                            .start();
            try (OutputStream in = process.getOutputStream()) {
                in.write((McpHttpServerTest.TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            try (SocketChannel waiting = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                ServeCommandTest.Started started = new ServeCommandTest.Started(process);
                started.awaitReady();
                waiting.connect(UnixDomainSocketAddress.of(socket));
                waiting.write(
                        ByteBuffer.wrap(
                                McpHttpServerTest.post(
                                                ContractToolsTest.request(
                                                        1, "tools/call", Map.of("name", "List")),
                                                "Bearer " + McpHttpServerTest.TOKEN)
                                        .getBytes(StandardCharsets.UTF_8)));
                awaitCall(daemon);

                quit(process);
                String dump = awaitDump(started);
                String answer =
                        request(
                                socket,
                                McpHttpServerTest.post(
                                        McpHttpServerTest.LIST,
                                        "Bearer " + McpHttpServerTest.TOKEN));
                process.destroy();

                assertThat(dump).as("where the call waits").contains("SocketDaemon.call");
                assertThat(McpHttpServerTest.status(answer)).as("it serves on").isEqualTo(200);
                assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
                assertThat(process.exitValue()).as("still stopped by SIGTERM").isZero();
                assertThat(started.output()).as("no dump on standard output").isEqualTo("ready\n");
            } finally {
                process.destroyForcibly();
            }
        }
    }

    // Harm: the native executable alone lacking what the library needs, so that a call made while
    // porelod restarts ends it, or none is refused while porelod is down.
    @Test
    void aCallIsTriedAgainAndADaemonThatIsDownIsAnsweredForAtOnce() throws Exception {
        Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "List",
                        (parameters, replies) -> replies.last(Map.of("tasks", List.of())),
                        "Show",
                        (parameters, replies) -> replies.breakOff());
        StandInDaemon first = new StandInDaemon(directory, StandInDaemon.document(), methods);
        Path mcp = Files.createDirectory(directory.resolve("mcp"));
        Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
        Path socket = mcp.resolve("t.sock");
        Process process =
                new ProcessBuilder(
                                executable(),
                                "serve",
                                "--task",
                                "porelo-walk357_t-1",
                                "--socket",
                                socket.toString(),
                                "--daemon-socket",
                                first.socket().toString())
                        .start();
        try (OutputStream in = process.getOutputStream()) {
            in.write((McpHttpServerTest.TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        try {
            ServeCommandTest.Started started = new ServeCommandTest.Started(process);
            started.awaitReady();
            first.close();
            var waiting =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> called(socket, "List"));
            started.awaitError("List: try 1 failed");
            try (var back = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
                assertThat(waiting.get(20, TimeUnit.SECONDS))
                        .as("answered once porelod is back")
                        .contains("structuredContent");
                for (int i = 0; i < 5; i++) {
                    called(socket, "Show");
                }

                assertThat(called(socket, "List"))
                        .as("refused after five calls without an answer")
                        .contains("5 calls in a row");
                assertThat(back.calls).as("and not sent").hasSize(6);
            }
        } finally {
            first.close();
            process.destroyForcibly();
        }
    }

    private static String called(Path socket, String tool) {
        try {
            return request(
                    socket,
                    McpHttpServerTest.post(
                            ContractToolsTest.request(1, "tools/call", Map.of("name", tool)),
                            "Bearer " + McpHttpServerTest.TOKEN));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    // Harm: a client over stdio that reads a line of the dump as a message and ends the session.
    @Test
    void sigquitWritesNothingButProtocolToTheStandardOutputOfStdio() throws Exception {
        CountDownLatch answered = new CountDownLatch(1);
        Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "McpMethods",
                        (parameters, replies) ->
                                replies.last(StdioCommandTest.never(List.of("Panic"))),
                        "List",
                        (parameters, replies) -> {
                            try {
                                answered.await(20, TimeUnit.SECONDS);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                            replies.last(Map.of("tasks", List.of()));
                        });
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods)) {
            Process process =
                    new ProcessBuilder(
                                    executable(),
                                    "tasks",
                                    "--daemon-socket",
                                    daemon.socket().toString())
                            .start();
            try (OutputStream in = process.getOutputStream()) {
                ServeCommandTest.Started started = new ServeCommandTest.Started(process);
                in.write(
                        (ContractToolsTest.request(1, "tools/call", Map.of("name", "List")) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                in.flush();
                awaitCall(daemon);

                quit(process);
                String dump = awaitDump(started);
                in.write(
                        (ContractToolsTest.request(2, "tools/list", Map.of()) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                in.close();
                answered.countDown();

                assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it ends").isTrue();
                assertThat(process.exitValue()).as("with its input, well").isZero();
                assertThat(dump).as("where the call waits").contains("SocketDaemon.call");
                assertThat(started.output().lines().toList())
                        .as("the two answers and nothing else")
                        .hasSize(2)
                        .allSatisfy(
                                line ->
                                        assertThat(line)
                                                .startsWith("{")
                                                .contains("\"jsonrpc\":\"2.0\"")
                                                .contains("\"result\""));
            } finally {
                answered.countDown();
                process.destroyForcibly();
            }
        }
    }

    private static void awaitCall(StandInDaemon daemon) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (daemon.calls.stream().noneMatch(call -> call.getKey().equals("List"))) {
            assertThat(System.nanoTime()).as("the call reaches the daemon").isLessThan(end);
            Thread.sleep(20);
        }
    }

    private static void quit(Process process) throws Exception {
        Process kill = new ProcessBuilder("kill", "-QUIT", Long.toString(process.pid())).start();
        assertThat(kill.waitFor()).as("the signal was sent").isZero();
    }

    /** What standard error holds once the waiting call is in it, or after a while without it. */
    private static String awaitDump(ServeCommandTest.Started started) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String errors = started.errors();
        while (!errors.contains("SocketDaemon.call")
                && started.process.isAlive()
                && System.nanoTime() < end) {
            Thread.sleep(50);
            errors = started.errors();
        }
        assertThat(started.process.isAlive()).as("alive after SIGQUIT: %s", errors).isTrue();
        return errors;
    }

    /**
     * The process's poller threads by the kernel's names, once the one for reads or a master runs.
     */
    private static List<String> pollers(Process process) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        List<String> names = List.of();
        while (System.nanoTime() < end) {
            names = new java.util.ArrayList<>();
            try (var threads =
                    Files.newDirectoryStream(Path.of("/proc/" + process.pid() + "/task"))) {
                for (Path thread : threads) {
                    try {
                        names.add(Files.readString(thread.resolve("comm")).strip());
                    } catch (java.io.IOException ex) {
                        // The thread ended between the listing and the look at it.
                    }
                }
            }
            if (names.stream().anyMatch(name -> name.matches("(Read-|Master)Poller.*"))) {
                return names;
            }
            Thread.sleep(20);
        }
        return names;
    }

    static String executable() {
        return System.getProperty("mcp.executable");
    }

    private static String request(Path socket, String request) throws Exception {
        try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(socket));
            client.write(ByteBuffer.wrap(request.getBytes(StandardCharsets.UTF_8)));
            return new String(
                    Channels.newInputStream(client).readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
