package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.wire.Json;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.fuin.porelo.wire.varlink.VarlinkServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A task's own socket that reaches the planner: the daemon's tools beside the planner's, each
 * planner request signed by the task's key through the daemon, which a planner verifies with {@code
 * ssh-keygen}.
 */
class TaskPlannerTest {

    static final String PRINCIPAL = "task:walk357:coord";

    /** The marker porelo's Tasks1 sets above {@code SignFor}. */
    static final String SIGN_FOR_MARKER =
            "# x-mcp: false porelo-mcp's own call to sign for a service, never an agent's tool";

    @TempDir Path directory;

    private TaskKeys keys;

    private StandInPlanner planner;

    private final List<AutoCloseable> closing = new ArrayList<>();

    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();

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
                .as("the daemon's tools and the planner's 42")
                .anyMatch(tool -> tool.get("name").equals("getStory"))
                .anyMatch(tool -> tool.get("name").equals("Start"));
        java.util.Set<String> daemons =
                Commands.toolsOf(
                                StandInDaemon.tasks1Signing(),
                                new PrintStream(new ByteArrayOutputStream()))
                        .stream()
                        .map(Tool::name)
                        .collect(java.util.stream.Collectors.toSet());
        List<Map<?, ?>> planned =
                tools.stream().filter(tool -> !daemons.contains(tool.get("name"))).toList();
        assertThat(planned)
                .as("the planner's 42 operations whose path names a project")
                .hasSize(42)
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
                "SaveNotHere 404 NeverTaken",
                "SaveNoLongerKept 410 NoLongerKept",
                "SaveNotHere 404 SaveNotTold"
            })
    void aSaveAskedForByItsKeyAnswersWhatBecameOfItByName(String refusal) throws Exception {
        String[] parts = refusal.split(" ");
        String name = parts[2];
        Map<String, Object> example = OpenApiToolsTest.fixture();
        for (String at :
                List.of(
                        "components",
                        "responses",
                        parts[0],
                        "content",
                        "application/problem+json",
                        "examples",
                        name,
                        "value")) {
            example = OpenApiToolsTest.object(example.get(at));
            assertThat(example).as("the description's example of %s at %s", name, at).isNotNull();
        }
        planner.status = Integer.parseInt(parts[1]);
        planner.body = Json.write(example);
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
        VarlinkServer.Method uncertified =
                (caller, parameters, replies) -> {
                    throw new VarlinkException("org.fuin.porelo.Tasks1.TaskUncertified", Map.of());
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
        VarlinkServer.Method uncertified =
                (caller, parameters, replies) -> {
                    throw new VarlinkException(
                            "org.fuin.porelo.Tasks1.TaskUncertified",
                            Map.of("reason", "marker vault locked"));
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
                .containsEntry("refusal", "org.fuin.porelo.Tasks1.TaskUncertified")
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
        VarlinkServer.Method ledgerOnly =
                (caller, parameters, replies) -> {
                    if (!"ledger".equals(parameters.get("service"))) {
                        throw new VarlinkException(
                                "org.fuin.porelo.Tasks1.ServiceNotSigned",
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
                .containsEntry("refusal", "org.fuin.porelo.Tasks1.ServiceNotSigned")
                .containsEntry("parameters", Map.of("service", "planner"));
        assertThat((String) content(answer).get("description"))
                .as("the comment above the error in the socket's interface")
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

    // Harm: an agent given SignFor as a tool, and with it a task's signature over bytes of
    // its own choosing, by one wrong marker of the daemon.
    @Test
    void signForIsNoToolEvenWhenTheDaemonMarksItForAgents() throws Exception {
        String marked = StandInDaemon.tasks1Signing().replace(SIGN_FOR_MARKER, "# x-mcp: true");
        PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);

        List<Tool> described = Commands.toolsOf(marked, err);
        List<Tool> offered = ServeCommand.withoutSigning(described, err);

        assertThat(described).as("the fixture marks it").extracting(Tool::name).contains("SignFor");
        assertThat(offered).as("no tool").extracting(Tool::name).doesNotContain("SignFor");
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .as("named")
                .contains("SignFor is marked for agents");
    }

    private PlannerSockets sockets() {
        return PlannerClient.sockets(Map.of("XDG_RUNTIME_DIR", planner.runtime().toString()));
    }

    private McpSession session(Map<String, VarlinkServer.Method> methods) throws Exception {
        return session(methods, this::sockets, "porelo-walk357_coord");
    }

    private McpSession session(
            Map<String, VarlinkServer.Method> methods,
            Supplier<PlannerSockets> address,
            String task)
            throws Exception {
        return session(methods, address, task, LimitFactors.DEFAULT);
    }

    private McpSession session(
            Map<String, VarlinkServer.Method> methods,
            Supplier<PlannerSockets> address,
            String task,
            LimitFactors limits)
            throws Exception {
        Path at = Files.createTempDirectory(directory, "d");
        StandInDaemon daemon = new StandInDaemon(at, StandInDaemon.tasks1Signing(), methods);
        closing.add(daemon);
        SocketDaemon socket = new SocketDaemon(daemon.socket());
        TaskSigner signer = new TaskSigner(socket, task);
        PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8);
        return new McpSession(
                new TaskTools(
                        Commands.toolsOf(StandInDaemon.tasks1Signing(), err),
                        socket,
                        new PlannerClient(
                                address,
                                PlannerClient.Connector.CLIENT,
                                limits,
                                Clock.systemUTC(),
                                signer),
                        signer,
                        err,
                        TaskTools.errors(StandInDaemon.tasks1Signing())),
                "test");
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
