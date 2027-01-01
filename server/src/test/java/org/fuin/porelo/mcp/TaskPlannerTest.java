package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.telemetry.TelemetryInMemory;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A task's own socket that reaches the planner: the daemon's tools beside the planner's, each
 * planner request signed by the task's key through the daemon, which a planner verifies with {@code
 * ssh-keygen}.
 */
class TaskPlannerTest {

    static final String PRINCIPAL = "task:walk357:coord";

    @TempDir Path directory;

    private TaskKeys keys;

    private StandInPlanner planner;

    /** The principal Porelo starts the process with, {@code null} for one that names none. */
    private @org.jspecify.annotations.Nullable String started;

    /** The daemon of the session opened last. */
    private StandInDaemon daemon;

    private final List<AutoCloseable> closing = new ArrayList<>();

    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

    /** What records the calls of the sessions opened next. */
    private Tracing tracing = Tracing.NONE;

    /** Where the sessions opened next say what went wrong. */
    private Lines lines = Lines.printed(new PrintStream(errors, true, StandardCharsets.UTF_8));

    @BeforeEach
    void keysAndPlanner() throws Exception {
        keys =
                new TaskKeys(
                        PlannerCommandTest.owned(Files.createDirectory(directory.resolve("k"))),
                        PRINCIPAL);
        planner =
                new StandInPlanner(
                        PlannerCommandTest.owned(Files.createDirectory(directory.resolve("p"))));
        closing.add(planner);
        planner.openApi = PlannerCommandTest.description();
        planner.certifiers = keys.allowed();
        planner.scratch = Files.createDirectory(directory.resolve("scratch"));
    }

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable each : closing) {
            each.close();
        }
    }

    // Harm: a task's call reaching another project than its certificate's, or sent where the
    // planner takes the person's calls.
    @Test
    void aPlannerCallReachesThePrincipalsProjectSignedByTheTaskKeyAsSshKeygenAccepts()
            throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> answer = result(session.handle(call(1, "getStory", Map.of("story", "story-a"))));

        assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
        assertThat(planner.callers)
                .as(
                        "each request verified in porelo-service-planner for the certificate's principal")
                .containsOnly(PRINCIPAL)
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(planner.seen)
                .as("the call goes to the principal's project")
                .anyMatch(seen -> seen.startsWith("tasks GET /projects/walk357/stories/story-a "));
        assertThat(planner.seen)
                .as("every request goes to the tasks' socket, none to the person's")
                .allMatch(seen -> seen.startsWith("tasks "));
        assertThat(planner.seen)
                .as("each call reads the planner's run first")
                .filteredOn(seen -> seen.startsWith("tasks GET /run "))
                .hasSizeGreaterThanOrEqualTo(2);
    }

    // Harm: a task's planner call that no one can follow, a signature broken by the trace beside
    // it, or porelo-mcp's own questions told a trace they are no part of.
    @Test
    void aTasksPlannerCallCarriesItsSpansTraceBesideTheSignatureAndNoOtherRequestDoes()
            throws Exception {
        try (TelemetryInMemory telemetry =
                TelemetryInMemory.service("porelo-mcp", "0", Map.of(), System.err)) {
            tracing = new Tracing(telemetry, Tracing.Mode.SERVE, "porelo-walk357_coord", null);
            McpSession session = session(Map.of("SignFor", keys.signFor()));

            Map<?, ?> answer =
                    result(session.handle(call(1, "getStory", Map.of("story", "story-a"))));

            assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
            List<TelemetryInMemory.FinishedSpan> spans = telemetry.spans();
            assertThat(spans)
                    .as("the planner's request, then the call; none for a question of its own")
                    .extracting(TelemetryInMemory.FinishedSpan::name)
                    .containsExactly(
                            "GET /projects/{project}/stories/{story}", "tools/call getStory");
            assertThat(planner.traces)
                    .as("only the call itself carries a trace, its client span's")
                    .singleElement()
                    .satisfies(
                            sent -> {
                                assertThat(sent.getKey())
                                        .isEqualTo("tasks GET /projects/walk357/stories/story-a");
                                assertThat(sent.getValue())
                                        .startsWith(
                                                "00-"
                                                        + spans.get(0).traceId()
                                                        + "-"
                                                        + spans.get(0).spanId()
                                                        + "-");
                            });
            assertThat(planner.callers).as("the signature holds").contains(PRINCIPAL);
            assertThat(daemon.received)
                    .as("the signing and the question for the grant carry none")
                    .isNotEmpty()
                    .allSatisfy(each -> assertThat(each.getValue().header("traceparent")).isNull());
        }
    }

    // Harm: what porelod's refusal names leaving the machine in the line that says why no planner
    // tools are offered.
    @Test
    void theLineOfARefusedSigningIsExportedByItsReasonAlone() throws Exception {
        try (TelemetryInMemory telemetry =
                TelemetryInMemory.service(
                        "porelo-mcp",
                        "0",
                        Map.of(),
                        new PrintStream(errors, true, StandardCharsets.UTF_8))) {
            lines = Lines.of(telemetry.logger("porelo-mcp"));
            StandInDaemon.Method refusing =
                    (parameters, replies) -> {
                        throw new CallFailed("TaskUncertified", Map.of("task", "planted-7f3a"));
                    };

            tools(session(Map.of("SignFor", refusing)));

            assertThat(errors.toString(StandardCharsets.UTF_8))
                    .as("printed whole")
                    .contains("TaskUncertified")
                    .contains("planted-7f3a");
            assertThat(telemetry.lines())
                    .extracting(TelemetryInMemory.ExportedLine::text)
                    .containsExactly("porelo-mcp: no planner tools offered: NOT_SIGNED");
        }
    }

    // Harm: an agent on a task's socket told a timeout or a bare failure while the Porelo-Vault is
    // locked retries blind or gives up instead of waiting for the person's unlock.
    @Test
    void aWriteWhileTheVaultIsLockedReachesTheTaskAsVaultLockedWithTheBodyWhole() throws Exception {
        String problem = PlannerDaemonTest.answer("vault-locked.json");
        Object body = Json.parseDecimals(PlannerDaemonTest.answer("set-story-text.request.json"));
        planner.status = 503;
        planner.retryAfter = "30";
        planner.body = problem;
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> answer =
                result(
                        session.handle(
                                call(1, "setStoryText", Map.of("story", "story-a", "body", body))));

        assertThat(answer.get("isError"))
                .as("a tool error, not a timeout: %s", answer)
                .isEqualTo(true);
        assertThat(answer.get("structuredContent"))
                .as("named VaultLocked, with the status, the body as it came and the header's wait")
                .isEqualTo(
                        Json.parseDecimals(
                                "{\"error\":\"VaultLocked\",\"parameters\":{\"status\":503,\"body\":"
                                        + problem
                                        + ",\"retryAfter\":30}}"));
        assertThat(planner.callers).as("signed by the task").contains(PRINCIPAL);
        assertThat(planner.seen)
                .as("the refused call was the write itself, to the principal's project")
                .anyMatch(
                        seen ->
                                seen.startsWith(
                                        "tasks PUT /projects/walk357/stories/story-a/text "));
    }

    // Harm: a platform label a task's agent sets is dropped or changed before the planner sees it.
    @Test
    void anIssuesTopicAndPlatformLabelsReachThePlannerAsTheTaskSentThem() throws Exception {
        planner.body = null;
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> answer =
                result(
                        session.handle(
                                call(
                                        1,
                                        "setIssueText",
                                        Map.of(
                                                "issue",
                                                "issue-a",
                                                "body",
                                                Json.parseDecimals(StandInPlanner.LABELLED)))));

        assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
        assertThat(
                        Json.parseDecimals(
                                planner.bodyOf("tasks PUT /projects/walk357/issues/issue-a/text")))
                .as("the labels tests and windows as the task's agent sent them")
                .isEqualTo(Json.parseDecimals(StandInPlanner.LABELLED));
    }

    // Harm: an agent in a task cannot read the plan it works under or ask over its views, sets the
    // plan's inputs or ends it, which only the person may, or its question is changed on the way.
    @Test
    void aTaskReadsThePlanAndAsksOverItsViewsButNeitherSetsItsInputsNorEndsIt() throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        List<String> names =
                tools(session).stream().map(tool -> (String) tool.get("name")).toList();
        String head = PlannerDaemonTest.answer("get-plan.json");
        planner.body = head;
        Map<?, ?> plan =
                result(session.handle(call(1, "getPlan", Map.of("plan", "plan-20261210-1"))));
        String last = PlannerDaemonTest.answer("get-plan-events-last.json");
        planner.body = last;
        Map<?, ?> events =
                result(
                        session.handle(
                                call(
                                        2,
                                        "getPlanEvents",
                                        Map.of("plan", "plan-20261210-1", "since", 3))));
        String question =
                "SELECT groupId, lane, position, reasonCode FROM placements"
                        + " WHERE lane = 'MCP' ORDER BY position";
        planner.body = null;
        Map<?, ?> asked =
                result(
                        session.handle(
                                call(3, "queryPlans", Map.of("body", Map.of("text", question)))));
        String none = PlannerDaemonTest.answer("no-plan.json");
        planner.status = 404;
        planner.body = none;
        Map<?, ?> noPlan =
                result(session.handle(call(4, "getPlan", Map.of("plan", "plan-20261210-9"))));

        assertThat(names)
                .as("the plan's reads are tools, what only the person may do is none")
                .contains("getProjectPlans", "getDraft", "getPlan", "getPlanEvents", "queryPlans")
                .doesNotContain("setPlanInputs", "endPlan", "releasePlan");
        assertThat(plan.get("structuredContent"))
                .as("the plan's head, as the planner answered it: %s", plan)
                .isEqualTo(Json.parseDecimals(head));
        assertThat(events.get("structuredContent"))
                .as("the last page of events, which names no next: %s", events)
                .isEqualTo(Json.parseDecimals(last))
                .satisfies(
                        content -> assertThat(((Map<?, ?>) content).containsKey("next")).isFalse());
        assertThat(asked.get("isError")).as("asked: %s", asked).isEqualTo(false);
        assertThat(planner.seen)
                .as("each read went to the principal's project, signed on the tasks' socket")
                .anyMatch(
                        seen ->
                                seen.startsWith(
                                        "tasks GET /projects/walk357/plans/plan-20261210-1 "))
                .anyMatch(
                        seen ->
                                seen.startsWith(
                                        "tasks GET /projects/walk357/plans/plan-20261210-1/events?since=3 "))
                .anyMatch(
                        seen ->
                                seen.startsWith("tasks POST /projects/walk357/query/plans ")
                                        && seen.endsWith(
                                                " " + Json.write(Map.of("text", question))))
                .allMatch(seen -> seen.startsWith("tasks "));
        assertThat(planner.callers).as("signed by the task").containsOnly(PRINCIPAL);
        assertThat(noPlan.get("structuredContent"))
                .as("a plan the project does not hold is the planner's refusal as it came")
                .isEqualTo(
                        Json.parseDecimals(
                                "{\"error\":\"NoPlan\",\"parameters\":{\"status\":404,\"body\":"
                                        + none
                                        + "}}"));
    }

    // Harm: a plan's assistant without its two writes, a write that reaches another plan or call
    // than the one named, or an agent that sets a plan's inputs as only the person may.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "changePlanInputs | | /inputs | {\"change\":{\"remainingEstimate\":{\"issue\":\"EX3\","
                        + "\"minutes\":30}},\"reason\":\"Half is done\",\"seen\":{\"revision\":7}}",
                "splitStory | story-a | /stories/story-a/split | {\"issues\":[{\"title\":\"Retry once\","
                        + "\"mustBeTrue\":\"A call is sent again once.\",\"estimateMinutes\":20,"
                        + "\"repository\":\"app\"}],\"reason\":\"Two parts\",\"seen\":{\"revision\":7}}"
            })
    void aPlansAssistantWritesToThePlanItNamesAndNoAgentSetsInputsAsThePersonDoes(
            String tool, String story, String target, String body) throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        List<String> names =
                tools(session).stream().map(each -> (String) each.get("name")).toList();
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("plan", "plan-20261210-1");
        if (story != null) {
            arguments.put("story", story);
        }
        arguments.put("body", Json.parseDecimals(body));

        Map<?, ?> answer = result(session.handle(call(1, tool, arguments)));

        assertThat(names)
                .as("the assistant's writes are tools, the person's is none")
                .contains("changePlanInputs", "splitStory")
                .doesNotContain("setPlanInputs");
        assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
        assertThat(planner.seen)
                .as("sent once, to the plan named, with its body as given")
                .filteredOn(seen -> seen.startsWith("tasks POST "))
                .singleElement(InstanceOfAssertFactories.STRING)
                .startsWith("tasks POST /projects/walk357/plans/plan-20261210-1" + target + " ")
                .endsWith(" " + body);
    }

    // Harm: an agent in a task writes where the planner said no task may, or another format of a
    // body silently changes what a task may do.
    @Test
    void anOperationMarkedAsNotForATaskIsNeitherOfferedNorSentWhateverItsBody() throws Exception {
        planner.openApi = OpenApiToolsTest.withFiles();
        List<List<String>> asked = new ArrayList<>();
        McpSession session =
                granted(
                        (parameters, replies) -> {
                            asked.add(
                                    ((List<?>) parameters.get("operations"))
                                            .stream()
                                                    .map(
                                                            each ->
                                                                    (String)
                                                                            ((Map<?, ?>) each)
                                                                                    .get("name"))
                                                    .toList());
                            StandInDaemon.granting(name -> true).call(parameters, replies);
                        });

        List<Object> offered = names(tools(session));
        daemon.calls.clear();
        planner.seen.clear();

        assertThat(offered)
                .as("the file operations without the mark, neither with it")
                .contains("plantedTake", "plantedGive")
                .doesNotContain("closedFile", "closedJson");
        assertThat(asked)
                .as("the grant is not asked about what is closed")
                .isNotEmpty()
                .allSatisfy(
                        names ->
                                assertThat(names)
                                        .contains("plantedTake")
                                        .doesNotContain("closedFile", "closedJson"));
        for (Map.Entry<String, Map<String, Object>> each :
                Map.<String, Map<String, Object>>of(
                                "closedFile", Map.of("file", "a.txt"),
                                "closedJson", Map.of("body", Map.of()))
                        .entrySet()) {
            Map<?, ?> refused = result(session.handle(call(1, each.getKey(), each.getValue())));
            assertThat(refused.get("isError")).as("refused: %s", refused).isEqualTo(true);
            assertThat(content(refused))
                    .as("with the mark's own reason")
                    .isEqualTo(
                            Map.of(
                                    "error",
                                    "NotForAgents",
                                    "parameters",
                                    Map.of(
                                            "operation",
                                            each.getKey(),
                                            "why",
                                            "it is not allowed from a task")));
        }
        assertThat(daemon.calls).as("nothing was asked or signed").isEmpty();
        assertThat(planner.seen).as("nothing was sent").isEmpty();
    }

    // Harm: a file of the host read for a task, whose container is not the host.
    @Test
    void aFileOperationWithoutTheMarkIsRefusedForWantOfAFolderAndNotAsClosed() throws Exception {
        planner.openApi = OpenApiToolsTest.withFiles();
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> refused =
                result(session.handle(call(1, "plantedTake", Map.of("file", "pom.xml"))));

        assertThat(content(refused)).containsEntry("error", WorkingFolder.FILE_REFUSED);
        assertThat(planner.seen)
                .as("no file was sent")
                .noneMatch(seen -> seen.startsWith("tasks POST"));
    }

    // Harm: a file a task fetched arrives changed, or under a name nobody told the agent.
    @Test
    void aFetchedPictureIsShownAndAnyOtherFileIsHandedInUnderItsName() throws Exception {
        planner.openApi = OpenApiToolsTest.withFiles();
        List<Map<String, Object>> parts = new ArrayList<>();
        McpSession session =
                handingIn(
                        (parameters, replies) -> {
                            parts.add(parameters);
                            replies.last(
                                    Map.of(
                                            "received",
                                            parameters.get("bytes"),
                                            "file",
                                            Map.of("name", parameters.get("name"))));
                        });
        byte[] picture = PersonFiles.picture(70);
        PersonFiles.gives(planner, picture, "image/png", "a.png");

        Map<?, ?> shown = result(session.handle(call(1, "plantedGive", Map.of())));

        assertThat(((List<?>) shown.get("content")).get(1))
                .as("the picture: %s", shown)
                .isEqualTo(
                        Map.of(
                                "type",
                                "image",
                                "mimeType",
                                "image/png",
                                "data",
                                java.util.Base64.getEncoder().encodeToString(picture)));
        assertThat(parts).as("a shown picture is not handed in").isEmpty();
        for (String name : List.of("a.svg", "large.png")) {
            boolean svg = name.endsWith("svg");
            byte[] bytes = svg ? PersonFiles.bytes(100) : PersonFiles.picture(Image.MOST + 1);
            PersonFiles.gives(planner, bytes, svg ? "image/svg+xml" : "image/png", name);
            parts.clear();

            Map<?, ?> written = result(session.handle(call(2, "plantedGive", Map.of())));

            assertThat(content(written))
                    .as("%s: %s", name, written)
                    .containsEntry("path", "/porelo/files/" + name);
            assertThat(parts.getFirst())
                    .containsEntry("name", name)
                    .containsEntry("from", PersonFiles.FROM);
        }
        assertThat(names(tools(session)))
                .as("the daemon's call for a file is no tool")
                .doesNotContain(TaskFiles.NAME);
        assertThat(planner.callers).as("each fetch signed by the task").containsOnly(PRINCIPAL);
    }

    // Harm: an agent is not told why its file did not come, and tries again without end.
    @ParameterizedTest
    @ValueSource(strings = {"FileNameRefused", "FileTooLarge"})
    void aRefusedHandInReachesTheAgentByName(String refusal) throws Exception {
        planner.openApi = OpenApiToolsTest.withFiles();
        McpSession session =
                handingIn(
                        (parameters, replies) -> {
                            throw new CallFailed(refusal, Map.of("name", "a.zip"));
                        });
        PersonFiles.gives(planner, PersonFiles.bytes(10), "application/zip", "a.zip");

        Map<?, ?> refused = result(session.handle(call(1, "plantedGive", Map.of())));

        assertThat(refused.get("isError")).isEqualTo(true);
        assertThat(content(refused))
                .isEqualTo(Map.of("error", refusal, "parameters", Map.of("name", "a.zip")));
    }

    /** A task whose daemon takes a fetched file as the given method does. */
    private McpSession handingIn(StandInDaemon.Method taking) throws Exception {
        return session(Map.of("SignFor", keys.signFor(), TaskFiles.NAME, taking));
    }

    private static List<Object> names(List<Map<?, ?>> tools) {
        return tools.stream().<Object>map(tool -> tool.get("name")).toList();
    }

    // Harm: an agent choosing the project its task's calls go to.
    @Test
    void noPlannerToolTakesAProjectAndOneGivenIsRefused() throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        List<Map<?, ?>> tools = tools(session);
        Map<?, ?> refused =
                result(
                        session.handle(
                                call(
                                        2,
                                        "getStory",
                                        Map.of("story", "story-a", "project", "other"))));

        assertThat(tools)
                .as("the daemon's tools and the planner's 53")
                .anyMatch(tool -> tool.get("name").equals("getStory"))
                .anyMatch(tool -> tool.get("name").equals("Start"));
        java.util.Set<String> daemons =
                StandInDaemon.read(StandInDaemon.signing()).tools().stream()
                        .map(Tool::name)
                        .collect(java.util.stream.Collectors.toSet());
        List<Map<?, ?>> planned =
                tools.stream().filter(tool -> !daemons.contains(tool.get("name"))).toList();
        assertThat(planned)
                .as(
                        "the planner's 53 operations whose path names a project and no mark closes to a task")
                .hasSize(53)
                .noneMatch(tool -> tool.get("name").equals("listPlans"));
        assertThat(planned)
                .as("no planner tool's arguments name a project")
                .noneMatch(
                        tool ->
                                ((Map<?, ?>)
                                                        ((Map<?, ?>) tool.get("inputSchema"))
                                                                .get("properties"))
                                                .containsKey("project")
                                        || String.valueOf(
                                                        ((Map<?, ?>) tool.get("inputSchema"))
                                                                .get("required"))
                                                .contains("project"));
        assertThat(refused.get("isError")).as("a project given is refused").isEqualTo(true);
        assertThat(planner.seen)
                .as("nothing reaches another project")
                .noneMatch(seen -> seen.contains("/projects/other"));
    }

    // Harm: a refusal of the planner turned into something else, so the agent believes a wrong
    // state, or a project this machine's planner does not plan shown as anything but its refusal.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "403 {\"title\":\"PersonOnly\",\"item\":\"story-a\",\"to\":\"Finished\"}",
                "404 {\"type\":\"urn:porelo-planner:NoSuchProject\",\"title\":\"NoSuchProject\","
                        + "\"status\":404,\"detail\":\"walk357\",\"parameters\":{\"project\":\"walk357\"}}"
            })
    void aPlannerRefusalReachesTheAgentWithItsNameStatusAndBodyUnchanged(String refusal)
            throws Exception {
        int status = Integer.parseInt(refusal.substring(0, 3));
        planner.status = status;
        planner.body = refusal.substring(4);
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> answer = result(session.handle(call(3, "getStory", Map.of("story", "story-a"))));

        String name = (String) ((Map<?, ?>) Json.parse(planner.body)).get("title");
        assertThat(answer.get("isError")).as("a tool error").isEqualTo(true);
        assertThat(answer.get("structuredContent"))
                .as("name, status and body as the planner sent them")
                .isEqualTo(
                        Json.parseDecimals(
                                "{\"error\":\""
                                        + name
                                        + "\",\"parameters\":{\"status\":"
                                        + status
                                        + ",\"body\":"
                                        + planner.body
                                        + "}}"));
    }

    // Harm: a save made twice, since its key was dropped or changed on the way to the planner.
    @Test
    void aSavesKeyReachesThePlannerAsTheTaskWroteItAndNoneIsMadeUp() throws Exception {
        planner.body = null;
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        Map<String, Object> keyed = Map.of("requestKey", "a.save_1-B", "text", "Seen.");
        Map<String, Object> unkeyed = Map.of("text", "Seen.");

        session.handle(call(1, "comment", Map.of("issue", "issue-a", "body", keyed)));
        session.handle(call(2, "comment", Map.of("issue", "issue-b", "body", unkeyed)));

        assertThat(
                        Json.parseDecimals(
                                planner.bodyOf(
                                        "tasks POST /projects/walk357/issues/issue-a/comments")))
                .as("the key as the task's agent wrote it")
                .isEqualTo(keyed);
        assertThat(
                        Json.parseDecimals(
                                planner.bodyOf(
                                        "tasks POST /projects/walk357/issues/issue-b/comments")))
                .as("a save without a key stays without one")
                .isEqualTo(unkeyed);
    }

    // Harm: the planner's word on a save asked for by its key is lost on the way, or its
    // description no longer tells a save never taken from one to look up first, and the agent makes
    // it twice.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "save-never-taken 404 NeverTaken",
                "save-no-longer-kept 410 NoLongerKept",
                "save-not-told 404 SaveNotTold"
            })
    void aSaveAskedForByItsKeyAnswersWhatBecameOfItByName(String refusal) throws Exception {
        String[] parts = refusal.split(" ");
        String name = parts[2];
        String answered = PlannerDaemonTest.answer(parts[0] + ".json");
        Map<String, Object> example = OpenApiToolsTest.object(Json.parseDecimals(answered));
        assertThat(OpenApiTools.of(PlannerCommandTest.description()).tools())
                .as("getSave's own words tell the agent what the name means")
                .anySatisfy(
                        tool -> {
                            assertThat(tool.name()).isEqualTo("getSave");
                            assertThat(tool.description()).contains(name + " (" + parts[1] + ")");
                        });
        planner.status = Integer.parseInt(parts[1]);
        planner.body = answered;
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        Map<?, ?> answer = result(session.handle(call(1, "getSave", Map.of("save", "a.save_1-B"))));

        assertThat(planner.seen)
                .as("the key goes where a save's id goes, unchanged")
                .anyMatch(seen -> seen.startsWith("tasks GET /projects/walk357/saves/a.save_1-B "));
        assertThat(answer.get("isError")).as("a tool error").isEqualTo(true);
        assertThat(answer.get("structuredContent"))
                .as("named as the planner names it, its body whole")
                .isEqualTo(
                        Json.parseDecimals(
                                "{\"error\":\""
                                        + name
                                        + "\",\"parameters\":{\"status\":"
                                        + planner.status
                                        + ",\"body\":"
                                        + planner.body
                                        + "}}"));
    }

    // Harm: a task without a certificate sending its call unsigned, or the refusal lost.
    @Test
    void aSigningRefusalIsAJsonRpcErrorNamingItAndNothingReachesThePlanner() throws Exception {
        StandInDaemon.Method uncertified =
                (parameters, replies) -> {
                    throw new CallFailed("TaskUncertified", Map.of());
                };
        McpSession session = session(Map.of("SignFor", uncertified));

        Map<?, ?> error = error(session.handle(call(4, "getStory", Map.of("story", "story-a"))));

        assertThat(error.get("code").toString()).as("a JSON-RPC error").isEqualTo("-32603");
        assertThat((String) error.get("message"))
                .as("naming the daemon's refusal")
                .contains("NOT_SIGNED")
                .contains("TaskUncertified");
        assertThat(planner.seen)
                .as("nothing reaches the planner but the read of its run")
                .allMatch(seen -> seen.startsWith("tasks GET /run "));
    }

    // Harm: an agent whose task cannot sign for the planner sees its planner tools simply missing
    // and never learns why, so it neither tells the person nor waits for the fix.
    @Test
    void anUncertifiedTaskSeesOneStatusToolNamingTheRefusalItsParametersAndItsDescription()
            throws Exception {
        StandInDaemon.Method uncertified =
                (parameters, replies) -> {
                    throw new CallFailed(
                            "TaskUncertified", Map.of("reason", "marker vault locked"));
                };
        McpSession session = session(Map.of("SignFor", uncertified));

        List<Map<?, ?>> listed = tools(session);
        Map<?, ?> answer = result(session.handle(call(11, TaskTools.STATUS, Map.of())));

        assertThat(listed)
                .as("the daemon's tools, no planner tool, and the one status tool")
                .anyMatch(tool -> tool.get("name").equals("Start"))
                .noneMatch(tool -> tool.get("name").equals("getStory"))
                .filteredOn(tool -> tool.get("name").equals(TaskTools.STATUS))
                .hasSize(1);
        String description =
                (String)
                        listed.stream()
                                .filter(tool -> tool.get("name").equals(TaskTools.STATUS))
                                .findFirst()
                                .orElseThrow()
                                .get("description");
        assertThat(description)
                .as("the refusal, its parameter and porelod's own words for it")
                .contains("TaskUncertified")
                .contains("marker vault locked")
                .contains("SignFor found no certified key of the task's own");
        assertThat(answer.get("isError")).as("answered, not refused: %s", answer).isEqualTo(false);
        assertThat(content(answer))
                .as("the same, as data")
                .containsEntry("offered", false)
                .containsEntry("reason", "NOT_SIGNED")
                .containsEntry("refusal", "TaskUncertified")
                .containsEntry("parameters", Map.of("reason", "marker vault locked"))
                .containsKey("description");
        assertThat(Json.write(listed) + Json.write(answer))
                .as("no path of the person's")
                .doesNotContain(planner.runtime().toString());
    }

    // Harm: porelo-mcp built against a planner client whose task form porelod does not sign, so
    // every planner call of a task is refused.
    @Test
    void theTaskFormIsTheOnePorelodSignsForThePlannerService() {
        assertThat(PlannerSignature.NAMESPACE)
                .as("the namespace porelod builds from the service's name")
                .isEqualTo("porelo-service-" + TaskSigner.SERVICE);
        assertThat(PlannerSignature.TASK_REQUEST)
                .as("the label porelod checks the bytes begin with")
                .isEqualTo("porelo-service-" + TaskSigner.SERVICE + "-task-request-1");
    }

    // Harm: a task whose project signs for another service only either reaching the planner, or
    // left without a word on why it has no planner tools.
    @Test
    void aTaskWhoseProjectListsAnotherServiceSeesTheStatusToolNamingServiceNotSigned()
            throws Exception {
        StandInDaemon.Method ledgerOnly =
                (parameters, replies) -> {
                    if (!"ledger".equals(parameters.get("service"))) {
                        throw new CallFailed(
                                "ServiceNotSigned",
                                Map.of("service", String.valueOf(parameters.get("service"))));
                    }
                    throw new IllegalStateException("signed for a service the task never asks");
                };
        McpSession session = session(Map.of("SignFor", ledgerOnly));

        List<Map<?, ?>> listed = tools(session);
        Map<?, ?> answer = result(session.handle(call(12, TaskTools.STATUS, Map.of())));

        assertThat(listed)
                .as("the daemon's tools, no planner tool, and the one status tool")
                .anyMatch(tool -> tool.get("name").equals("Start"))
                .noneMatch(tool -> tool.get("name").equals("getStory"))
                .anyMatch(tool -> tool.get("name").equals(TaskTools.STATUS));
        assertThat(content(answer))
                .as("porelod's refusal for the planner, with its own words")
                .containsEntry("offered", false)
                .containsEntry("reason", "NOT_SIGNED")
                .containsEntry("refusal", "ServiceNotSigned")
                .containsEntry("parameters", Map.of("service", "planner"));
        assertThat((String) content(answer).get("description"))
                .as("the error's words in the socket's description")
                .contains("not one the project file's signed list names");
        assertThat(planner.seen)
                .as("nothing reaches the planner but the read of its run")
                .allMatch(seen -> seen.startsWith("tasks GET /run "));
    }

    // Harm: an agent on a machine without a running planner told nothing, or told the path of the
    // person's runtime directory.
    @Test
    void aTaskWhoseMachineRunsNoPlannerSeesTheStatusToolSayingSoAndItGoesWhenThePlannerComes()
            throws Exception {
        Path runtime = Files.createDirectory(directory.resolve("none"));
        PlannerCommandTest.owned(runtime);
        Supplier<PlannerSockets> nothing =
                () -> PlannerClient.sockets(Map.of("XDG_RUNTIME_DIR", runtime.toString()));
        java.util.concurrent.atomic.AtomicBoolean started =
                new java.util.concurrent.atomic.AtomicBoolean();
        McpSession session =
                session(
                        Map.of("SignFor", keys.signFor()),
                        () -> started.get() ? sockets() : nothing.get(),
                        "porelo-walk357_coord");

        List<Map<?, ?>> before = tools(session);
        Map<?, ?> notRunning = result(session.handle(call(12, TaskTools.STATUS, Map.of())));
        started.set(true);
        Map<?, ?> running = result(session.handle(call(13, TaskTools.STATUS, Map.of())));
        List<Map<?, ?>> after = tools(session);

        assertThat(Json.write(before))
                .as("the status tool says no planner runs, and names no path")
                .contains(TaskTools.STATUS)
                .contains("NOT_RUNNING")
                .contains("no planner runs for this account on this machine")
                .doesNotContain(runtime.toString());
        assertThat(content(notRunning))
                .as("its call says the same")
                .containsEntry("offered", false)
                .containsEntry("reason", "NOT_RUNNING");
        assertThat(content(running))
                .as("its call reads again and finds the planner started meanwhile")
                .containsEntry("offered", true);
        assertThat(after)
                .as("the planner's tools, and the status tool gone")
                .anyMatch(tool -> tool.get("name").equals("getStory"))
                .noneMatch(tool -> tool.get("name").equals(TaskTools.STATUS));
    }

    // Harm: a planner operation named as porelo-mcp's own status tool, silently shadowed by it, so
    // the agent is told the planner is offered while its operation cannot be called.
    @Test
    void aPlannerOperationNamedAsTheStatusToolRefusesTheDescription() throws Exception {
        planner.openApi =
                PlannerCommandTest.description()
                        .replaceFirst(
                                "\"operationId\": *\"getStory\"",
                                "\"operationId\": \"" + TaskTools.STATUS + "\"");
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        List<Map<?, ?>> listed = tools(session);
        Map<?, ?> answer = result(session.handle(call(15, TaskTools.STATUS, Map.of())));

        assertThat(listed)
                .as("one tool of that name, the status tool")
                .filteredOn(tool -> tool.get("name").equals(TaskTools.STATUS))
                .hasSize(1);
        assertThat(content(answer))
                .as("the description refused, not the planner offered")
                .containsEntry("offered", false)
                .containsEntry("reason", "DESCRIPTION_REFUSED");
    }

    // Harm: a task's call meeting a busy planner told anything but the planner's own refusal and
    // its wait, or its planner tools taken away.
    @Test
    void aTasksCallMeetingABusyPlannerGetsItsRefusalWithItsWaitAndKeepsThePlannersTools()
            throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        tools(session);
        planner.status = 503;
        planner.body = "{\"title\":\"VerifierBusy\",\"status\":503}";
        planner.retryAfter = "1";

        Map<?, ?> busy = result(session.handle(call(14, "getStory", Map.of("story", "story-a"))));
        List<Map<?, ?>> after = tools(session);

        assertThat(busy.get("isError")).as("a tool error").isEqualTo(true);
        assertThat(content(busy))
                .as("the planner's refusal, with the seconds to wait")
                .isEqualTo(
                        Json.parseDecimals(
                                "{\"error\":\"VerifierBusy\",\"parameters\":{\"status\":503,"
                                        + "\"body\":"
                                        + planner.body
                                        + ",\"retryAfter\":1}}"));
        assertThat(after)
                .as("the planner's tools stay offered")
                .anyMatch(tool -> tool.get("name").equals("getStory"));
    }

    // Harm: a task cut off from a planner its unit started anew, until the task ends.
    @Test
    void aPlannerStartedAnewBetweenTwoCallsIsReachedByTheSecond() throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        Map<?, ?> first = result(session.handle(call(16, "getStory", Map.of("story", "story-a"))));
        planner.startAnew();

        Map<?, ?> second = result(session.handle(call(17, "getStory", Map.of("story", "story-a"))));

        assertThat(first.get("isError")).as("answered: %s", first).isEqualTo(false);
        assertThat(second.get("isError")).as("answered: %s", second).isEqualTo(false);
        assertThat(tools(session))
                .as("its tools still offered")
                .anyMatch(tool -> tool.get("name").equals("getStory"));
    }

    // Harm: a task's call signed under another task's name, or under a task of the same name in
    // another project, which the daemon was never to give.
    @ParameterizedTest
    @ValueSource(strings = {"porelo-walk357_other", "porelo-other_coord", "coord"})
    void aPrincipalNamingAnotherTaskIsRefusedAndNothingIsSent(String served) throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()), this::sockets, served);

        Map<?, ?> error = error(session.handle(call(5, "getStory", Map.of("story", "story-a"))));

        assertThat((String) error.get("message"))
                .as("names the principal and the task served")
                .contains(PRINCIPAL)
                .contains(served);
        assertThat(planner.callers).as("no signed request reaches the planner").isEmpty();
    }

    // Harm: a task of the project porelo, whose container says the name once, left without the
    // planner's tools; one made before that spelling is named porelo-<task>.
    @ParameterizedTest
    @ValueSource(strings = {"porelo_coord", "porelo-coord"})
    void aTaskOfTheProjectPoreloReachesThePlannersTools(String served) throws Exception {
        TaskKeys own =
                new TaskKeys(
                        PlannerCommandTest.owned(Files.createDirectory(directory.resolve("own"))),
                        "task:porelo:coord");
        planner.certifiers = own.allowed();
        McpSession session = session(Map.of("SignFor", own.signFor()), this::sockets, served);

        assertThat(tools(session))
                .as("the planner's tools offered")
                .anyMatch(tool -> tool.get("name").equals("getStory"));
        Map<?, ?> answer = result(session.handle(call(5, "getStory", Map.of("story", "story-a"))));
        assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
        assertThat(planner.callers)
                .as("signed as the task of the project porelo")
                .containsOnly("task:porelo:coord");
    }

    // Harm: a task of the project porelo signed for as another of its tasks, or a task of another
    // project taken for one of it, and the other way round.
    @ParameterizedTest
    @CsvSource({
        "task:porelo:coord, porelo_other",
        "task:porelo:coord, porelo-other",
        "task:porelo:coord, porelo-porelo_coord",
        "task:porelo:coord, porelo-walk357_coord",
        "task:walk357:coord, porelo_coord",
        "task:walk357:coord, porelo-coord"
    })
    void aPrincipalOfAnotherTaskThanThePoreloOneServedIsRefused(String principal, String served)
            throws Exception {
        McpSession session =
                session(Map.of("SignFor", keys.signFor(() -> principal)), this::sockets, served);

        Map<?, ?> error = error(session.handle(call(5, "getStory", Map.of("story", "story-a"))));

        assertThat((String) error.get("message"))
                .as("names the principal and the task served")
                .contains("NOT_SIGNED")
                .contains(principal)
                .contains(served);
        assertThat(planner.callers).as("no signed request reaches the planner").isEmpty();
    }

    // Harm: a task whose container holds a short name of its project or its own left without the
    // planner's tools.
    @Test
    void aTaskWithAShortNameReachesThePlannerByThePrincipalItWasStartedWith() throws Exception {
        started = PRINCIPAL;
        McpSession session =
                session(Map.of("SignFor", keys.signFor()), this::sockets, "porelo-w_c");

        assertThat(tools(session))
                .as("the planner's tools offered")
                .anyMatch(tool -> tool.get("name").equals("getStory"));
        Map<?, ?> answer = result(session.handle(call(5, "getStory", Map.of("story", "story-a"))));
        assertThat(answer.get("isError")).as("answered: %s", answer).isEqualTo(false);
        assertThat(planner.callers).as("signed as the task").containsOnly(PRINCIPAL);
    }

    // Harm: a call signed as another task passing because the container's name fits it.
    @ParameterizedTest
    @ValueSource(strings = {"task:walk357:other", "task:other:coord", "task:walk357:coord-2"})
    void aPrincipalOtherThanTheOneStartedWithIsRefusedThoughTheContainerFitsIt(String other)
            throws Exception {
        started = other;
        McpSession session =
                session(Map.of("SignFor", keys.signFor()), this::sockets, "porelo-walk357_coord");

        Map<?, ?> error = error(session.handle(call(5, "getStory", Map.of("story", "story-a"))));

        assertThat((String) error.get("message"))
                .as("names the principal signed and the one served")
                .contains("NOT_SIGNED")
                .contains(PRINCIPAL)
                .contains(other);
        assertThat(planner.callers).as("no signed request reaches the planner").isEmpty();
    }

    // Harm: a planner's tool that hangs on a porelod that takes the signing and never answers it.
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void aSigningTheDaemonNeverAnswersRefusesThePlannersToolInTime() throws Exception {
        McpSession session =
                session(
                        Map.of("SignFor", (parameters, replies) -> replies.awaitGone()),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.parse("services=0.1"));

        Map<?, ?> error = error(session.handle(call(5, "getStory", Map.of("story", "story-a"))));

        assertThat((String) error.get("message"))
                .as("says who did not answer")
                .contains("NOT_SIGNED")
                .contains("porelod did not answer within 3 seconds")
                .contains(TaskSigner.NAME);
        assertThat(planner.callers).as("no request reaches the planner").isEmpty();
    }

    // Harm: a client keeping a task's tool list while the planner's tools come and go, so it calls
    // what is gone or never sees what came.
    @Test
    void aTasksListAndDiscoveryAreKeptByNoClient() throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        Map<String, Object> modern =
                Map.of(
                        "_meta",
                        Map.of(
                                McpSession.PROTOCOL_VERSION,
                                "2026-07-28",
                                McpSession.CLIENT_CAPABILITIES,
                                Map.of()));

        for (String method : List.of("tools/list", "server/discover")) {
            Map<?, ?> answer = result(session.handle(ContractToolsTest.request(1, method, modern)));

            assertThat((java.math.BigDecimal) answer.get("ttlMs"))
                    .as("how long %s holds", method)
                    .isZero();
        }
    }

    // Harm: a faulty daemon's principal that reads as another project's task beside the container's
    // own, filling the planner tools' project with it, or one that writes a line of its own into
    // the log.
    @ParameterizedTest
    @ValueSource(
            strings = {"task:my_app:t1", "task:my:app_t1", "task:my_app:t1\nporelo-mcp: forged"})
    void aPrincipalBeyondPorelosNamesIsRefusedAndNothingIsSent(String principal) throws Exception {
        McpSession session =
                session(
                        Map.of("SignFor", keys.signFor(() -> principal)),
                        this::sockets,
                        "porelo-my_app_t1");

        Map<?, ?> error = error(session.handle(call(6, "getStory", Map.of("story", "story-a"))));

        assertThat((String) error.get("message"))
                .as("refused as not signed, on one line")
                .startsWith("NOT_SIGNED")
                .doesNotContain("\n");
        assertThat(planner.callers).as("no signed request reaches the planner").isEmpty();
    }

    // Harm: a planner started after the task never offered, or a stopped one taking the daemon's
    // tools down with it.
    @Test
    void aPlannerStartedLaterIsOfferedAtTheNextListAndNoneRunningNamesNotRunning()
            throws Exception {
        Path runtime = Files.createDirectory(directory.resolve("none"));
        PlannerCommandTest.owned(runtime);
        Supplier<PlannerSockets> nothing =
                () -> PlannerClient.sockets(Map.of("XDG_RUNTIME_DIR", runtime.toString()));
        java.util.concurrent.atomic.AtomicBoolean started =
                new java.util.concurrent.atomic.AtomicBoolean();
        McpSession session =
                session(
                        Map.of("SignFor", keys.signFor()),
                        () -> started.get() ? sockets() : nothing.get(),
                        "porelo-walk357_coord");

        List<Map<?, ?>> before = tools(session);
        Map<?, ?> notRunning =
                error(session.handle(call(6, "getStory", Map.of("story", "story-a"))));
        started.set(true);
        List<Map<?, ?>> after = tools(session);
        started.set(false);
        Map<?, ?> gone = error(session.handle(call(7, "getStory", Map.of("story", "story-a"))));
        List<Map<?, ?>> afterGone = tools(session);

        assertThat(before)
                .as("the daemon's tools only, while no planner runs")
                .anyMatch(tool -> tool.get("name").equals("Start"))
                .noneMatch(tool -> tool.get("name").equals("getStory"));
        assertThat((String) notRunning.get("message"))
                .as("a planner call names NOT_RUNNING")
                .contains("NOT_RUNNING");
        assertThat(after)
                .as("the planner's tools once it runs")
                .anyMatch(tool -> tool.get("name").equals("getStory"));
        assertThat((String) gone.get("message"))
                .as("a planner gone since names NOT_RUNNING")
                .contains("NOT_RUNNING");
        assertThat(afterGone)
                .as("the planner's tools absent again while it does not run")
                .anyMatch(tool -> tool.get("name").equals("Start"))
                .noneMatch(tool -> tool.get("name").equals("getStory"));
    }

    // Harm: a task's calls signed under one principal and then another, or under a name that is no
    // task's, reaching the planner all the same.
    @Test
    void aPrincipalOfAnotherShapeOrOneThatChangesIsRefused() throws Exception {
        java.util.concurrent.atomic.AtomicInteger signed =
                new java.util.concurrent.atomic.AtomicInteger();
        McpSession changing =
                session(
                        Map.of(
                                "SignFor",
                                keys.signFor(
                                        () ->
                                                signed.incrementAndGet() <= 2
                                                        ? PRINCIPAL
                                                        : "task:other357:coord")));
        McpSession misshapen = session(Map.of("SignFor", keys.signFor(() -> "coord")));

        Map<?, ?> first = result(changing.handle(call(1, "getStory", Map.of("story", "story-a"))));
        Map<?, ?> changed = error(changing.handle(call(2, "getStory", Map.of("story", "story-a"))));
        Map<?, ?> shapeless =
                error(misshapen.handle(call(3, "getStory", Map.of("story", "story-a"))));

        assertThat(first.get("isError")).as("the first principal's call").isEqualTo(false);
        assertThat((String) changed.get("message"))
                .as("a principal other than the first is refused, naming it and the task served")
                .contains("task:other357:coord")
                .contains("porelo-walk357_coord");
        assertThat((String) shapeless.get("message"))
                .as("a principal of no task's shape is refused")
                .contains("\"coord\"");
        assertThat(planner.callers)
                .as("only the first principal's two requests reach the planner")
                .hasSize(2);
    }

    // Harm: an agent's call meant for the daemon sent to the planner, or the other way, when both
    // use one name.
    @Test
    void aPlannerOperationNamedAsADaemonMethodOffersNoPlannerTool() throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> fixture =
                (Map<String, Object>) Json.parseDecimals(PlannerCommandTest.description());
        ((Map<String, Object>) fixture.get("paths"))
                .put(
                        "/projects/{project}/start",
                        Map.of(
                                "post",
                                Map.of(
                                        "operationId",
                                        "Start",
                                        "x-mcp",
                                        true,
                                        "x-mcp-access",
                                        "write",
                                        "tags",
                                        List.of("plan"),
                                        "parameters",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "project",
                                                        "in",
                                                        "path",
                                                        "required",
                                                        true,
                                                        "schema",
                                                        Map.of("type", "string"))),
                                        "responses",
                                        Map.of("204", Map.of("description", "Empty")))));
        planner.openApi = Json.write(fixture);
        McpSession session = session(Map.of("SignFor", keys.signFor()));

        List<Map<?, ?>> tools = tools(session);

        assertThat(tools)
                .as("the daemon's Start, once, and no planner tool")
                .noneMatch(tool -> tool.get("name").equals("getStory"))
                .filteredOn(tool -> tool.get("name").equals("Start"))
                .hasSize(1);
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("names the clash")
                .contains("Start is named as a daemon method");
    }

    // Harm: a task offered a planner operation its start never granted, or one of them signed for
    // and sent.
    @Test
    void onlyTheGrantedOperationIsListedAndAnotherIsRefusedByNameBeforeItIsSigned()
            throws Exception {
        McpSession session = granted(StandInDaemon.granting("getStory"::equals));

        List<String> names = plannerTools(session);
        int signed = signatures();
        Map<?, ?> refused = result(session.handle(call(1, "listStories", Map.of())));

        assertThat(names).as("what the grant allows, alone").containsExactly("getStory");
        assertThat(refused.get("isError")).as("a tool error: %s", refused).isEqualTo(true);
        assertThat(content(refused))
                .as("the planner's own name for it, and the operation")
                .containsEntry("error", "OperationNotGranted")
                .containsEntry("parameters", Map.of("operation", "listStories"));
        assertThat(signatures()).as("nothing signed for it").isEqualTo(signed);
        assertThat(planner.seen)
                .as("nothing sent for it")
                .noneMatch(seen -> seen.contains("/stories"));
        assertThat(plannerTools(session))
                .as("the granted tool stays offered")
                .containsExactly("getStory");
    }

    // Harm: an agent that calls without listing first passes the grant by.
    @Test
    void aFirstCallWithoutAListAsksForTheGrantAndHoldsToIt() throws Exception {
        McpSession session = granted(StandInDaemon.granting("getStory"::equals));

        Map<?, ?> refused = result(session.handle(call(1, "listStories", Map.of())));
        Map<?, ?> answered =
                result(session.handle(call(2, "getStory", Map.of("story", "story-a"))));

        assertThat(content(refused)).as("refused").containsEntry("error", "OperationNotGranted");
        assertThat(answered.get("isError")).as("answered: %s", answered).isEqualTo(false);
        assertThat(questions()).as("asked once for both calls").hasSize(1);
    }

    // Harm: a grant that only reads taken for one that writes, since the daemon was not told what
    // each operation does.
    @Test
    @SuppressWarnings("unchecked")
    void theDaemonIsAskedForEachOperationWithItsKindAndAccess() throws Exception {
        plannerTools(granted(StandInDaemon.granting(name -> true)));

        Map<String, Object> question = questions().getFirst();
        assertThat(question).as("asked for the planner").containsEntry("service", "planner");
        assertThat((List<Object>) question.get("operations"))
                .as("each operation below a project, with its access")
                .hasSize(53)
                .contains(
                        Map.of("name", "getStory", "kind", "tool", "access", "read"),
                        Map.of("name", "setStoryText", "kind", "tool", "access", "write"));
    }

    // Harm: a grant narrowed after the list turned into something else than the planner's own
    // refusal, or taking the tools still granted away.
    @Test
    void aGrantNarrowedAfterTheListIsThePlannersRefusalAndTheOthersStayOffered() throws Exception {
        McpSession session = granted(StandInDaemon.granting(name -> true));
        plannerTools(session);
        planner.status = 403;
        planner.body = "{\"title\":\"OperationNotGranted\",\"status\":403}";

        Map<?, ?> refused = result(session.handle(call(1, "listStories", Map.of())));

        assertThat(planner.seen)
                .as("the planner judged it")
                .anyMatch(seen -> seen.startsWith("tasks GET /projects/walk357/stories "));
        assertThat(refused.get("isError")).as("a tool error").isEqualTo(true);
        assertThat(content(refused))
                .as("the planner's refusal")
                .containsEntry("error", "OperationNotGranted");
        assertThat(plannerTools(session)).as("still offered").contains("getStory");
    }

    // Harm: a task offered every operation of the planner where nobody said it may have any.
    @ParameterizedTest
    @ValueSource(strings = {"absent", "refused", "nothing", "no list"})
    void withoutAGrantNoPlannerToolIsOfferedAndTheStatusToolSaysWhy(String how) throws Exception {
        StandInDaemon.Method grant =
                switch (how) {
                    case "refused" ->
                            (parameters, replies) -> {
                                throw new CallFailed(
                                        "ServiceNotSigned", Map.of("service", "planner"));
                            };
                    case "no list" -> (parameters, replies) -> replies.last(Map.of());
                    default -> StandInDaemon.granting(name -> false);
                };
        McpSession session =
                session(
                        how.equals("absent")
                                ? StandInDaemon.signingWithoutTheGrant()
                                : StandInDaemon.signing(),
                        Map.of("SignFor", keys.signFor(), PlannerGrant.NAME, grant),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.DEFAULT);

        List<String> names = plannerTools(session);
        Map<String, Object> status =
                content(result(session.handle(call(1, TaskTools.STATUS, Map.of()))));
        String called = session.handle(call(2, "getStory", Map.of("story", "story-a")));

        assertThat(names).as("the status tool alone").containsExactly(TaskTools.STATUS);
        assertThat(status)
                .as("why")
                .containsEntry("offered", false)
                .containsEntry("reason", "NOT_GRANTED");
        switch (how) {
            case "absent" -> assertThat(status).containsEntry("refusal", "MethodNotFound");
            case "refused" ->
                    assertThat(status)
                            .containsEntry("refusal", "ServiceNotSigned")
                            .containsEntry("parameters", Map.of("service", "planner"));
            default -> assertThat(status).doesNotContainKey("refusal");
        }
        assertThat(called)
                .as("a call is refused by name")
                .contains(how.equals("nothing") ? "OperationNotGranted" : "NOT_GRANTED");
        assertThat(planner.seen)
                .as("no call reaches the planner")
                .noneMatch(seen -> seen.contains("/projects/"));
    }

    // Harm: a task held to the grant it had at its first list, although the person widened it, or
    // keeping one the daemon no longer confirms.
    @Test
    void eachListAsksAnewAndAQuestionThatFailsDropsTheGrantKnown() throws Exception {
        java.util.concurrent.atomic.AtomicReference<java.util.Set<String>> allowed =
                new java.util.concurrent.atomic.AtomicReference<>(java.util.Set.of("getStory"));
        McpSession session =
                granted(
                        (parameters, replies) -> {
                            java.util.Set<String> now = allowed.get();
                            if (now.isEmpty()) {
                                throw new CallFailed("TaskUncertified", Map.of());
                            }
                            StandInDaemon.granting(now::contains).call(parameters, replies);
                        });

        List<String> before = plannerTools(session);
        allowed.set(java.util.Set.of("getStory", "listStories"));
        List<String> widened = plannerTools(session);
        allowed.set(java.util.Set.of());
        List<String> dropped = plannerTools(session);
        Map<?, ?> error = error(session.handle(call(1, "getStory", Map.of("story", "story-a"))));

        assertThat(before).containsExactly("getStory");
        assertThat(widened).containsExactlyInAnyOrder("getStory", "listStories");
        assertThat(dropped).containsExactly(TaskTools.STATUS);
        assertThat((String) error.get("message"))
                .as("the call asks again and is refused with the daemon's word")
                .contains("NOT_GRANTED")
                .contains("TaskUncertified");
    }

    // Harm: an operation offered because a faulty daemon named it, although nobody asked for it.
    @Test
    void aNameAnsweredButNotAskedAndAnotherKindAreNotOffered() throws Exception {
        McpSession session =
                granted(
                        (parameters, replies) ->
                                replies.last(
                                        Map.of(
                                                "granted",
                                                List.of(
                                                        Map.of("name", "getStory", "kind", "tool"),
                                                        Map.of(
                                                                "name",
                                                                "listStories",
                                                                "kind",
                                                                "prompt"),
                                                        Map.of(
                                                                "name", "endPlan", "kind",
                                                                "tool")))));

        assertThat(plannerTools(session)).as("what was asked").containsExactly("getStory");
        assertThat(error(session.handle(call(1, "endPlan", Map.of()))).get("message"))
                .as("still no tool")
                .isEqualTo("No tool 'endPlan'");
    }

    // Harm: a slow answer to an older question giving back a grant a newer answer took away.
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void anOlderAnswerNeverReplacesANewerOne() throws Exception {
        java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        McpSession session =
                granted(
                        (parameters, replies) -> {
                            if (asked.incrementAndGet() == 2) {
                                arrived.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                }
                                StandInDaemon.granting(name -> true).call(parameters, replies);
                            } else {
                                StandInDaemon.granting("getStory"::equals)
                                        .call(parameters, replies);
                            }
                        });
        plannerTools(session);
        java.util.concurrent.atomic.AtomicReference<String> late =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread slow = Thread.ofVirtual().start(() -> late.set(Json.write(tools(session))));
        arrived.await();
        plannerTools(session);
        release.countDown();
        slow.join();

        assertThat(late.get())
                .as("the slow list holds what the newer answer grants")
                .contains("\"name\":\"getStory\"")
                .doesNotContain("\"name\":\"listStories\"");
        assertThat(content(result(session.handle(call(1, "listStories", Map.of())))))
                .as("the newer answer holds")
                .containsEntry("error", "OperationNotGranted");
    }

    // Harm: a write the client took back carried out all the same, since its cancel came while the
    // grant was asked.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @org.junit.jupiter.api.Timeout(30)
    void aCallCancelledWhileTheGrantIsAskedIsNeverSent(boolean streamed) throws Exception {
        Cancellation cancellation = new Cancellation();
        TaskTools tools =
                toolbox(
                        StandInDaemon.signing(),
                        Map.of(
                                "SignFor",
                                keys.signFor(),
                                PlannerGrant.NAME,
                                (parameters, replies) -> {
                                    cancellation.cancel();
                                    StandInDaemon.granting(name -> true).call(parameters, replies);
                                }),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.DEFAULT);
        Tool tool =
                java.util.Objects.requireNonNull(tools.tool("setStoryText", new Cancellation()));
        Map<String, Object> arguments = Map.of("story", "story-a", "body", Map.of());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> {
                            if (streamed) {
                                tools.daemon(tool).stream(
                                        tool.method(), arguments, reply -> {}, cancellation);
                            } else {
                                tools.daemon(tool).call(tool.method(), arguments, cancellation);
                            }
                        })
                .as("ended by the cancel")
                .isInstanceOf(CallFailed.class);

        assertThat(planner.seen)
                .as("the write never reaches the planner")
                .noneMatch(seen -> seen.contains("/projects/"));
    }

    // Harm: a signing nobody waits for any more holding the daemon until its limit, or the request
    // the agent took back sent to the planner all the same.
    @ParameterizedTest
    @ValueSource(strings = {"getStory", "plantedGive"})
    @org.junit.jupiter.api.Timeout(60)
    void aCallCancelledWhileItIsSignedClosesTheSigningAndIsNeverSent(String operation)
            throws Exception {
        boolean file = operation.equals("plantedGive");
        if (file) {
            planner.openApi = OpenApiToolsTest.withFiles();
        }
        java.util.concurrent.atomic.AtomicInteger signings =
                new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch gone = new CountDownLatch(1);
        StandInDaemon.Method signing = keys.signFor();
        TaskTools tools =
                toolbox(
                        StandInDaemon.signing(),
                        Map.of(
                                "SignFor",
                                (parameters, replies) -> {
                                    if (signings.incrementAndGet() == 1) {
                                        // The description's own request.
                                        signing.call(parameters, replies);
                                        return;
                                    }
                                    asked.countDown();
                                    replies.awaitGone();
                                    gone.countDown();
                                },
                                PlannerGrant.NAME,
                                StandInDaemon.granting(name -> true)),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.DEFAULT);
        Tool tool = java.util.Objects.requireNonNull(tools.tool(operation, new Cancellation()));
        Map<String, Object> arguments = file ? Map.of() : Map.of("story", "story-a");
        Cancellation cancellation = new Cancellation();
        CompletableFuture<Throwable> ended = new CompletableFuture<>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                tools.daemon(tool).call(tool.method(), arguments, cancellation);
                                ended.completeExceptionally(new AssertionError("answered"));
                            } catch (RuntimeException ex) {
                                ended.complete(ex);
                            }
                        });
        assertThat(asked.await(10, TimeUnit.SECONDS)).as("the signing was asked").isTrue();

        cancellation.cancel();

        assertThat(gone.await(5, TimeUnit.SECONDS))
                .as("the signing's connection closed long before its 30 seconds")
                .isTrue();
        assertThat(ended.get(5, TimeUnit.SECONDS))
                .as("the call ended by the cancel")
                .isInstanceOf(CallFailed.class);
        assertThat(planner.seen)
                .as("the call never reaches the planner")
                .noneMatch(seen -> seen.contains("/projects/"));
    }

    // Harm: an agent's first call of a planner tool, taken back while the planner's description is
    // signed for, holding the daemon until the limit.
    @Test
    @org.junit.jupiter.api.Timeout(60)
    void aFirstCallCancelledWhileTheDescriptionIsSignedForClosesTheSigning() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch gone = new CountDownLatch(1);
        McpSession session =
                session(
                        Map.of(
                                "SignFor",
                                (parameters, replies) -> {
                                    asked.countDown();
                                    replies.awaitGone();
                                    gone.countDown();
                                }));
        Streams streams =
                new Streams(
                        message -> true,
                        new Streams.Registry(),
                        false,
                        () -> {},
                        () -> {},
                        cancellation -> () -> {});
        CompletableFuture<String> answered =
                CompletableFuture.supplyAsync(
                        () ->
                                session.handle(
                                        call(5, "getStory", Map.of("story", "story-a")), streams));
        assertThat(asked.await(10, TimeUnit.SECONDS)).as("the signing was asked").isTrue();

        session.handle(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":"
                        + "{\"requestId\":5}}",
                streams);

        assertThat(gone.await(5, TimeUnit.SECONDS))
                .as("the signing's connection closed long before its 30 seconds")
                .isTrue();
        assertThat(error(answered.get(5, TimeUnit.SECONDS)).get("message"))
                .as("the call ended by the cancel")
                .asString()
                .contains("NOT_SIGNED");
        assertThat(planner.callers).as("no request reaches the planner").isEmpty();
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("a cancel is no fault of the planner's to name")
                .isEmpty();
    }

    // Harm: a call the agent took back signed and sent all the same, since its cancel came between
    // the finding of its tool and its run.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @org.junit.jupiter.api.Timeout(60)
    void aCallCancelledOnceItsToolIsFoundIsNeverSent(boolean streamed) throws Exception {
        McpSession session = session(Map.of("SignFor", keys.signFor()));
        java.util.concurrent.atomic.AtomicReference<Streams> shared =
                new java.util.concurrent.atomic.AtomicReference<>();
        String cancel =
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":"
                        + "{\"requestId\":5}}";
        java.util.concurrent.atomic.AtomicInteger watches =
                new java.util.concurrent.atomic.AtomicInteger();
        Streams streams =
                new Streams(
                        message -> true,
                        new Streams.Registry(),
                        streamed,
                        () -> {},
                        () -> {},
                        cancellation ->
                                () -> {
                                    if (watches.incrementAndGet() == 1) {
                                        // The tool is found, its place not given back yet.
                                        session.handle(cancel, shared.get());
                                    }
                                });
        shared.set(streams);

        session.handle(
                ContractToolsTest.request(
                        5,
                        "tools/call",
                        Map.of(
                                "name",
                                "getStory",
                                "arguments",
                                Map.of("story", "story-a"),
                                "_meta",
                                streamed ? Map.of("progressToken", "p") : Map.of())),
                streams);
        streams.awaitAll();

        assertThat(watches).as("the cancel came").hasPositiveValue();
        assertThat(planner.seen)
                .as("the description was read, and the call never reaches the planner")
                .isNotEmpty()
                .noneMatch(seen -> seen.contains("/projects/"));
    }

    // Harm: a first call again waiting out a signing nobody can end, since the planner's
    // description was dropped just as its tool was looked up.
    @Test
    void aPlannersToolIsLookedUpSoThatItCanBeEndedEvenOnceItsDescriptionIsRead() throws Exception {
        TaskTools tools =
                toolbox(
                        StandInDaemon.signing(),
                        Map.of(
                                "SignFor",
                                keys.signFor(),
                                PlannerGrant.NAME,
                                StandInDaemon.granting(name -> true)),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.DEFAULT);

        assertThat(tools.tool("getStory", new Cancellation())).as("the tool, read").isNotNull();

        assertThat(tools.reads("getStory")).as("may be read again at any time").isTrue();
        assertThat(tools.reads("Start")).as("a daemon's tool is always there").isFalse();
    }

    // Harm: a call signed and sent on an answer that a newer one took back while it waited.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @org.junit.jupiter.api.Timeout(30)
    void aFirstCallWhoseAnswerWasOvertakenHoldsToTheNewerOne(boolean newerFails) throws Exception {
        java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        McpSession session =
                granted(
                        (parameters, replies) -> {
                            if (asked.incrementAndGet() == 1) {
                                arrived.countDown();
                                try {
                                    release.await();
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                }
                                StandInDaemon.granting(name -> true).call(parameters, replies);
                            } else if (newerFails) {
                                throw new CallFailed("TaskUncertified", Map.of());
                            } else {
                                StandInDaemon.granting("getStory"::equals)
                                        .call(parameters, replies);
                            }
                        });
        java.util.concurrent.atomic.AtomicReference<String> answer =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread slow =
                Thread.ofVirtual()
                        .start(() -> answer.set(session.handle(call(1, "listStories", Map.of()))));
        arrived.await();
        plannerTools(session);
        release.countDown();
        slow.join();

        assertThat(answer.get())
                .as("refused as the newer answer says")
                .contains(newerFails ? "NOT_GRANTED" : "OperationNotGranted");
        assertThat(planner.seen)
                .as("nothing sent for it")
                .noneMatch(seen -> seen.contains("/projects/"));
    }

    // Harm: an agent in a task told a path of the person's machine by a daemon's faulty answer.
    @Test
    void anAnswerThatCannotBeReadTellsTheAgentNoPath() throws Exception {
        McpSession session = granted((parameters, replies) -> replies.text("no JSON"));

        String called = session.handle(call(1, "getStory", Map.of("story", "story-a")));
        String listed = Json.write(tools(session));

        assertThat(called).as("named").contains("NOT_GRANTED");
        assertThat(called + listed)
                .as("no path of the daemon's socket")
                .doesNotContain(directory.toString());
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("standard error, which the person reads, names the socket")
                .contains(daemon.socket().toString());
    }

    /** The tools listed that are not the daemon's. */
    private List<String> plannerTools(McpSession session) throws Exception {
        java.util.Set<String> daemons =
                StandInDaemon.read(StandInDaemon.signing()).tools().stream()
                        .map(Tool::name)
                        .collect(java.util.stream.Collectors.toSet());
        return tools(session).stream()
                .map(tool -> (String) tool.get("name"))
                .filter(name -> !daemons.contains(name))
                .toList();
    }

    private int signatures() {
        return (int)
                daemon.calls.stream().filter(call -> call.getKey().equals(TaskSigner.NAME)).count();
    }

    private List<Map<String, Object>> questions() {
        return daemon.calls.stream()
                .filter(call -> call.getKey().equals(PlannerGrant.NAME))
                .map(Map.Entry::getValue)
                .toList();
    }

    // Harm: every tool list held for as long as the planner's socket does not answer.
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aReadingThatHangsHoldsNoOtherLookAtTheTools() throws Exception {
        planner.stalls = true;
        McpSession session =
                session(
                        Map.of("SignFor", keys.signFor()),
                        this::sockets,
                        "porelo-walk357_coord",
                        LimitFactors.parse("services=0.2"));
        Thread first = Thread.ofVirtual().start(() -> tools(session));
        for (int i = 0;
                i < 200 && planner.seen.stream().noneMatch(s -> s.startsWith("tasks GET /openapi"));
                i++) {
            Thread.sleep(25);
        }

        long begun = System.nanoTime();
        List<Map<?, ?>> meanwhile = tools(session);
        java.time.Duration took = java.time.Duration.ofNanos(System.nanoTime() - begun);
        first.join(20_000);

        assertThat(planner.seen)
                .as("the first look's reading reached the stalling listener")
                .anyMatch(seen -> seen.startsWith("tasks GET /openapi"));
        assertThat(took).as("answered at once").isLessThan(java.time.Duration.ofSeconds(2));
        assertThat(meanwhile)
                .as("the daemon's tools meanwhile")
                .anyMatch(tool -> tool.get("name").equals("Start"));
    }

    private PlannerSockets sockets() {
        return PlannerClient.sockets(Map.of("XDG_RUNTIME_DIR", planner.runtime().toString()));
    }

    private McpSession session(Map<String, StandInDaemon.Method> methods) throws Exception {
        return session(methods, this::sockets, "porelo-walk357_coord");
    }

    private McpSession session(
            Map<String, StandInDaemon.Method> methods,
            Supplier<PlannerSockets> address,
            String task)
            throws Exception {
        return session(methods, address, task, LimitFactors.DEFAULT);
    }

    private McpSession session(
            Map<String, StandInDaemon.Method> methods,
            Supplier<PlannerSockets> address,
            String task,
            LimitFactors limits)
            throws Exception {
        Map<String, StandInDaemon.Method> answered = new java.util.HashMap<>(methods);
        answered.putIfAbsent(PlannerGrant.NAME, StandInDaemon.granting(name -> true));
        return session(StandInDaemon.signing(), answered, address, task, limits);
    }

    /** A task whose grant is what the given method answers. */
    private McpSession granted(StandInDaemon.Method grant) throws Exception {
        return session(Map.of("SignFor", keys.signFor(), PlannerGrant.NAME, grant));
    }

    private McpSession session(
            String document,
            Map<String, StandInDaemon.Method> methods,
            Supplier<PlannerSockets> address,
            String task,
            LimitFactors limits)
            throws Exception {
        return new McpSession(toolbox(document, methods, address, task, limits), "test", tracing);
    }

    private TaskTools toolbox(
            String document,
            Map<String, StandInDaemon.Method> methods,
            Supplier<PlannerSockets> address,
            String task,
            LimitFactors limits)
            throws Exception {
        Path at = Files.createTempDirectory(directory, "d");
        daemon = new StandInDaemon(at, document, methods);
        closing.add(daemon);
        SocketDaemon socket =
                new SocketDaemon(daemon.socket(), limits, tracing, Lines.printed(System.err));
        OpenApiTools.DaemonDescription described = socket.describe(Lines.printed(System.err));
        TaskSigner signer = new TaskSigner(socket, task, started);
        return new TaskTools(
                described.tools(),
                socket,
                new PlannerClient(
                        address,
                        PlannerClient.Connector.CLIENT,
                        limits,
                        Clock.systemUTC(),
                        signer,
                        tracing),
                signer,
                new PlannerGrant(socket::ask),
                Transfers.of(new TaskFiles(socket::ask), Duration.ofSeconds(10)),
                lines,
                described.errors());
    }

    static String call(int id, String tool, Map<String, Object> arguments) {
        return Json.write(
                Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        id,
                        "method",
                        "tools/call",
                        "params",
                        Map.of("name", tool, "arguments", arguments)));
    }

    @SuppressWarnings("unchecked")
    static List<Map<?, ?>> tools(McpSession session) {
        Map<?, ?> listed =
                (Map<?, ?>)
                        ((Map<?, ?>)
                                        Json.parse(
                                                session.handle(
                                                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\"}")))
                                .get("result");
        return (List<Map<?, ?>>) listed.get("tools");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> content(Map<?, ?> result) {
        return (Map<String, Object>) result.get("structuredContent");
    }

    @SuppressWarnings("unchecked")
    static Map<?, ?> error(String answer) {
        Map<String, Object> parsed = (Map<String, Object>) Json.parseDecimals(answer);
        assertThat(parsed).as("an error: %s", answer).containsKey("error");
        return (Map<?, ?>) parsed.get("error");
    }

    @SuppressWarnings("unchecked")
    static Map<?, ?> result(String answer) {
        Map<String, Object> parsed = (Map<String, Object>) Json.parseDecimals(answer);
        assertThat(parsed).as("a result: %s", answer).containsKey("result");
        return (Map<?, ?>) parsed.get("result");
    }
}
