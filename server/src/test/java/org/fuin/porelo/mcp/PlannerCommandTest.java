package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.mcp.ContractToolsTest.request;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.contracts.base.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code porelo-mcp planner}: a person's own client gets one tool per operation the running planner
 * marks for agents, each call the planner's own answer, and no tools when no planner runs.
 */
class PlannerCommandTest {

    @TempDir Path parent;

    // Harm: an agent offered an operation the planner keeps for the person, or a refusal lost.
    @Test
    void theToolsAreTheOperationsMarkedForAgentsAndACallIsThePlannersAnswer() throws Exception {
        final String description = description();
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description;
            final Path runtime = planner.runtime();
            planner.body = "{\"id\":\"p#1\",\"state\":\"Backlog\"}";
            // Framed in chunks, as the planner's server frames an answer where it chooses.
            planner.chunked = true;

            final Ran read =
                    run(
                            runtime,
                            request(1, "tools/list", Map.of()),
                            request(
                                    2,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getIssue",
                                            "arguments",
                                            Map.of("project", "p", "issue", "p#1"))));
            planner.status = 409;
            planner.body = "{\"title\":\"RunChanged\",\"detail\":\"the run changed\"}";
            final Ran refused =
                    run(
                            runtime,
                            request(
                                    3,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getIssue",
                                            "arguments",
                                            Map.of("project", "p", "issue", "p#1"))));

            assertThat(StdioCommandTest.toolNames(read.answers.get(0)))
                    .as("the operations marked true: %s", read.err)
                    .containsExactlyInAnyOrderElementsOf(meant(description))
                    .doesNotContain("saveMoves", "getDescription", "getRun");
            assertThat(result(read.answers.get(1)).get("structuredContent"))
                    .as("the planner's answer")
                    .isEqualTo(Map.of("id", "p#1", "state", "Backlog"));
            assertThat(planner.seen)
                    .as("every request on the person's socket, none on the tasks'")
                    .allMatch(line -> line.startsWith("planner "));
            assertThat(planner.seen)
                    .as("the call went to the issue's path, its segment encoded")
                    .anyMatch(line -> line.startsWith("planner GET /projects/p/issues/p%231 "));
            assertThat(result(refused.answers.get(0)).get("isError"))
                    .as("a refusal is a tool error")
                    .isEqualTo(true);
            assertThat(result(refused.answers.get(0)).get("structuredContent").toString())
                    .as("with the planner's name, status and words")
                    .contains("RunChanged")
                    .contains("409")
                    .contains("the run changed");
        }
    }

    // Harm: the person's agent cannot read the plan or its events, sets the plan's inputs or ends
    // it, which only the person may, or reads a log gone past its oldest revision as no events.
    @Test
    void anAgentReadsThePlanAndItsEventsButNeitherSetsItsInputsNorEndsIt() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            final Path runtime = planner.runtime();
            final String head = PlannerDaemonTest.answer("get-plan-placements.json");
            planner.body = head;
            final Ran read =
                    run(
                            runtime,
                            request(1, "tools/list", Map.of()),
                            request(
                                    2,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getPlan",
                                            "arguments",
                                            Map.of(
                                                    "project",
                                                    "p",
                                                    "plan",
                                                    "mock-plan",
                                                    "placements",
                                                    true))));
            final String page = PlannerDaemonTest.answer("get-plan-events-page.json");
            planner.body = page;
            final Ran paged = run(runtime, request(3, "tools/call", events(1)));
            final String gone = PlannerDaemonTest.answer("revision-gone.json");
            planner.status = 410;
            planner.body = gone;
            final Ran refused = run(runtime, request(4, "tools/call", events(1)));

            assertThat(StdioCommandTest.toolNames(read.answers.get(0)))
                    .as(
                            "the plan's reads are tools, what only the person may do is none: %s",
                            read.err)
                    .contains("getPlan", "getPlanEvents", "queryPlans")
                    .doesNotContain("setPlanInputs", "endPlan");
            assertThat(result(read.answers.get(1)).get("structuredContent"))
                    .as("the plan's head with its placements, as the planner answered it")
                    .isEqualTo(Json.parseDecimals(head));
            assertThat(result(paged.answers.get(0)).get("structuredContent"))
                    .as("a page of events naming the revision its next page starts at")
                    .isEqualTo(Json.parseDecimals(page))
                    .satisfies(
                            content ->
                                    assertThat(((Map<?, ?>) content).containsKey("next")).isTrue());
            assertThat(planner.seen)
                    .as("each read went to its path on the person's socket, its query as given")
                    .anyMatch(
                            line ->
                                    line.startsWith(
                                            "planner GET /projects/p/plans/mock-plan?placements=true "))
                    .anyMatch(
                            line ->
                                    line.startsWith(
                                            "planner GET /projects/p/plans/mock-plan/events?since=1 "))
                    .noneMatch(line -> line.startsWith("tasks "));
            assertThat(result(refused.answers.get(0)).get("isError"))
                    .as("a revision no longer kept is a tool error, never an empty page")
                    .isEqualTo(true);
            assertThat(result(refused.answers.get(0)).get("structuredContent"))
                    .as("named RevisionGone, with the status and the body naming the oldest kept")
                    .isEqualTo(
                            Json.parseDecimals(
                                    "{\"error\":\"RevisionGone\",\"parameters\":{\"status\":410,\"body\":"
                                            + gone
                                            + "}}"));
        }
    }

    // Harm: an agent releases or changes a draft, which only the person may, or takes a machine
    // without the homeserver for a project without a draft and never says what is missing.
    @Test
    void anAgentReadsADraftButNeverReleasesItAndLearnsThatPlansNeedTheHomeserver()
            throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            final String missing = PlannerDaemonTest.answer("plans-need-homeserver.json");
            planner.status = 403;
            planner.body = missing;
            final Ran ran =
                    run(
                            planner.runtime(),
                            request(1, "tools/list", Map.of()),
                            request(
                                    2,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getDraft",
                                            "arguments",
                                            Map.of("project", "p", "plan", "plan-1"))));

            assertThat(StdioCommandTest.toolNames(ran.answers.get(0)))
                    .as("the plans and drafts are read, never made, changed or released")
                    .contains("listPlans", "getProjectPlans", "getDraft")
                    .doesNotContain("createDraft", "putDraft", "deleteDraft", "releasePlan");
            assertThat(planner.seen)
                    .as("the draft is asked for by its plan's id")
                    .anyMatch(
                            line -> line.startsWith("planner GET /projects/p/plans/plan-1/draft "));
            assertThat(result(ran.answers.get(1)).get("isError"))
                    .as("the refusal is a tool error")
                    .isEqualTo(true);
            assertThat(result(ran.answers.get(1)).get("structuredContent"))
                    .as("named PlansNeedHomeserver, with its status and the planner's words")
                    .isEqualTo(
                            Json.parseDecimals(
                                    "{\"error\":\"PlansNeedHomeserver\",\"parameters\":{\"status\":403,\"body\":"
                                            + missing
                                            + "}}"));
        }
    }

    // Harm: the one read whose path takes nothing is refused for a missing project, or is sent to a
    // project's path, so the person's agent never sees the plans of all projects.
    @Test
    void thePlansOfEveryProjectAreReadWithoutAnArgument() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            planner.body = "{\"plans\":[]}";
            final Ran ran =
                    run(
                            planner.runtime(),
                            request(
                                    1,
                                    "tools/call",
                                    Map.of("name", "listPlans", "arguments", Map.of())));

            assertThat(result(ran.answers.get(0)).get("structuredContent"))
                    .as("the planner's answer: %s", ran.err)
                    .isEqualTo(Map.of("plans", List.of()));
            assertThat(planner.seen)
                    .as("asked at the one path that names no project")
                    .anyMatch(line -> line.startsWith("planner GET /plans "));
        }
    }

    private static Map<String, Object> events(int since) {
        return Map.of(
                "name",
                "getPlanEvents",
                "arguments",
                Map.of("project", "p", "plan", "mock-plan", "since", since));
    }

    // Harm: an agent told a timeout or a bare failure while the Porelo-Vault is locked retries
    // blind or gives up instead of waiting for the person's unlock.
    @Test
    void aWriteWhileTheVaultIsLockedReachesTheAgentAsVaultLockedWithTheBodyWhole()
            throws Exception {
        final String problem = PlannerDaemonTest.answer("vault-locked.json");
        final Object body =
                Json.parseDecimals(PlannerDaemonTest.answer("set-story-text.request.json"));
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            planner.status = 503;
            planner.retryAfter = "30";
            planner.body = problem;

            final Ran ran =
                    run(
                            planner.runtime(),
                            request(
                                    1,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "setStoryText",
                                            "arguments",
                                            Map.of(
                                                    "project", "sample", "story", "story-a", "body",
                                                    body))));

            assertThat(result(ran.answers.get(0)).get("isError"))
                    .as("a tool error, not a timeout: %s", ran.err)
                    .isEqualTo(true);
            assertThat(result(ran.answers.get(0)).get("structuredContent"))
                    .as(
                            "named VaultLocked, with the status, the body as it came and the header's wait")
                    .isEqualTo(
                            Json.parseDecimals(
                                    "{\"error\":\"VaultLocked\",\"parameters\":{\"status\":503,\"body\":"
                                            + problem
                                            + ",\"retryAfter\":30}}"));
            assertThat(planner.seen)
                    .as("the refused call was the write itself")
                    .anyMatch(
                            line ->
                                    line.startsWith(
                                            "planner PUT /projects/sample/stories/story-a/text "));
        }
    }

    // Harm: a platform label an agent sets is dropped or changed before the planner sees it.
    @Test
    void anIssuesTopicAndPlatformLabelsReachThePlannerAsSent() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            planner.body = null;

            final Ran ran =
                    run(
                            planner.runtime(),
                            request(
                                    1,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "setIssueText",
                                            "arguments",
                                            Map.of(
                                                    "project",
                                                    "sample",
                                                    "issue",
                                                    "issue-a",
                                                    "body",
                                                    Json.parseDecimals(StandInPlanner.LABELLED)))));

            assertThat(result(ran.answers.get(0)).get("isError"))
                    .as("answered: %s", ran.err)
                    .isEqualTo(false);
            assertThat(
                            Json.parseDecimals(
                                    planner.bodyOf(
                                            "planner PUT /projects/sample/issues/issue-a/text")))
                    .as("the labels tests and windows as the agent sent them")
                    .isEqualTo(Json.parseDecimals(StandInPlanner.LABELLED));
        }
    }

    // Harm: the planner's own answer reshaped by rules meant for the daemon's run results.
    @Test
    void aPlannerAnswerNamedResultIsShownWholeAsItCame() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = description();
            final Path runtime = planner.runtime();
            planner.body = "{\"result\":\"x\",\"resultKind\":\"LAST_LINES\"}";

            final Ran ran =
                    run(
                            runtime,
                            request(
                                    1,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "getIssue",
                                            "arguments",
                                            Map.of("project", "p", "issue", "p#1"))));

            assertThat(result(ran.answers.get(0)).get("content"))
                    .as("one text, the answer whole: %s", ran.err)
                    .isEqualTo(
                            List.of(
                                    Map.of(
                                            "type",
                                            "text",
                                            "text",
                                            "{\"result\":\"x\",\"resultKind\":\"LAST_LINES\"}")));
        }
    }

    // Harm: a description that is no JSON ends the person's session instead of offering none.
    @Test
    void aDescriptionThatIsNoJsonOffersNoToolsAndSaysSo() throws Exception {
        try (StandInPlanner planner = new StandInPlanner(parent)) {
            planner.openApi = "{\"openapi\":";
            final Ran ran = run(planner.runtime(), request(1, "tools/list", Map.of()));

            assertThat(StdioCommandTest.toolNames(ran.answers.get(0))).as("no tools").isEmpty();
            assertThat(ran.err).as("says why").contains("no tools offered").contains("not JSON");
        }
    }

    // Harm: a planner on another machine reached through an option, a host or an address.
    @Test
    void anArgumentNamingAMachineIsRefused() throws Exception {
        final String java = ProcessHandle.current().info().command().orElseThrow();
        for (final List<String> extra :
                List.of(
                        List.of("--host", "elsewhere"),
                        List.of("--socket", "/tmp/x"),
                        List.of("x"))) {
            final List<String> command =
                    new ArrayList<>(
                            List.of(
                                    java,
                                    "-cp",
                                    System.getProperty("java.class.path"),
                                    Main.class.getName(),
                                    "planner"));
            command.addAll(extra);
            final Ran ran =
                    run(
                            command,
                            owned(
                                    Files.createDirectories(
                                            parent.resolve(
                                                    "r" + extra.size() + extra.get(0).length()))));

            assertThat(ran.code).as("refused: %s", extra).isEqualTo(Main.REFUSED);
            assertThat(ran.err).as("says why").contains("planner takes no argument");
        }
    }

    // Harm: an agent told of tools that cannot answer, or a missing planner not named.
    @Test
    void withNoPlannerRunningItOffersNoToolsAndSaysSo() throws Exception {
        final Path runtime = owned(Files.createDirectory(parent.resolve("run")));

        final Ran ran = run(runtime, request(1, "tools/list", Map.of()));

        assertThat(StdioCommandTest.toolNames(ran.answers.get(0))).as("no tools").isEmpty();
        assertThat(ran.err).as("says why").contains("no tools offered").contains("NOT_RUNNING");
        assertThat(ran.code).as("ends with its input").isZero();
    }

    /** The operation ids the fixture marks {@code x-mcp: true}, read from its JSON alone. */
    @SuppressWarnings("unchecked")
    static List<String> meant(String description) {
        final List<String> meant = new ArrayList<>();
        final Map<String, Object> paths =
                (Map<String, Object>) ((Map<String, Object>) Json.parse(description)).get("paths");
        for (final Object item : paths.values()) {
            for (final Object operation : ((Map<String, Object>) item).values()) {
                if (operation instanceof Map<?, ?> fields
                        && Boolean.TRUE.equals(fields.get("x-mcp"))) {
                    meant.add((String) fields.get("operationId"));
                }
            }
        }
        assertThat(meant).as("the fixture marks operations for agents").hasSize(53);
        return meant;
    }

    static String description() throws IOException {
        try (var in =
                PlannerCommandTest.class.getResourceAsStream("/porelo-contracts/planner.json")) {
            if (in == null) {
                throw new IllegalStateException("The planner's description is not a test resource");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static Path owned(Path directory) throws IOException {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        return directory;
    }

    private static Map<?, ?> result(Map<String, Object> answer) {
        return (Map<?, ?>) answer.get("result");
    }

    record Ran(int code, List<Map<String, Object>> answers, String err) {}

    private static Ran run(Path runtime, String... messages) throws Exception {
        final String java = ProcessHandle.current().info().command().orElseThrow();
        return run(
                List.of(
                        java,
                        "-cp",
                        System.getProperty("java.class.path"),
                        Main.class.getName(),
                        "planner"),
                runtime,
                messages);
    }

    /**
     * Runs a command over pipes with a runtime directory, one message per line, and reads it all.
     */
    @SuppressWarnings("unchecked")
    static Ran run(List<String> command, Path runtime, String... messages) throws Exception {
        return runIn(null, command, runtime, messages);
    }

    /** The same, started in a folder, or in this one when it is {@code null}. */
    static Ran runIn(Path folder, List<String> command, Path runtime, String... messages)
            throws Exception {
        final Ran ran =
                ranIn(folder, command, Map.of("XDG_RUNTIME_DIR", runtime.toString()), messages);
        assertThat(ran.answers())
                .as("one answer per request: %s", ran.err())
                .hasSize(messages.length);
        return ran;
    }

    /**
     * Every line a command writes up to the answer to one request, its input open until then: a
     * call that reports progress ends with the input.
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> linesUntilAnswered(
            Path folder, List<String> command, Path runtime, String message) throws Exception {
        final ProcessBuilder builder =
                new ProcessBuilder(command)
                        .directory(folder.toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
        final Process process = builder.start();
        final List<Map<String, Object>> lines = new ArrayList<>();
        try (OutputStream in = process.getOutputStream();
                var out = process.inputReader(StandardCharsets.UTF_8)) {
            in.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            String line = "";
            while (line != null && (lines.isEmpty() || !lines.getLast().containsKey("id"))) {
                line = out.readLine();
                if (line != null) {
                    lines.add((Map<String, Object>) Json.parseDecimals(line));
                }
            }
        } finally {
            process.destroy();
        }
        return lines;
    }

    @SuppressWarnings("unchecked")
    static Ran ranIn(
            Path folder, List<String> command, Map<String, String> environment, String... messages)
            throws Exception {
        final ProcessBuilder builder = new ProcessBuilder(command);
        if (folder != null) {
            builder.directory(folder.toFile());
        }
        builder.environment().putAll(environment);
        final Process process = builder.start();
        try (OutputStream in = process.getOutputStream()) {
            for (final String message : messages) {
                in.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        final String err =
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("it ends with its input").isTrue();
        final List<Map<String, Object>> answers = new ArrayList<>();
        for (final String line : out.lines().toList()) {
            answers.add((Map<String, Object>) Json.parseDecimals(line));
        }
        return new Ran(process.exitValue(), answers, err);
    }
}
