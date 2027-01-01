package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.telemetry.AttributeKeys;
import org.fuin.porelo.telemetry.Telemetry;
import org.fuin.porelo.telemetry.TelemetryInMemory;
import org.fuin.porelo.telemetry.TelemetryInMemory.FinishedSpan;
import org.fuin.porelo.telemetry.TelemetryInMemory.Kind;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What is recorded of the tool calls, and whose trace each belongs to. */
class TracingTest {

    private static final String CALLERS = "0af7651916cd43dd8448eb211c80319c";

    private static final String CALLER = "00-" + CALLERS + "-b7ad6b7169203331-01";

    private static final String AGENTS = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static final String AGENT = "00-" + AGENTS + "-00f067aa0ba902b7-01";

    /** The trace the process was started in. */
    private static final String START = "00-11111111111111111111111111111111-2222222222222222-01";

    private static final String PLANTED = "planted-7f3a";

    @TempDir Path directory;

    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);

    private final TelemetryInMemory telemetry =
            TelemetryInMemory.service("porelo-mcp", "0", Map.of(), err);

    private final List<AutoCloseable> closing = new ArrayList<>(List.of(telemetry));

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable each : closing) {
            each.close();
        }
    }

    // Harm: a person's client cannot follow its call into porelod, or the call is put under the
    // trace porelo-mcp was started in, where nobody looks for it.
    @Test
    void aPersonsCallIsASpanOfItsClientsTraceAndTheDaemonGetsTheSameTrace() throws Exception {
        try (var daemon = daemon(Map.of("List", answering(Map.of("tasks", List.of()))))) {
            run(
                    List.of("tasks", "--daemon-socket", daemon.socket().toString()),
                    Map.of("TRACEPARENT", START),
                    call("List", Map.of(), Map.of("traceparent", CALLER, "tracestate", PLANTED)));

            assertThat(telemetry.spans()).as("the call to the daemon, then the tool's").hasSize(2);
            FinishedSpan sent = telemetry.spans().get(0);
            FinishedSpan served = telemetry.spans().get(1);
            assertThat(served.name()).isEqualTo("tools/call List");
            assertThat(served.kind()).as("it answers").isEqualTo(Kind.SERVER);
            assertThat(served.traceId()).as("the client's trace").isEqualTo(CALLERS);
            assertThat(served.parentId()).as("under its span").isEqualTo("b7ad6b7169203331");
            assertThat(served.links()).as("the start is linked").containsExactly(START);
            assertThat(served.attributes())
                    .as("every key it sets is kept, and no other")
                    .isEqualTo(
                            Map.of(
                                    "mcp.method.name",
                                    "tools/call",
                                    "gen_ai.tool.name",
                                    "List",
                                    "network.transport",
                                    "pipe",
                                    "porelo.mcp.mode",
                                    "tasks"));
            assertThat(sent.kind()).as("it asks").isEqualTo(Kind.CLIENT);
            assertThat(sent.parentId()).as("inside the tool's call").isEqualTo(served.spanId());
            assertThat(sent.attributes())
                    .as("the call to porelod")
                    .containsEntry("rpc.system", "porelo")
                    .containsEntry("rpc.method", "List")
                    .containsKey("rpc.service")
                    .hasSize(3);
            assertThat(header(daemon, "List", "traceparent"))
                    .as("the daemon stands under the client span")
                    .isEqualTo("00-" + CALLERS + "-" + sent.spanId() + "-01");
            assertThat(header(daemon, "List", "tracestate")).as("a caller's text").isNull();
            assertThat(header(daemon, "McpMethods", "traceparent"))
                    .as("a question of its own is no part of a call")
                    .isNull();
            assertThat(telemetry.measures())
                    .singleElement()
                    .satisfies(
                            each -> {
                                assertThat(each.name()).isEqualTo("mcp.server.operation.duration");
                                assertThat(each.count()).as("one call").isEqualTo(1);
                                assertThat(each.attributes())
                                        .isEqualTo(
                                                Map.of(
                                                        "gen_ai.tool.name",
                                                        "List",
                                                        "porelo.mcp.mode",
                                                        "tasks"));
                            });
        }
    }

    // Harm: a malformed trace refuses a call or puts it under the trace of the start.
    @Test
    void aMalformedTraceCountsAsNoneAndTheCallOpensItsOwn() throws Exception {
        try (var daemon = daemon(Map.of("List", answering(Map.of())))) {
            List<String> answers =
                    run(
                            List.of("tasks", "--daemon-socket", daemon.socket().toString()),
                            Map.of("TRACEPARENT", START),
                            call("List", Map.of(), Map.of("traceparent", CALLER + "," + AGENT)));

            assertThat(answers).singleElement().asString().contains("\"isError\":false");
            assertThat(telemetry.spans().get(1).parentId()).as("a trace of its own").isNull();
            assertThat(telemetry.spans().get(1).links()).containsExactly(START);
        }
    }

    // Harm: a call to the planner that nobody can follow, or one whose record holds the names in
    // its path.
    @Test
    void aPersonsPlannerCallIsRecordedByItsTemplateAndThePlannerGetsTheTrace() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(directory)) {
            planner.openApi = PlannerCommandTest.description();
            planner.status = 404;
            planner.body = "{\"title\":\"NoSuchStory\",\"detail\":\"" + PLANTED + "\"}";

            run(
                    List.of("planner"),
                    Map.of("XDG_RUNTIME_DIR", planner.runtime().toString()),
                    call(
                            "getStory",
                            Map.of("project", PLANTED, "story", PLANTED),
                            Map.of("traceparent", CALLER)));

            FinishedSpan sent = telemetry.spans().get(0);
            FinishedSpan served = telemetry.spans().get(1);
            assertThat(served.traceId()).as("the client's trace").isEqualTo(CALLERS);
            assertThat(served.attributes())
                    .containsEntry("porelo.mcp.mode", "planner")
                    .containsEntry("error.type", "NoSuchStory");
            assertThat(served.failed()).as("a refusal is a failed call").isTrue();
            assertThat(sent.name()).isEqualTo("GET /projects/{project}/stories/{story}");
            assertThat(sent.attributes())
                    .isEqualTo(
                            Map.of(
                                    "http.request.method",
                                    "GET",
                                    "url.template",
                                    "/projects/{project}/stories/{story}",
                                    "http.response.status_code",
                                    404L,
                                    "error.type",
                                    "404"));
            assertThat(planner.traces)
                    .as("the call carries the client span, the reading of the description nothing")
                    .containsExactly(
                            Map.entry(
                                    "planner GET /projects/" + PLANTED + "/stories/" + PLANTED,
                                    "00-" + CALLERS + "-" + sent.spanId() + "-01"));
            assertNothingPlanted();
        }
    }

    // Harm: a task puts its calls into another's trace by what it writes into its message, or the
    // gateway's trace ends at porelo-mcp.
    @Test
    void onATasksSocketTheHeaderIsTheParentAndTheMessagesTraceIsOnlyLinked() throws Exception {
        try (var daemon = daemon(Map.of("List", answering(Map.of())))) {
            Path socket = serve(daemon);
            String message = call("List", Map.of(), Map.of("traceparent", AGENT));

            exchange(socket, message, "traceparent: " + CALLER + "\r\n");
            exchange(socket, message, "");
            exchange(socket, message, "traceparent: " + CALLER + "\r\nTraceparent: x\r\n");

            List<FinishedSpan> served =
                    telemetry.spans().stream().filter(s -> s.kind() == Kind.SERVER).toList();
            assertThat(served).as("one for each call").hasSize(3);
            assertThat(served.get(0).traceId()).as("the gateway's").isEqualTo(CALLERS);
            assertThat(served.get(1).parentId()).as("no header: its own trace").isNull();
            assertThat(served.get(2).parentId()).as("a doubled header counts as none").isNull();
            assertThat(served)
                    .allSatisfy(
                            each -> {
                                assertThat(each.links()).as("the agent's").contains(AGENT);
                                assertThat(each.traceId())
                                        .as("never the parent")
                                        .isNotEqualTo(AGENTS);
                                assertThat(each.attributes())
                                        .containsEntry("network.transport", "unix")
                                        .containsEntry("porelo.mcp.mode", "serve")
                                        .containsEntry("porelo.task", "porelo-p_t");
                            });
            assertThat(header(daemon, "List", "traceparent"))
                    .as("the daemon gets the trace of the first call")
                    .startsWith("00-" + CALLERS);
            assertThat(telemetry.measures())
                    .as("a task's name would make one series for each task")
                    .allSatisfy(
                            each -> assertThat(each.attributes()).doesNotContainKey("porelo.task"));
        }
    }

    // Harm: a streamed call recorded twice or never ended, or a cancelled one counted as good.
    @Test
    void aStreamedCallHasOneSpanEndedByItsEndAndACancelledOneByItsCancel() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        try (var daemon =
                daemon(
                        Map.of(
                                "Tail",
                                (parameters, replies) -> {
                                    replies.more(Map.of("line", "a"));
                                    replies.last(Map.of("line", "b"));
                                },
                                "Watch",
                                (parameters, replies) -> {
                                    replies.more(Map.of("tasks", List.of()));
                                    working.countDown();
                                    replies.awaitGone();
                                }))) {
            Tracing tracing = new Tracing(telemetry, Tracing.Mode.TASKS, null, null);
            McpSession session = session(daemon, tracing);
            try (Streams streams = new Streams(message -> true)) {
                session.handle(
                        call("Tail", Map.of("task", "t"), Map.of("progressToken", 1)), streams);
                streams.awaitAll();
                session.handle(call("Watch", Map.of(), Map.of("progressToken", 2)), streams);
                assertThat(working.await(10, TimeUnit.SECONDS)).as("it runs").isTrue();
                session.handle(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                + "\"params\":{\"requestId\":\"id-1\"}}",
                        streams);
            }

            List<FinishedSpan> tail = named("tools/call Tail");
            List<FinishedSpan> watch = named("tools/call Watch");
            assertThat(tail).singleElement().matches(span -> !span.failed(), "it went well");
            assertThat(header(daemon, "Tail", "traceparent"))
                    .as("the daemon's stream belongs to the call")
                    .startsWith("00-" + tail.getFirst().traceId());
            assertThat(watch)
                    .singleElement()
                    .satisfies(
                            span ->
                                    assertThat(span.attributes())
                                            .containsEntry("error.type", "cancelled"));
        }
    }

    // Harm: a cancelled planner call, which the planner answers all the same, held open or counted
    // a second time by that answer.
    @Test
    void aCallWhoseBackendIgnoresTheCancelEndsWithTheCancelAlone() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Daemon deaf =
                (method, parameters) -> {
                    working.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        throw new IllegalStateException(ex);
                    }
                    return Map.of();
                };
        Tracing tracing = new Tracing(telemetry, Tracing.Mode.PLANNER, null, null);
        McpSession session =
                new McpSession(Toolbox.of(StandInDaemon.tools(), deaf, false), "0", tracing);
        try (Streams streams = new Streams(message -> true)) {
            session.handle(call("List", Map.of(), Map.of()), streams);
            assertThat(working.await(10, TimeUnit.SECONDS)).as("it runs").isTrue();
            streams.cancel("id-1");
            int atTheCancel = telemetry.spans().size();
            release.countDown();
            streams.awaitAll();

            assertThat(atTheCancel).as("ended by the cancel").isEqualTo(1);
            assertThat(telemetry.spans())
                    .singleElement()
                    .satisfies(
                            span ->
                                    assertThat(span.attributes())
                                            .containsEntry("error.type", "cancelled"));
            assertThat(telemetry.measures())
                    .singleElement()
                    .matches(each -> each.count() == 1, "counted once");
        }
    }

    // Harm: a request still sent after its call was cancelled turning up in a trace nobody links to
    // the call.
    @Test
    void aRequestSentAfterItsCallsCancelStaysInTheCallsTrace() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(directory)) {
            Tracing tracing = new Tracing(telemetry, Tracing.Mode.PLANNER, null, null);
            PlannerClient client =
                    PlannerClient.of(
                            Map.of("XDG_RUNTIME_DIR", planner.runtime().toString()),
                            org.fuin.porelo.wire.LimitFactors.DEFAULT,
                            tracing);
            OpenApiTools.Description description =
                    OpenApiTools.of(PlannerCommandTest.description());
            McpSession session =
                    new McpSession(
                            Toolbox.of(
                                    description.tools(),
                                    new PlannerDaemon(
                                            client, description, TransfersTest.noFolder()),
                                    false),
                            "0",
                            tracing);
            try (Streams streams = new Streams(message -> true)) {
                streams.cancel("id-1");
                session.handle(
                        call(
                                "getStory",
                                Map.of("project", "p", "story", "s"),
                                Map.of("traceparent", CALLER)),
                        streams);
                streams.awaitAll();
            }

            assertThat(telemetry.spans())
                    .as("the call, ended by its cancel, and the request sent all the same")
                    .hasSize(2)
                    .allSatisfy(span -> assertThat(span.traceId()).isEqualTo(CALLERS));
            assertThat(planner.traces)
                    .singleElement()
                    .satisfies(sent -> assertThat(sent.getValue()).startsWith("00-" + CALLERS));
        }
    }

    // Harm: a call refused because too many run missing from the refusals.
    @Test
    void aSecondCallUnderARunningIdIsRecordedAsRefused() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        try (var daemon =
                daemon(
                        Map.of(
                                "Watch",
                                (parameters, replies) -> {
                                    replies.more(Map.of("tasks", List.of()));
                                    working.countDown();
                                    replies.awaitGone();
                                }))) {
            McpSession session =
                    session(daemon, new Tracing(telemetry, Tracing.Mode.TASKS, null, null));
            try (Streams streams = new Streams(message -> true)) {
                String watch = call("Watch", Map.of(), Map.of("progressToken", 1));
                session.handle(watch, streams);
                assertThat(working.await(10, TimeUnit.SECONDS)).as("it runs").isTrue();
                session.handle(watch, streams);

                assertThat(named("tools/call Watch"))
                        .as("the second alone has ended")
                        .singleElement()
                        .satisfies(
                                span ->
                                        assertThat(span.attributes())
                                                .containsEntry("error.type", "-32600"));
            }
        }
    }

    // Harm: a socket's path or a refusal's parameters leaving the machine in a log line.
    @Test
    void aStartThatFailsExportsItsLineWithoutThePathOrTheRefusalsParameters() throws Exception {
        Path missing = directory.resolve(PLANTED);
        for (List<String> start :
                List.of(
                        List.of(
                                "tasks",
                                "--daemon-socket",
                                missing.toString(),
                                "--limits",
                                "services=0.1"),
                        List.of(
                                "serve",
                                "--task",
                                "porelo-p_t",
                                "--socket",
                                missing + ".sock",
                                "--daemon-socket",
                                missing.toString(),
                                "--limits",
                                "services=0.1"))) {
            assertThat(start(start, Map.of(), McpHttpServerTest.TOKEN + "\n"))
                    .as("no daemon: %s", start)
                    .isEqualTo(Main.NO_DAEMON);
        }
        try (var daemon =
                new StandInDaemon(
                        Files.createTempDirectory(directory, "d"),
                        StandInDaemon.document(),
                        Map.of("McpMethods", refusing("NoSuchTask")))) {
            start(List.of("tasks", "--daemon-socket", daemon.socket().toString()), Map.of(), "");
        }

        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("printed whole, the path and the parameters among it")
                .contains("the daemon at " + missing + " gave no description")
                .contains("McpMethods was refused: NoSuchTask {task=" + PLANTED + "}");
        assertThat(telemetry.lines())
                .extracting(TelemetryInMemory.ExportedLine::text)
                .contains(
                        "porelo-mcp: the daemon gave no description",
                        "porelo-mcp: porelo-p_t: the daemon gave no description",
                        "porelo-mcp: no tools offered: McpMethods was refused");
        assertNothingPlanted();
    }

    // Harm: a refused call that nobody finds, or whose record holds what the refusal said.
    @Test
    void eachRefusalIsNamedOnceByItsNameOrCodeAndNeverByATextFromOutside() throws Exception {
        StandInDaemon.Method known = refusing("NoSuchTask");
        StandInDaemon.Method unknown = refusing(PLANTED);
        try (var daemon = daemon(Map.of("Tail", known, "List", unknown))) {
            Tracing tracing = new Tracing(telemetry, Tracing.Mode.TASKS, null, null);
            McpSession session = session(daemon, tracing);

            session.handle(call("Tail", Map.of("task", PLANTED), Map.of()));
            session.handle(call("List", Map.of(), Map.of()));
            session.handle(call(PLANTED, Map.of(), Map.of()));
            session.handle(
                    ContractToolsTest.request(
                            1, "tools/call", Map.of("name", "List", "arguments", PLANTED)));
            session.handle(ContractToolsTest.request(1, "tools/call", Map.of()));

            assertThat(telemetry.spans())
                    .filteredOn(span -> span.kind() == Kind.SERVER)
                    .extracting(span -> span.name() + " " + span.attributes().get("error.type"))
                    .containsExactly(
                            "tools/call Tail NoSuchTask",
                            "tools/call List _OTHER",
                            "tools/call unknown -32602",
                            "tools/call List -32602",
                            "tools/call unknown -32602");
            assertThat(telemetry.measures())
                    .as("the refusals are counted by their names")
                    .extracting(each -> each.attributes().get("error.type"))
                    .contains("NoSuchTask", "_OTHER", "-32602");
            assertNothingPlanted();
        }
    }

    // Harm: a secret or a person's text in Grafana, where more people read than on this machine.
    @Test
    void noArgumentAnswerTokenOrRequestIdIsRecorded() throws Exception {
        try (var daemon = daemon(Map.of("List", answering(Map.of("said", PLANTED))))) {
            Path socket = serve(daemon);

            String answer =
                    exchange(
                            socket,
                            ContractToolsTest.request(
                                    PLANTED,
                                    "tools/call",
                                    Map.of("name", "List", "arguments", Map.of("x", PLANTED))),
                            "X-Any: " + PLANTED + "\r\n");

            assertThat(answer).as("the call was answered").contains(PLANTED);
            assertThat(telemetry.spans()).as("and recorded").hasSize(2);
            assertNothingPlanted();
        }
    }

    // Harm: a daemon that is gone, or a planner that is not there, recorded without why, or with
    // the path of its socket.
    @Test
    void aBackendThatIsNotReachedIsNamedByItsReasonAndTheLineLeavesWithoutItsPath()
            throws Exception {
        StandInDaemon daemon = daemon(Map.of());
        McpSession session =
                session(
                        daemon,
                        new Tracing(telemetry, Tracing.Mode.TASKS, null, null),
                        LimitFactors.parse("services=0.1"));
        daemon.close();
        session.handle(call("List", Map.of(), Map.of()));
        Path runtime = StandInPlanner.owned(Files.createDirectory(directory.resolve(PLANTED)));

        run(List.of("planner"), Map.of("XDG_RUNTIME_DIR", runtime.toString()));

        assertThat(telemetry.spans())
                .extracting(span -> span.attributes().get("error.type"))
                .as("why there was no answer, and the code the client got")
                .containsExactly("NOT_CONNECTED", "-32603");
        assertThat(telemetry.lines())
                .extracting(TelemetryInMemory.ExportedLine::text)
                .containsExactly("porelo-mcp: no tools offered: NOT_RUNNING");
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("printed whole, as before")
                .contains("porelo-mcp: no tools offered: NOT_RUNNING: ");
        assertNothingPlanted();
    }

    // Harm: a fault of porelo-mcp's own that cannot be found from the call it broke.
    @Test
    void theLineOfAFailedConnectionIsExportedWithItsCallsTrace() throws Exception {
        Daemon broken =
                (method, parameters) -> {
                    throw new IllegalStateException(PLANTED);
                };
        Tracing tracing = new Tracing(telemetry, Tracing.Mode.SERVE, "porelo-p_t", null);
        Path socket =
                serve(
                        new McpSession(
                                Toolbox.of(StandInDaemon.tools(), broken, true), "0", tracing));

        exchange(socket, call("List", Map.of(), Map.of()), "traceparent: " + CALLER + "\r\n");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (telemetry.lines().isEmpty() && System.nanoTime() < until) {
            Thread.sleep(10);
        }

        assertThat(telemetry.spans())
                .singleElement()
                .satisfies(
                        span ->
                                assertThat(span.attributes())
                                        .containsEntry("error.type", "IllegalStateException"));
        assertThat(telemetry.lines())
                .singleElement()
                .satisfies(
                        line -> {
                            assertThat(line.text()).contains("connection failed");
                            assertThat(line.traceId()).as("its call's trace").isEqualTo(CALLERS);
                            assertThat(line.spanId())
                                    .isEqualTo(telemetry.spans().getFirst().spanId());
                        });
        assertNothingPlanted();
    }

    // Harm: a key the collector's list lacks is dropped without a word, and a dashboard stays
    // empty.
    @Test
    void everyKeyRecordedIsInTheOneListOfKeys() {
        assertThat(AttributeKeys.ALL)
                .containsAll(
                        Set.of(
                                "mcp.method.name",
                                "gen_ai.tool.name",
                                "network.transport",
                                "porelo.mcp.mode",
                                "porelo.task",
                                "error.type",
                                "rpc.system",
                                "rpc.service",
                                "rpc.method",
                                "http.request.method",
                                "url.template",
                                "http.response.status_code"));
    }

    /** Searches all that was recorded, and shows that the search finds what is there. */
    private void assertNothingPlanted() {
        assertThat(recorded(telemetry))
                .as("all that was recorded")
                .doesNotContain(PLANTED)
                .doesNotContain(McpHttpServerTest.TOKEN);
        try (TelemetryInMemory other =
                TelemetryInMemory.service("porelo-mcp", "0", Map.of(), err)) {
            other.span("x").start().put("porelo.task", PLANTED).close();
            assertThat(recorded(other)).as("the search finds a planted value").contains(PLANTED);
        }
    }

    private static String recorded(TelemetryInMemory from) {
        return from.spans() + "\n" + from.measures() + "\n" + from.lines();
    }

    private List<FinishedSpan> named(String name) {
        return telemetry.spans().stream().filter(span -> span.name().equals(name)).toList();
    }

    private static String call(String tool, Map<String, Object> arguments, Map<String, ?> meta) {
        return ContractToolsTest.request(
                "id-1", "tools/call", Map.of("name", tool, "arguments", arguments, "_meta", meta));
    }

    private static StandInDaemon.Method answering(Map<String, Object> reply) {
        return (parameters, replies) -> replies.last(reply);
    }

    private static StandInDaemon.Method refusing(String name) {
        return (parameters, replies) -> {
            throw new CallFailed(name, Map.of("task", PLANTED));
        };
    }

    private StandInDaemon daemon(Map<String, StandInDaemon.Method> methods) throws Exception {
        Map<String, StandInDaemon.Method> all = new HashMap<>(methods);
        all.put("McpMethods", answering(Map.of("never", List.of())));
        return new StandInDaemon(
                Files.createTempDirectory(directory, "d"), StandInDaemon.document(), all);
    }

    private static McpSession session(StandInDaemon daemon, Tracing tracing) throws Exception {
        return session(daemon, tracing, LimitFactors.DEFAULT);
    }

    private static McpSession session(StandInDaemon daemon, Tracing tracing, LimitFactors limits)
            throws Exception {
        return new McpSession(
                Toolbox.of(
                        StandInDaemon.tools(),
                        daemon.reached(limits, tracing),
                        true,
                        StandInDaemon.read(StandInDaemon.document()).errors().keySet()),
                "0",
                tracing);
    }

    private static String header(StandInDaemon daemon, String call, String name) {
        return daemon.received.stream()
                .filter(each -> each.getKey().equals(call))
                .findFirst()
                .orElseThrow()
                .getValue()
                .header(name);
    }

    /** Runs a person's mode in this process, recording to memory, and gives its answers. */
    private List<String> run(
            List<String> arguments, Map<String, String> environment, String... messages) {
        out.reset();

        int code =
                start(
                        arguments,
                        environment,
                        messages.length == 0 ? "" : String.join("\n", messages) + "\n");

        assertThat(code).as("ended with its input: %s", errors).isZero();
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    /** Runs a mode in this process on the given input; the telemetry stays open for the next. */
    private int start(List<String> arguments, Map<String, String> environment, String in) {
        return Main.run(
                arguments.toArray(String[]::new),
                new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                err,
                environment,
                (name, version, settings, lines) -> kept());
    }

    /** The test's telemetry, which its own end alone closes. */
    private Telemetry kept() {
        return (Telemetry)
                java.lang.reflect.Proxy.newProxyInstance(
                        TracingTest.class.getClassLoader(),
                        new Class<?>[] {Telemetry.class},
                        (proxy, method, given) ->
                                method.getName().equals("close")
                                        ? null
                                        : method.invoke(telemetry, given));
    }

    /** A task's socket whose tools are the daemon's. */
    private Path serve(StandInDaemon daemon) throws Exception {
        return serve(
                session(daemon, new Tracing(telemetry, Tracing.Mode.SERVE, "porelo-p_t", null)));
    }

    private Path serve(McpSession session) throws Exception {
        Path place =
                Files.createTempDirectory(
                        directory,
                        "s",
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        Path socket = place.resolve("task.sock");
        McpHttpServer server =
                new McpHttpServer(
                        socket,
                        BearerToken.read(
                                new ByteArrayInputStream(
                                        (McpHttpServerTest.TOKEN + "\n")
                                                .getBytes(StandardCharsets.US_ASCII))),
                        session,
                        client -> true,
                        Duration.ofSeconds(10),
                        McpHttpServerTest.PATIENCE,
                        "porelo-p_t",
                        Lines.of(telemetry.logger("porelo-mcp")));
        closing.addFirst(server);
        Thread.ofPlatform()
                .daemon()
                .start(
                        () -> {
                            try {
                                server.serve();
                            } catch (java.io.IOException ex) {
                                throw new java.io.UncheckedIOException(ex);
                            }
                        });
        return socket;
    }

    private static String exchange(Path socket, String message, String headers) throws Exception {
        try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(socket));
            Channels.newOutputStream(client)
                    .write(
                            ("POST /mcp HTTP/1.1\r\nHost: porelo\r\nAuthorization: Bearer "
                                            + McpHttpServerTest.TOKEN
                                            + "\r\nContent-Type: application/json\r\n"
                                            + "Accept: application/json\r\n"
                                            + headers
                                            + "Content-Length: "
                                            + message.getBytes(StandardCharsets.UTF_8).length
                                            + "\r\n\r\n"
                                            + message)
                                    .getBytes(StandardCharsets.UTF_8));
            return new String(
                    Channels.newInputStream(client).readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
