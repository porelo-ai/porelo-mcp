package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code porelo-mcp serve} as the daemon starts it: in a process of its own, by the binding's order
 * and exit codes.
 */
class ServeCommandTest {

    static final String TOKEN = McpHttpServerTest.TOKEN;

    @TempDir Path directory;

    // Harm: a refused start leaving a socket behind, or never saying to the daemon that it was
    // refused.
    @Test
    void aTokenThatIsRefusedExitsTwoBeforeAnySocketIsBound() throws Exception {
        List<String> refused =
                List.of(
                        "",
                        "short\n",
                        TOKEN,
                        TOKEN.replace('0', ' ') + "\n",
                        TOKEN + "\u0001\n",
                        "a".repeat(1024) + "\n");
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            for (String token : refused) {
                Path socket = mcpDirectory().resolve("t.sock");
                Started started = start(socket, daemon.socket(), token);

                assertThat(started.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
                assertThat(started.process.exitValue())
                        .as("token %s exits 2", token.length())
                        .isEqualTo(2);
                assertThat(Files.exists(socket)).as("no socket bound").isFalse();
                assertThat(started.output()).as("no ready").doesNotContain("ready");
            }
        }
    }

    // Harm: the token leaking into a log, an error or a command line, where other readers find it.
    @Test
    void theTokenAppearsInNoOutputAndNoCommandLine() throws Exception {
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            Path socket = mcpDirectory().resolve("t.sock");
            Started started = start(socket, daemon.socket(), TOKEN + "\n");
            started.awaitReady();

            String commandLine =
                    Files.readString(Path.of("/proc/" + started.process.pid() + "/cmdline"));
            String environment =
                    new String(
                            Files.readAllBytes(
                                    Path.of("/proc/" + started.process.pid() + "/environ")),
                            StandardCharsets.ISO_8859_1);
            started.process.destroy();
            started.process.waitFor(20, TimeUnit.SECONDS);

            assertThat(commandLine).as("not in the command line").doesNotContain(TOKEN);
            assertThat(environment).as("not in the environment").doesNotContain(TOKEN);
            assertThat(started.output() + started.errors())
                    .as("not in any output, not even in part")
                    .doesNotContain(TOKEN)
                    .doesNotContain(TOKEN.substring(0, 16));
        }
    }

    // Harm: a daemon told the server is up when it could never reach the daemon; a socket left
    // after that.
    @Test
    void anUnreachableDaemonExitsThreeBeforeReadyWithNoSocketBound() throws Exception {
        Path socket = mcpDirectory().resolve("t.sock");
        Started started =
                start(
                        socket,
                        directory.resolve("no-daemon.sock"),
                        TOKEN + "\n",
                        "--limits",
                        "services=0.1");

        assertThat(started.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
        assertThat(started.process.exitValue()).as("the daemon unreachable").isEqualTo(3);
        assertThat(Files.exists(socket)).as("no socket bound").isFalse();
        assertThat(started.output()).as("no ready").doesNotContain("ready");
        assertThat(started.errors()).as("names the socket it tried").contains("no-daemon.sock");
    }

    // Harm: someone's file at the socket's path replaced, or a socket in a directory others can
    // enter.
    @Test
    void anExistingPathOrAnOpenDirectoryExitsTwoAndIsLeftAsItWas() throws Exception {
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            Path socket = mcpDirectory().resolve("t.sock");
            Files.writeString(socket, "somebody's file");
            Started onAFile = start(socket, daemon.socket(), TOKEN + "\n");
            assertThat(onAFile.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
            assertThat(onAFile.process.exitValue()).as("refused on an existing path").isEqualTo(2);
            assertThat(Files.readString(socket)).as("left as it was").isEqualTo("somebody's file");

            Path open = Files.createDirectory(directory.resolve("open"));
            Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-xr-x"));
            Started inOpen = start(open.resolve("t.sock"), daemon.socket(), TOKEN + "\n");
            assertThat(inOpen.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
            assertThat(inOpen.process.exitValue()).as("a directory of mode 0755").isEqualTo(2);
            assertThat(inOpen.errors()).as("names the mode it found").contains("rwxr-xr-x");
        }
    }

    // Harm: a process another program could reach over the network, or a stop read by the daemon as
    // a failure.
    @Test
    void itServesWithNoTcpSocketAndStopsCleanlyOnSigterm() throws Exception {
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            Path socket = mcpDirectory().resolve("t.sock");
            Started started = start(socket, daemon.socket(), TOKEN + "\n");
            started.awaitReady();
            long pid = started.process.pid();

            String answer =
                    request(
                            socket,
                            McpHttpServerTest.post(McpHttpServerTest.LIST, "Bearer " + TOKEN));
            assertThat(McpHttpServerTest.status(answer))
                    .as("the kernel's peer check lets the person's own user in")
                    .isEqualTo(200);
            List<Long> tcp = tcpSockets(pid);
            assertThat(socketInodes(pid))
                    .as("the check sees the process's sockets at all")
                    .isNotEmpty();
            started.process.destroy();

            assertThat(tcp).as("no socket of the process is a TCP socket").isEmpty();
            assertThat(started.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
            assertThat(started.process.exitValue()).as("stopped on SIGTERM").isEqualTo(0);
            assertThat(Files.exists(socket)).as("its own socket removed").isFalse();
        }
    }

    // Harm: an agent that reads half an answer, and cannot tell what its call did, because the task
    // was stopped just then.
    @Test
    @org.junit.jupiter.api.Timeout(60)
    void anAnswerUnderWayWhenTheStopComesIsStillWrittenWhole() throws Exception {
        // Larger than a socket's buffer, so the server still writes while its client reads.
        String large = "x".repeat(1_000_000);
        Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "List",
                        (parameters, replies) ->
                                replies.last(
                                        Map.of(
                                                "tasks",
                                                List.of(Map.of("name", large)),
                                                "unrecognized",
                                                List.of())));
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), methods);
                var client =
                        java.nio.channels.SocketChannel.open(
                                java.net.StandardProtocolFamily.UNIX)) {
            Path socket = mcpDirectory().resolve("t.sock");
            Started started = start(socket, daemon.socket(), TOKEN + "\n");
            started.awaitReady();
            client.connect(java.net.UnixDomainSocketAddress.of(socket));
            String call =
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"List\",\"arguments\":{}}}";
            client.write(
                    java.nio.ByteBuffer.wrap(
                            McpHttpServerTest.post(call, "Bearer " + TOKEN)
                                    .getBytes(StandardCharsets.UTF_8)));
            java.io.InputStream in = java.nio.channels.Channels.newInputStream(client);
            int first = in.read();
            started.process.destroy();
            // A process that does not wait for its answer is gone by now, and the rest with it.
            assertThat(started.process.waitFor(500, TimeUnit.MILLISECONDS))
                    .as("exited while its answer was still being read")
                    .isFalse();
            String answer = (char) first + new String(in.readAllBytes(), StandardCharsets.UTF_8);

            int body = answer.indexOf("\r\n\r\n") + 4;
            var length =
                    java.util.regex.Pattern.compile("Content-Length: (\\d+)\r\n").matcher(answer);
            assertThat(length.find()).as("the answer says its length").isTrue();
            assertThat(Integer.parseInt(length.group(1)))
                    .as("the answer holds the daemon's reply")
                    .isGreaterThan(large.length());
            assertThat(answer.length() - body)
                    .as("every byte the answer announced")
                    .isEqualTo(Integer.parseInt(length.group(1)));
            assertThat(started.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
            assertThat(started.process.exitValue()).as("stopped on SIGTERM").isEqualTo(0);
        }
    }

    // Harm: a slow network met only by a new build, because the services factor porelod hands on
    // never reaches the connection's deadline.
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aStalledPeerIsClosedAfterTheDeadlineTimesTheServicesFactor() throws Exception {
        try (var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            Path socket = mcpDirectory().resolve("t.sock");
            Started started =
                    start(socket, daemon.socket(), TOKEN + "\n", "--limits", "services=0.1");
            started.awaitReady();

            long begun = System.nanoTime();
            try (var stalled =
                    java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
                stalled.connect(java.net.UnixDomainSocketAddress.of(socket));
                stalled.write(
                        java.nio.ByteBuffer.wrap(
                                "POST /mcp HTTP/1.1\r\nX-Half"
                                        .getBytes(StandardCharsets.US_ASCII)));
                java.nio.channels.Channels.newInputStream(stalled).readAllBytes();
            }
            Duration took = Duration.ofNanos(System.nanoTime() - begun);

            assertThat(took)
                    .as("closed after 30 s times 0.1, not after 30 s")
                    .isBetween(Duration.ofMillis(2_500), Duration.ofSeconds(15));
        }
    }

    // Harm: a task's run that spends its time waiting for a porelod that hangs, since the factors
    // never reach the limits of the daemon's calls.
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aCallTheDaemonNeverAnswersIsRefusedAfterItsLimitTimesTheServicesFactor() throws Exception {
        try (var daemon =
                new StandInDaemon(
                        directory,
                        StandInDaemon.document(),
                        Map.of("List", (parameters, replies) -> replies.awaitGone()))) {
            Path socket = mcpDirectory().resolve("t.sock");
            Started started =
                    start(socket, daemon.socket(), TOKEN + "\n", "--limits", "services=0.1");
            started.awaitReady();

            String answer =
                    request(
                            socket,
                            McpHttpServerTest.post(
                                    ContractToolsTest.request(
                                            1, "tools/call", Map.of("name", "List")),
                                    "Bearer " + TOKEN));

            assertThat(answer)
                    .as("refused after 30 s times 0.1")
                    .contains("porelod did not answer within 3 seconds");
        }
    }

    // Harm: a task's process that never offers the planner its project allows, or calls it
    // unsigned by the task's key.
    @Test
    void onASocketThatSignsForThePlannerItServesThePlannersToolsSignedByTheTaskKey()
            throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        servesThePlannerSignedByTheTaskKey(
                directory,
                List.of(java, "-cp", System.getProperty("java.class.path"), Main.class.getName()),
                processes);
    }

    // Harm: a task whose project file never allowed the planner reaching it all the same.
    @Test
    void onASocketThatDoesNotSignForThePlannerNoPlannerToolIsListed() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(directory);
                var daemon = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            planner.openApi = PlannerCommandTest.description();
            Path runtime = planner.runtime();
            Path socket = mcpDirectory().resolve("t.sock");
            Started started =
                    start(
                            socket,
                            daemon.socket(),
                            TOKEN + "\n",
                            Map.of("XDG_RUNTIME_DIR", runtime.toString()));
            started.awaitReady();

            String answer =
                    request(
                            socket,
                            McpHttpServerTest.post(McpHttpServerTest.LIST, "Bearer " + TOKEN));

            assertThat(answer).as("the daemon's tools").contains("\"name\":\"Start\"");
            assertThat(answer).as("no planner tool").doesNotContain("\"name\":\"getStory\"");
            assertThat(answer)
                    .as("no status tool either")
                    .doesNotContain("\"name\":\"" + TaskTools.STATUS + "\"");
            assertThat(planner.seen).as("the planner never asked").isEmpty();
        }
    }

    /**
     * Starts {@code serve} by the given command on a daemon socket that serves {@code SignFor},
     * beside a planner that verifies with {@code ssh-keygen}, and checks that the planner's tools
     * are listed without a project and a call reaches the principal's project signed by the task's
     * key.
     */
    static void servesThePlannerSignedByTheTaskKey(
            Path directory, List<String> program, List<Process> processes) throws Exception {
        servesThePlannerSignedByTheTaskKey(
                directory, program, processes, StandInDaemon.signing(), true);
    }

    // Harm: a project that lists the planner under signed but has no mcp section never reaching
    // its planner, or its task offered daemon tools its project never granted.
    @Test
    void onASocketThatCarriesSignForAloneItServesThePlannersToolsOnly() throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        servesThePlannerSignedByTheTaskKey(
                directory,
                List.of(java, "-cp", System.getProperty("java.class.path"), Main.class.getName()),
                processes,
                StandInDaemon.signForAlone(),
                false);
    }

    // Harm: the principal Porelo names never read, so a task with a short name stays without the
    // planner's tools.
    @Test
    void aTaskWithAShortNameIsServedByThePrincipalPoreloNames() throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        servesThePlannerSignedByTheTaskKey(
                directory,
                List.of(java, "-cp", System.getProperty("java.class.path"), Main.class.getName()),
                processes,
                StandInDaemon.signing(),
                true,
                "porelo-w_t",
                Map.of(TaskSigner.TASK_PRINCIPAL, "task:walk357:t-1"));
    }

    // Harm: a principal that names no task taken for none, and the weaker check made in silence.
    @ParameterizedTest
    @ValueSource(strings = {"", "walk357:t-1", "task:walk357:t_1", "task:walk357:t-1\nready"})
    void aPrincipalThatNamesNoTaskExitsTwoBeforeReady(String principal) throws Exception {
        Path socket = mcpDirectory().resolve("t.sock");
        Started started =
                start(
                        socket,
                        directory.resolve("no-daemon.sock"),
                        TOKEN + "\n",
                        Map.of(TaskSigner.TASK_PRINCIPAL, principal));

        assertThat(started.process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
        assertThat(started.process.exitValue()).as("refused").isEqualTo(2);
        assertThat(started.output()).as("no ready").doesNotContain("ready");
        assertThat(started.errors()).as("names the variable").contains(TaskSigner.TASK_PRINCIPAL);
    }

    /**
     * As above, on a daemon socket that describes {@code described}; {@code daemonTools} says
     * whether the daemon's own tools are listed beside the planner's.
     */
    static void servesThePlannerSignedByTheTaskKey(
            Path directory,
            List<String> program,
            List<Process> processes,
            String described,
            boolean daemonTools)
            throws Exception {
        servesThePlannerSignedByTheTaskKey(
                directory,
                program,
                processes,
                described,
                daemonTools,
                "porelo-walk357_t-1",
                Map.of());
    }

    /** As above, for the given container, with more variables in the process's environment. */
    private static void servesThePlannerSignedByTheTaskKey(
            Path directory,
            List<String> program,
            List<Process> processes,
            String described,
            boolean daemonTools,
            String container,
            Map<String, String> environment)
            throws Exception {
        Path keyDirectory =
                PlannerCommandTest.owned(Files.createDirectory(directory.resolve("keys")));
        TaskKeys keys = new TaskKeys(keyDirectory, "task:walk357:t-1");
        try (StandInPlanner planner = new StandInPlanner(directory);
                var daemon =
                        new StandInDaemon(
                                directory,
                                described,
                                Map.of(
                                        "SignFor",
                                        keys.signFor(),
                                        PlannerGrant.NAME,
                                        StandInDaemon.granting("getStory"::equals)))) {
            planner.openApi = PlannerCommandTest.description();
            planner.certifiers = keys.allowed();
            planner.scratch = Files.createDirectory(directory.resolve("scratch"));
            planner.body = "{\"id\":\"story-a\"}";
            Path runtime = planner.runtime();
            Path mcp = PlannerCommandTest.owned(Files.createDirectory(directory.resolve("mcp")));
            Path socket = mcp.resolve("t.sock");
            List<String> command = new ArrayList<>(program);
            command.addAll(
                    List.of(
                            "serve",
                            "--task",
                            container,
                            "--socket",
                            socket.toString(),
                            "--daemon-socket",
                            daemon.socket().toString()));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment()
                    .keySet()
                    .removeIf(name -> !name.equals("PATH") && !name.equals("HOME"));
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            builder.environment().putAll(environment);
            Process process = builder.start();
            processes.add(process);
            try (OutputStream in = process.getOutputStream()) {
                in.write((TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            Started started = new Started(process);
            started.awaitReady();

            String listed =
                    request(
                            socket,
                            McpHttpServerTest.post(McpHttpServerTest.LIST, "Bearer " + TOKEN));
            planner.release = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<String> answer =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread calling =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            answer.set(
                                                    request(
                                                            socket,
                                                            McpHttpServerTest.post(
                                                                    TaskPlannerTest.call(
                                                                            2,
                                                                            "getStory",
                                                                            Map.of(
                                                                                    "story",
                                                                                    "story-a")),
                                                                    "Bearer " + TOKEN)));
                                        } catch (IOException ex) {
                                            answer.set(ex.toString());
                                        }
                                    });
            boolean arrived = planner.arrived.await(20, TimeUnit.SECONDS);
            // Read while the planner holds the call open, so a connection of the call's own shows.
            List<Long> sockets = socketInodes(process.pid());
            List<Long> tcp = tcpSockets(process.pid());
            planner.release.countDown();
            calling.join(java.time.Duration.ofSeconds(20));
            String called = answer.get();
            process.destroy();

            assertThat(arrived).as("the call reached the planner: %s", started.errors()).isTrue();
            assertThat(sockets).as("the check sees the process's sockets at all").isNotEmpty();
            assertThat(tcp).as("no TCP socket while a planner call is open").isEmpty();

            assertThat(listed)
                    .as("the planner's tools: %s", started.errors())
                    .contains("\"name\":\"getStory\"")
                    .doesNotContain("\"name\":\"listStories\"")
                    .doesNotContain("\"name\":\"" + PlannerGrant.NAME + "\"")
                    .doesNotContain("\"name\":\"" + TaskTools.STATUS + "\"")
                    .doesNotContain("\"name\":\"" + TaskSigner.NAME + "\"");
            if (daemonTools) {
                assertThat(listed)
                        .as("the daemon's tools beside them")
                        .contains("\"name\":\"Start\"");
            } else {
                assertThat(listed)
                        .as("no daemon tool on a socket that carries SignFor alone")
                        .doesNotContain("\"name\":\"Start\"")
                        .doesNotContain("\"name\":\"List\"");
            }
            assertThat(called)
                    .as("the planner's answer: %s", started.errors())
                    .contains("\"isError\":false")
                    .contains("story-a");
            assertThat(planner.seen)
                    .as("every request on the tasks' socket, none on the person's")
                    .allMatch(line -> line.startsWith("tasks "));
            assertThat(planner.seen)
                    .as("the call reaches the principal's project")
                    .anyMatch(
                            seen ->
                                    seen.startsWith(
                                            "tasks GET /projects/walk357/stories/story-a "));
            assertThat(planner.callers)
                    .as("every request verified for the task's principal")
                    .isNotEmpty()
                    .containsOnly("task:walk357:t-1");
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it exits").isTrue();
            assertThat(process.exitValue()).as("stopped on SIGTERM").isEqualTo(0);
        }
    }

    private static String request(Path socket, String request) throws IOException {
        try (var client =
                java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            client.connect(java.net.UnixDomainSocketAddress.of(socket));
            client.write(java.nio.ByteBuffer.wrap(request.getBytes(StandardCharsets.UTF_8)));
            return new String(
                    java.nio.channels.Channels.newInputStream(client).readAllBytes(),
                    StandardCharsets.UTF_8);
        }
    }

    /** The inodes of the process's socket descriptors that its network namespace lists as TCP. */
    static List<Long> tcpSockets(long pid) throws IOException {
        List<Long> sockets = socketInodes(pid);
        List<Long> tcp = new ArrayList<>();
        for (String table : List.of("tcp", "tcp6")) {
            for (String line : Files.readAllLines(Path.of("/proc/" + pid + "/net/" + table))) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length > 9
                        && fields[9].chars().allMatch(Character::isDigit)
                        && sockets.contains(Long.parseLong(fields[9]))) {
                    tcp.add(Long.parseLong(fields[9]));
                }
            }
        }
        return tcp;
    }

    static List<Long> socketInodes(long pid) throws IOException {
        List<Long> inodes = new ArrayList<>();
        try (var fds = Files.list(Path.of("/proc/" + pid + "/fd"))) {
            for (Path fd : fds.toList()) {
                try {
                    String target = Files.readSymbolicLink(fd).toString();
                    if (target.startsWith("socket:[")) {
                        inodes.add(Long.parseLong(target.substring(8, target.length() - 1)));
                    }
                } catch (IOException gone) {
                    // A descriptor closed while listed.
                }
            }
        }
        return inodes;
    }

    private Path mcpDirectory() throws IOException {
        Path mcp = Files.createTempDirectory(directory, "mcp");
        Files.setPosixFilePermissions(mcp, PosixFilePermissions.fromString("rwx------"));
        return mcp;
    }

    /** Every process a test started, ended after it whatever the test saw. */
    private final java.util.List<Process> processes = new java.util.ArrayList<>();

    // Harm: a serve that a failing test never stopped, left listening on the machine for good.
    @AfterEach
    void endEveryProcessStarted() throws InterruptedException {
        for (Process process : processes) {
            process.destroyForcibly();
            process.waitFor(20, TimeUnit.SECONDS);
        }
    }

    private Started start(Path socket, Path daemonSocket, String token, String... more)
            throws IOException {
        return start(socket, daemonSocket, token, Map.of(), more);
    }

    private Started start(
            Path socket,
            Path daemonSocket,
            String token,
            Map<String, String> environment,
            String... more)
            throws IOException {
        String java = ProcessHandle.current().info().command().orElseThrow();
        List<String> command =
                new ArrayList<>(
                        List.of(
                                java,
                                "-cp",
                                System.getProperty("java.class.path"),
                                Main.class.getName(),
                                "serve",
                                "--task",
                                "porelo-walk357_t-1",
                                "--socket",
                                socket.toString(),
                                "--daemon-socket",
                                daemonSocket.toString()));
        command.addAll(List.of(more));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment()
                .keySet()
                .removeIf(name -> !name.equals("PATH") && !name.equals("HOME"));
        builder.environment().putAll(environment);
        Process process = builder.start();
        processes.add(process);
        try (OutputStream in = process.getOutputStream()) {
            in.write(token.getBytes(StandardCharsets.ISO_8859_1));
        }
        return new Started(process);
    }

    /** A started process, its standard output and error read as they come. */
    static final class Started {
        final Process process;
        private final StringBuilder out = new StringBuilder();
        private final StringBuilder err = new StringBuilder();
        private final Thread outReader;
        private final Thread errReader;

        Started(Process process) {
            this.process = process;
            outReader =
                    Thread.ofPlatform()
                            .daemon()
                            .start(() -> drain(process.inputReader(StandardCharsets.UTF_8), out));
            errReader =
                    Thread.ofPlatform()
                            .daemon()
                            .start(() -> drain(process.errorReader(StandardCharsets.UTF_8), err));
        }

        void awaitReady() throws InterruptedException {
            for (int i = 0; i < 400; i++) {
                synchronized (out) {
                    if (out.toString().contains("ready\n")) {
                        return;
                    }
                }
                if (!process.isAlive()) {
                    break;
                }
                Thread.sleep(50);
            }
            throw new AssertionError("no ready line; errors: " + errors());
        }

        /** Waits until standard error holds the given words. */
        void awaitError(String words) throws InterruptedException {
            for (int i = 0; i < 400; i++) {
                synchronized (err) {
                    if (err.toString().contains(words)) {
                        return;
                    }
                }
                Thread.sleep(25);
            }
            throw new AssertionError("standard error never said: " + words);
        }

        String output() throws InterruptedException {
            outReader.join(5_000);
            synchronized (out) {
                return out.toString();
            }
        }

        String errors() {
            try {
                errReader.join(process.isAlive() ? 100 : 5_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            synchronized (err) {
                return err.toString();
            }
        }

        private static void drain(BufferedReader reader, StringBuilder into) {
            try (reader) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (into) {
                        into.append(line).append('\n');
                    }
                }
            } catch (IOException ex) {
                // The process ended.
            }
        }
    }
}
