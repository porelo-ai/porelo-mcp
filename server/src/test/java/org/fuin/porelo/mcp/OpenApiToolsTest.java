package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.base.Json;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpenApiToolsTest {

    /** The planner's operations that carry a file, and so no body with a caller's key. */
    static final List<String> WITH_A_FILE = List.of("attachFile", "fetchAttachment");

    // Harm: an excluded operation becomes callable, or an allowed operation disappears.
    @Test
    void theToolListContainsExactlyTheAllowedOperationsOfTheRealDescription() throws Exception {
        Map<String, Object> fixture = fixture();
        List<String> allowed = new ArrayList<>();
        for (Object path : object(fixture.get("paths")).values()) {
            for (Object value : object(path).values()) {
                if (value instanceof Map<?, ?> operation
                        && Boolean.TRUE.equals(operation.get("x-mcp"))) {
                    allowed.add((String) operation.get("operationId"));
                }
            }
        }
        assertThat(allowed).as("the real description's allowed reference set").hasSize(53);
        OpenApiTools.Description described = OpenApiTools.of(Json.write(fixture));
        McpSession session = new McpSession(described.tools(), (method, args) -> Map.of(), "0");
        Map<String, Object> reply =
                object(
                        Json.parseExact(
                                Objects.requireNonNull(
                                        session.handle(
                                                Json.write(
                                                        Map.of(
                                                                "jsonrpc",
                                                                "2.0",
                                                                "id",
                                                                1,
                                                                "method",
                                                                "tools/list"))))));
        List<?> tools = (List<?>) object(reply.get("result")).get("tools");
        assertThat(tools.stream().map(value -> object(value).get("name")))
                .as("tools/list follows x-mcp without a handwritten operation list")
                .containsExactlyElementsOf(allowed)
                .doesNotContain("getRun", "putProject", "deleteProject");
        assertThat(described.tools())
                .as("each call uses the operationId")
                .allSatisfy(
                        tool ->
                                assertThat(tool.method())
                                        .as("the dispatch method")
                                        .isEqualTo(tool.name()));
    }

    // Harm: every planner tool gone for a note in the description, or an answer of an operation
    // that is no tool, which nothing here needs to read.
    @Test
    void whatIsNoAnswerOfAToolLeavesTheDescriptionReadable() throws Exception {
        Map<String, Object> fixture = fixture();
        Map<String, Object> noTool = new java.util.LinkedHashMap<>(operation("person"));
        noTool.put("x-mcp", "false for the person alone");
        noTool.put(
                "responses",
                Map.of("200", Map.of("$ref", "#/components/responses/Nowhere"), "x-note", "text"));
        object(fixture.get("paths")).put("/person", Map.of("get", noTool));
        object(fixture.get("paths")).put("x-note", "text");

        OpenApiTools.Description read = OpenApiTools.of(Json.write(fixture));

        assertThat(read.tools()).as("the fixture's tools").hasSize(53);
        assertThat(read.refusals()).as("and its refusals' names").contains("NoSuchStory");
    }

    // Harm: new planner capabilities require an adapter release before they can be called.
    @Test
    void anOperationAddedToACopyOfTheFixtureBecomesATool() throws Exception {
        Map<String, Object> fixture = fixture();
        object(fixture.get("paths")).put("/future", Map.of("get", operation("future")));
        assertThat(OpenApiTools.of(Json.write(fixture)).tools())
                .as("a future marked operation")
                .extracting(Tool::name)
                .hasSize(54)
                .contains("future");
    }

    // Harm: a task's tool that reaches the planner outside any project, where no principal's
    // project bounds it, or one that still lets the agent name the project.
    @Test
    void fixingTheProjectKeepsOnlyOperationsTakingItAndTakesItOutOfTheirInput() throws Exception {
        Map<String, Object> fixture = fixture();
        object(fixture.get("paths")).put("/future", Map.of("get", operation("future")));

        OpenApiTools.Description fixed = OpenApiTools.of(Json.write(fixture)).fixing("project");

        assertThat(fixed.tools())
                .as(
                        "the fixture's 52 operations under /projects/{project}, neither /plans nor /future")
                .extracting(Tool::name)
                .hasSize(52)
                .doesNotContain("future", "listPlans");
        assertThat(fixed.tools())
                .as("no input names the project")
                .allSatisfy(
                        tool -> {
                            assertThat(object(tool.inputSchema().get("properties")))
                                    .as(tool.name())
                                    .doesNotContainKey("project");
                            assertThat(String.valueOf(tool.inputSchema().get("required")))
                                    .as(tool.name())
                                    .doesNotContain("project");
                        });
        assertThat(fixed.operations())
                .as("the path still takes the project, which the caller fills, never the agent")
                .allSatisfy(
                        operation -> {
                            assertThat(operation.pathArguments()).contains("project");
                            assertThat(operation.requiredArguments()).doesNotContain("project");
                        });
    }

    // Harm: an agent cannot apply a correction the window offers, cannot reach a board read's
    // later pages, or sees a schema error instead of the last page, whose cursor is null.
    @Test
    void theRealDescriptionOffersCorrectionsAndPagedReadsWhoseLastPageValidates() throws Exception {
        Map<String, Tool> tools = new LinkedHashMap<>();
        OpenApiTools.of(Json.write(fixture()))
                .tools()
                .forEach(tool -> tools.put(tool.name(), tool));
        assertThat(tools)
                .as("the corrections marked for agents")
                .containsKeys("previewCorrection", "saveCorrection");
        assertThat(object(tools.get("saveCorrection").inputSchema().get("properties")))
                .as("the confirmation, with its seen versions, travels as the body")
                .containsKeys("project", "body");
        for (String read : List.of("listStories", "getOutline", "listIssues", "searchItems")) {
            Map<String, Object> properties =
                    object(tools.get(read).inputSchema().get("properties"));
            assertThat(properties).as(read + "'s paging parameters").containsKeys("limit", "after");
            assertThat(object(properties.get("after")).get("type"))
                    .as(read + "'s cursor is an opaque string")
                    .isEqualTo("string");
        }
        Map<String, Object> outlineInput =
                object(tools.get("getOutline").inputSchema().get("properties"));
        assertThat(object(outlineInput.get("state")).get("type"))
                .as("a filter is repeatable")
                .isEqualTo("array");
        Map<String, Object> outlineRoot = tools.get("getOutline").outputSchema();
        Map<String, Object> outline =
                object(object(outlineRoot.get("$defs")).get("components/schemas/Outline"));
        assertThat(types(outlineRoot, object(object(outline.get("properties")).get("next"))))
                .as("the output schema admits the last page's null cursor")
                .containsExactlyInAnyOrder("string", "null");
    }

    // Harm: a tool that saves takes no key, so an agent whose answer was lost makes the save twice,
    // or one that saves nothing promises a key it ignores.
    @Test
    void everyTrackerToolThatSavesTakesACallersKeyAndNoneThatOnlyReadsDoes() throws Exception {
        Set<String> savesNothing = Set.of("previewCorrection", "queryTracker");
        Map<String, Tool> tools = tools();
        List<String> saving = new ArrayList<>();
        List<String> keyed = new ArrayList<>();
        for (Object path : object(fixture().get("paths")).values()) {
            object(path)
                    .forEach(
                            (method, value) -> {
                                if (!(value instanceof Map<?, ?> operation)
                                        || !Boolean.TRUE.equals(operation.get("x-mcp"))
                                        || !operation.containsKey("requestBody")) {
                                    return;
                                }
                                String name = (String) operation.get("operationId");
                                if (WITH_A_FILE.contains(name)) {
                                    return;
                                }
                                if (List.of("tracker").equals(operation.get("tags"))
                                        && !savesNothing.contains(name)) {
                                    saving.add(name);
                                }
                                Map<String, Object> input = tools.get(name).inputSchema();
                                Map<String, Object> body =
                                        resolve(
                                                input,
                                                object(
                                                        object(input.get("properties"))
                                                                .get("body")));
                                if (everyFormTakesAKey(input, body)) {
                                    keyed.add(name);
                                }
                            });
        }

        assertThat(saving).as("the tracker's saving tools with a body").hasSize(15);
        assertThat(keyed)
                .as("the tools whose body takes requestKey")
                .containsExactlyInAnyOrderElementsOf(saving);
    }

    // Harm: the tool lacks a story's sections, its two leads or a part that null removes, so an
    // agent cannot rewrite or remove them, or its client refuses the null before the planner sees
    // it.
    @Test
    void setStoryTextTakesAStorysSectionsItsLeadsAndItsFourKnownParts() throws Exception {
        Map<String, Object> input = tools().get("setStoryText").inputSchema();
        Map<String, Object> request =
                resolve(input, object(object(input.get("properties")).get("body")));
        Map<String, Object> members = object(request.get("properties"));
        for (String part : List.of("acceptance", "toBeChecked", "plan", "openQuestions")) {
            assertThat(members).as("the story's part %s", part).containsKey(part);
            assertThat(types(input, object(members.get(part))))
                    .as("a text, or null that removes the part %s", part)
                    .containsExactlyInAnyOrder("string", "null");
        }
        for (String lead : List.of("covers", "whatMustBeTrue")) {
            assertThat(members).as("the story's lead %s", lead).containsKey(lead);
            assertThat(String.valueOf(request.get("required")))
                    .as("a write that leaves the lead %s as it is", lead)
                    .doesNotContain(lead);
            assertThat(resolve(input, object(members.get(lead))).get("type"))
                    .as("a text that null never removes, the lead %s", lead)
                    .isEqualTo("string");
        }
        assertThat(members).as("a section named by its heading").containsKey("sections");
        Map<String, Object> sections = resolve(input, object(members.get("sections")));
        assertThat(sections.get("type")).as("sections are a list, in order").isEqualTo("array");
        Map<String, Object> section =
                object(resolve(input, object(sections.get("items"))).get("properties"));
        assertThat(resolve(input, object(section.get("heading"))).get("type"))
                .as("a section's heading")
                .isEqualTo("string");
        assertThat(types(input, object(section.get("text"))))
                .as("a section's text, or null that removes it with its heading")
                .containsExactlyInAnyOrder("string", "null");
    }

    // Harm: an agent's client refuses windows or macos before the planner sees them, or lets a
    // tenth label through that the planner then refuses.
    @ParameterizedTest
    @ValueSource(strings = {"setIssueText", "setStoryText", "createIssue"})
    void aWriteOffersTheSevenTopicLabelsAndTheTwoPlatformLabels(String tool) throws Exception {
        Map<String, Object> input = tools().get(tool).inputSchema();
        Map<String, Object> request =
                resolve(input, object(object(input.get("properties")).get("body")));
        Map<String, Object> labels = member(input, request, "labels");
        if (labels.get("allOf") instanceof List<?> all && all.size() == 1) {
            labels = resolve(input, object(all.get(0)));
        }
        assertThat(labels.get("type")).as("%s takes its labels as a list", tool).isEqualTo("array");
        assertThat(((Number) labels.get("maxItems")).longValue())
                .as("%s takes at most nine labels", tool)
                .isEqualTo(9L);
        assertThat(list(resolve(input, object(labels.get("items"))).get("enum")))
                .as("the labels %s offers", tool)
                .containsExactlyInAnyOrder(
                        "documentation",
                        "security",
                        "tests",
                        "build",
                        "dependencies",
                        "performance",
                        "usability",
                        "windows",
                        "macos");
    }

    // Harm: an agent cannot read one item anew without refreshing the whole project, or the call
    // takes a body the planner refuses, or its answer fails the client's check.
    @Test
    void refreshItemTakesOnlyItsPathAndAnswersTheItemWithTheRevision() throws Exception {
        Tool refresh = tools().get("refreshItem");
        assertThat(refresh).as("refreshItem is marked for agents").isNotNull();
        assertThat(object(refresh.inputSchema().get("properties")))
                .as("the project and the item, no body")
                .containsOnlyKeys("project", "item");
        assertThat(list(refresh.inputSchema().get("required")))
                .as("both path parameters are required")
                .containsExactlyInAnyOrder("project", "item");
        Map<String, Object> output = resolve(refresh.outputSchema(), refresh.outputSchema());
        assertThat(output.get("type")).as("one object").isEqualTo("object");
        assertThat(list(output.get("required")))
                .as("the revision is always answered, a story or an issue only as the item is one")
                .contains("revision")
                .doesNotContain("story", "issue");
        assertThat(object(output.get("properties")))
                .as("a story or an issue, as getStory or getIssue answer it")
                .containsKeys("revision", "story", "issue");
    }

    // Harm: an agent cannot learn how its queued moves ended, or its client checks a move's answer
    // or a save's state against another shape than the planner answers.
    @Test
    void aQueuedMoveAnswersItsSaveWhichGetSaveReads() throws Exception {
        Map<String, Tool> tools = tools();
        Tool move = tools.get("moveIssues");
        Map<String, Object> moved = resolve(move.outputSchema(), move.outputSchema());
        assertThat(object(moved.get("properties")))
                .as("moveIssues answers the queued save and each issue's state")
                .containsOnlyKeys("save", "items");
        assertThat(list(moved.get("required")))
                .as("the save is absent when nothing was queued")
                .containsExactly("items");
        Tool save = tools.get("getSave");
        assertThat(save).as("getSave is marked for agents").isNotNull();
        assertThat(object(save.inputSchema().get("properties")))
                .as("the project and the save, no body")
                .containsOnlyKeys("project", "save");
        assertThat(list(save.inputSchema().get("required")))
                .as("both path parameters are required")
                .containsExactlyInAnyOrder("project", "save");
        Map<String, Object> state = resolve(save.outputSchema(), save.outputSchema());
        assertThat(list(state.get("required")))
                .as("a save's id, state and items are always answered")
                .containsExactlyInAnyOrder("id", "state", "items");
        assertThat(object(state.get("properties")))
                .as(
                        "how the save ended, the revision once saved, its note when the planner"
                                + " ended it, the reason once held")
                .containsOnlyKeys("id", "state", "ending", "revision", "reason", "note", "items");
        Map<String, Object> ending = member(save.outputSchema(), state, "ending");
        Map<String, Object> named =
                ending.get("allOf") instanceof List<?> all && all.size() == 1
                        ? resolve(save.outputSchema(), object(all.getFirst()))
                        : ending;
        assertThat(list(named.get("examples")))
                .as("the endings doc/planner-mcp.md says what to do after, none missing there")
                .containsExactlyInAnyOrder(
                        "SAVED", "NEEDLESS", "REFUSED", "UNKNOWN", "HELD", "NOT_SENT");
    }

    // Harm: an agent's client refuses a story's id in a move before the planner can judge it.
    @Test
    void moveIssuesTakesAStorysIdWhereItTakesAnIssues() throws Exception {
        Map<String, Object> input = tools().get("moveIssues").inputSchema();
        Map<String, Object> body = member(input, input, "body");
        Map<String, Object> moves = member(input, body, "moves");
        Map<String, Object> issue =
                member(input, resolve(input, object(moves.get("items"))), "issue");
        Map<String, Object> described =
                issue.get("allOf") instanceof List<?> all && all.size() == 1
                        ? resolve(input, object(all.getFirst()))
                        : issue;
        Pattern id = Pattern.compile((String) described.get("pattern"));
        Map<String, Object> answered =
                object(
                        object(Json.parseExact(PlannerDaemonTest.answer("get-story.json")))
                                .get("story"));
        String kept = (String) answered.get("id");
        for (String story : List.of(kept, "porelo-project#386")) {
            assertThat(id.matcher(story).find())
                    .as("a story's id %s passes the item's pattern %s", story, id)
                    .isTrue();
        }
    }

    // Harm: an ambiguous or unsupported contract is accepted and calls the wrong operation.
    @ParameterizedTest
    @ValueSource(
            strings = {"[]", "null", "42", "{\"openapi\":\"3.0.3\"}", "{\"openapi\":\"3.2.0\"}"})
    void anUnsupportedDocumentIsRefused(String json) {
        assertThatThrownBy(() -> OpenApiTools.of(json))
                .as("only an OpenAPI 3.1 object is supported")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OpenAPI");
    }

    // Harm: a planner's broken description ends the session instead of offering no tools.
    @Test
    void aDescriptionThatIsNoJsonIsRefusedAsSuch() {
        assertThatThrownBy(() -> OpenApiTools.of("{\"openapi\":\"3.1.0\",\"paths\":"))
                .as("truncated JSON")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not JSON");
    }

    // Harm: a long chain of references overflows the stack and ends the session.
    @Test
    void aLongReferenceChainInAnAnswerIsRefusedNotFollowedToTheEnd() {
        Map<String, Object> schemas = new LinkedHashMap<>();
        for (int i = 0; i < 5000; i++) {
            schemas.put("S" + i, Map.of("$ref", "#/components/schemas/S" + (i + 1)));
        }
        schemas.put("S5000", Map.of("type", "object"));
        Map<String, Object> operation = operation("read");
        operation.put(
                "responses", Map.of("200", response(Map.of("$ref", "#/components/schemas/S0"))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put("components", Map.of("schemas", schemas));
        assertThatThrownBy(() -> OpenApiTools.of(Json.write(root)))
                .as("a bounded refusal, not a StackOverflowError")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reference depth");
    }

    // Harm: an agent is offered a file operation it cannot use, or every planner tool is gone
    // because one operation carries a file.
    @Test
    void anOperationThatCarriesAFileTakesItsPathAndTellsWhereAFetchedOneIs() throws Exception {
        OpenApiTools.Description read = OpenApiTools.of(withFiles());
        Map<String, Tool> tools = new LinkedHashMap<>();
        read.tools().forEach(tool -> tools.put(tool.name(), tool));

        assertThat(tools.keySet())
                .as("every other tool beside them")
                .containsAll(
                        OpenApiTools.of(Json.write(fixture())).tools().stream()
                                .map(Tool::name)
                                .toList());
        Map<String, Object> taking = tools.get("plantedTake").inputSchema();
        assertThat(object(taking.get("properties"))).containsOnlyKeys("project", "file");
        assertThat((List<?>) taking.get("required")).asList().contains("file");
        assertThat(object(tools.get("plantedGive").outputSchema().get("properties")))
                .containsKeys("path", "contentType", "size", "url");
        assertThat(tools.get("plantedGive").description())
                .as("how an agent notices another file")
                .contains("`url`", "read the item again");
        assertThat(read.operations())
                .filteredOn(operation -> operation.notForTasks() != null)
                .extracting(OpenApiTools.Operation::id)
                .as("what the mark closes to a task")
                .contains("closedFile", "closedJson")
                .doesNotContain("plantedTake", "plantedGive");
    }

    // Harm: a mark nobody can read taken as none, and so an operation opened to a task.
    @ParameterizedTest
    @ValueSource(
            strings = {"\"false\"", "\"false \"", "\"no\"", "false", "\"false  two\"", "1", "null"})
    void aTaskMarkOfAnotherFormRefusesTheDescription(String mark) {
        Map<String, Object> operation = operation("read");
        operation.put("x-porelo-task", Json.parseExact(mark));

        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-porelo-task");
    }

    // Harm: every planner tool gone because a schema that only had to be looked at is a boolean or
    // leads nowhere, or a tool gone that is offered as JSON beside its file.
    @Test
    void lookingForAFileRefusesNoAnswerThatWasTakenBefore() throws Exception {
        Map<String, Object> any = operation("any");
        any.put("responses", Map.of("200", response(Map.of("$ref", "#/components/schemas/Any"))));
        Map<String, Object> text = operation("text");
        text.put("responses", answering("text/plain", Map.of("$ref", "#/components/no")));
        Map<String, Object> both = operation("both");
        both.put(
                "responses",
                Map.of(
                        "200",
                        Map.of(
                                "content",
                                Map.of(
                                        "application/json",
                                        Map.of("schema", Map.of("type", "object")),
                                        "application/zip",
                                        Map.of("schema", Map.of("format", "binary"))))));

        OpenApiTools.Description read =
                OpenApiTools.of(
                        Json.write(
                                Map.of(
                                        "openapi",
                                        "3.1.0",
                                        "components",
                                        Map.of("schemas", Map.of("Any", true)),
                                        "paths",
                                        Map.of(
                                                "/any", Map.of("get", any),
                                                "/text", Map.of("get", text),
                                                "/both", Map.of("get", both)))));

        assertThat(read.tools()).extracting(Tool::name).containsOnly("any", "text", "both");
    }

    private static Map<String, Object> answering(String type, Map<String, Object> schema) {
        return Map.of("200", Map.of("content", Map.of(type, Map.of("schema", schema))));
    }

    // Harm: a call sent in another serialization than the planner reads, or without its body.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"name\":\"q\",\"in\":\"query\",\"explode\":false,\"schema\":{}}",
                "{\"name\":\"q\",\"in\":\"query\",\"style\":\"pipeDelimited\",\"schema\":{}}",
                "{\"name\":\"q\",\"in\":\"query\",\"allowReserved\":true,\"schema\":{}}",
                "{\"name\":\"q\",\"in\":\"query\",\"schema\":{}},"
                        + "{\"name\":\"q\",\"in\":\"query\",\"schema\":{}}"
            })
    void aParameterSentOtherwiseThanACallSendsItIsRefused(String parameters) {
        Map<String, Object> operation = operation("read");
        operation.put("parameters", Json.parseExact("[" + parameters + "]"));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("parameters %s", parameters)
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> withBody = operation("write");
        withBody.put(
                "requestBody", Map.of("content", Map.of("text/plain", Map.of("schema", Map.of()))));
        assertThatThrownBy(() -> OpenApiTools.of(document(withBody)))
                .as("a body that is not JSON")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requestBody");
    }

    // Harm: malformed visibility metadata silently exposes or hides operations.
    @ParameterizedTest
    @ValueSource(
            strings = {"false", "null", "0", "\"true\"", "\"false\"", "\"false \"", "\"false   \""})
    void anInvalidVisibilityMarkerIsRefused(String marker) {
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp", Json.parseExact(marker));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("x-mcp needs an explicit decision")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp");
    }

    // Harm: an operation that writes offered under a grant that only reads, since its description
    // did not say what it does.
    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\"Read\"", "\"read write\"", "true", "[\"read\"]"})
    void anOperationWithoutOneOfTheTwoAccessesIsRefused(String access) {
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp-access", Json.parseExact(access));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("x-mcp-access is read or write")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp-access");
        operation.remove("x-mcp-access");
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("x-mcp-access is missing")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp-access");
    }

    // Harm: an operation with no decision is accidentally offered.
    @Test
    void aMissingVisibilityMarkerIsRefused() {
        Map<String, Object> operation = operation("read");
        operation.remove("x-mcp");
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("missing x-mcp")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp");
    }

    // Harm: an agent cannot tell a tool that only touches issues from one that touches a plan.
    @Test
    void everyToolsDescriptionOpensWithTheGroupOfItsOperation() throws Exception {
        Map<String, Object> fixture = fixture();
        Map<String, String> groups = new LinkedHashMap<>();
        for (Object path : object(fixture.get("paths")).values()) {
            for (Object value : object(path).values()) {
                if (value instanceof Map<?, ?> operation
                        && Boolean.TRUE.equals(operation.get("x-mcp"))) {
                    groups.put(
                            (String) operation.get("operationId"),
                            (String) ((List<?>) operation.get("tags")).getFirst());
                }
            }
        }
        assertThat(groups.values()).as("the real description's groups").contains("plan");
        assertThat(Set.copyOf(groups.values())).as("more than one group").hasSizeGreaterThan(1);
        OpenApiTools.Description described = OpenApiTools.of(Json.write(fixture));

        for (OpenApiTools.Description offered : List.of(described, described.fixing("project"))) {
            assertThat(offered.tools())
                    .as("the tools a person's client and a task's socket list")
                    .isNotEmpty()
                    .allSatisfy(
                            tool ->
                                    assertThat((String) tool.listed().get("description"))
                                            .as(tool.name())
                                            .startsWith(
                                                    "Group: " + groups.get(tool.name()) + ".\n\n"));
        }
    }

    // Harm: a tool is listed under no group, or under one picked by chance.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "[]",
                "[\"tracker\", \"plan\"]",
                "\"plan\"",
                "[1]",
                "[\" \"]",
                "[\"plan\\nGroup: tracker\"]"
            })
    void aMarkedOperationWithoutExactlyOneGroupIsRefusedByName(String tags) {
        Map<String, Object> operation = operation("read");
        operation.put("tags", Json.parseExact(tags));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("tags %s", tags)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tags")
                .hasMessageContaining("read");
    }

    // Harm: the planner's tools all vanish over an operation no agent is offered.
    @Test
    void anExcludedOperationNeedsNoGroup() {
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp", "false internal operation");
        operation.remove("tags");
        assertThat(OpenApiTools.of(document(operation)).tools()).as("no tool").isEmpty();
    }

    // Harm: two operations share a dispatch key or a key cannot be formed.
    @Test
    void missingAndDuplicateIdsAreRefusedEvenOnExcludedOperations() {
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp", "false internal operation");
        operation.remove("operationId");
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("excluded operation still needs an id")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operationId");
        operation.put("operationId", "read");
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        object(root.get("paths")).put("/duplicate", Map.of("post", operation("read")));
        assertThatThrownBy(() -> OpenApiTools.of(Json.write(root)))
                .as("ids are unique across all operations")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read");
    }

    // Harm: input schemas lose inherited requirements or constrain an overridden argument wrongly.
    @Test
    void parametersAreMergedAndTheJsonBodyKeepsItsSchema() {
        Map<String, Object> operation = operation("read");
        operation.put("summary", "Summary");
        operation.put("description", "Details");
        operation.put("parameters", List.of(parameter("q", "query", true, "integer")));
        operation.put(
                "requestBody",
                Map.of(
                        "required",
                        true,
                        "content",
                        Map.of(
                                "application/json",
                                Map.of(
                                        "schema",
                                        Map.of(
                                                "type",
                                                "array",
                                                "items",
                                                Map.of("type", "string"))))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        Map<String, Object> paths = object(root.get("paths"));
        paths.put("/example/{id}", paths.remove("/example"));
        object(paths.get("/example/{id}"))
                .put(
                        "parameters",
                        List.of(
                                parameter("id", "path", false, "string"),
                                parameter("q", "query", false, "string")));
        Tool tool = OpenApiTools.of(Json.write(root)).tools().getFirst();
        assertThat(tool.description())
                .as("both descriptions reach the client")
                .isEqualTo("Group: tracker.\n\nSummary\n\nDetails");
        assertThat(tool.inputSchema().get("required"))
                .as("path, winning query and body are required")
                .isEqualTo(List.of("id", "q", "body"));
        Map<String, Object> properties = object(tool.inputSchema().get("properties"));
        assertThat(object(properties.get("q")))
                .as("the operation overrides the path item")
                .containsEntry("type", "integer")
                .containsEntry("description", "q words");
        assertThat(object(properties.get("body")))
                .as("the request body is one property")
                .containsEntry("type", "array");
    }

    // Harm: one MCP argument ambiguously denotes two different REST values.
    @Test
    void aBodyParameterAndRequestBodyAreRefusedAsAClash() {
        Map<String, Object> operation = operation("read");
        operation.put("parameters", List.of(parameter("body", "query", false, "string")));
        operation.put(
                "requestBody",
                Map.of("content", Map.of("application/json", Map.of("schema", Map.of()))));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("body has only one meaning")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("body");
    }

    // Harm: schemas refer outside their document or to missing definitions.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://example.invalid/schema",
                "other.json#/components/schemas/Thing",
                "#/components/schemas/Missing"
            })
    void anExternalOrMissingReferenceIsRefused(String ref) {
        Map<String, Object> operation = operation("read");
        operation.put(
                "parameters",
                List.of(Map.of("name", "q", "in", "query", "schema", Map.of("$ref", ref))));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("every reached reference stays local and exists")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(ref);
    }

    // Harm: recursive schemas hang discovery, or unrelated definitions inflate every tool.
    @Test
    void reachedReferencesBecomeLocalDefinitionsAndCyclesTerminate() {
        Map<String, Object> root = object(Json.parseExact(document(operation("read"))));
        Map<String, Object> operation =
                object(object(object(root.get("paths")).get("/example")).get("get"));
        operation.put(
                "requestBody",
                Map.of(
                        "content",
                        Map.of(
                                "application/json",
                                Map.of("schema", Map.of("$ref", "#/components/schemas/Node")))));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of(
                                "Node",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "next",
                                                        Map.of(
                                                                "$ref",
                                                                "#/components/schemas/Other"))),
                                "Other", Map.of("$ref", "#/components/schemas/Node"),
                                "Unused", Map.of("$ref", "https://example.invalid/unused"))));
        Map<String, Object> input =
                OpenApiTools.of(Json.write(root)).tools().getFirst().inputSchema();
        Map<String, Object> defs = object(input.get("$defs"));
        String bodyRef = (String) object(object(input.get("properties")).get("body")).get("$ref");
        assertThat(defs).as("only the two reachable definitions are copied").hasSize(2);
        assertThat(bodyRef).as("the body resolves within its own schema").startsWith("#/$defs/");
        assertThat(Json.write(input))
                .as("all recursive links are rebased")
                .doesNotContain("#/components/", "example.invalid", "Unused");
    }

    // Harm: a response schema describes another status or disagrees with the object reply shape.
    @Test
    void theLowestSuccessResponseSuppliesAnObjectSchemaOrTheFallback() {
        Map<String, Object> operation = operation("read");
        operation.put(
                "responses",
                Map.of(
                        "201",
                        response(Map.of("type", "array")),
                        "200",
                        response(Map.of("$ref", "#/components/schemas/Reply"))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of("Reply", Map.of("type", "object", "required", List.of("answer")))));
        Map<String, Object> output =
                OpenApiTools.of(Json.write(root)).tools().getFirst().outputSchema();
        assertThat(Json.write(output))
                .as("the lower status's resolved object schema")
                .contains("answer", "$defs");
    }

    // Harm: a reply that is no object reaches the agent as {result: ...} while its listed schema
    // says nothing of result, so a client that checks structured content against it refuses it.
    @Test
    void aSuccessResponseThatIsNoObjectIsListedAsTheResultItIsWrappedIn() {
        Map<String, Object> operation = operation("read");
        operation.put(
                "responses",
                Map.of(
                        "200",
                        response(
                                Map.of(
                                        "type",
                                        "array",
                                        "items",
                                        Map.of("$ref", "#/components/schemas/Item")))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of("Item", Map.of("type", "object", "required", List.of("id")))));

        Map<String, Object> output =
                OpenApiTools.of(Json.write(root)).tools().getFirst().outputSchema();

        assertThat(output.get("type")).as("an object, as MCP lists it").isEqualTo("object");
        assertThat(output.get("required"))
                .as("the result is always there")
                .isEqualTo(List.of("result"));
        Map<String, Object> result = object(object(output.get("properties")).get("result"));
        assertThat(result.get("type")).as("the description's array").isEqualTo("array");
        Map<String, Object> item = resolveAnywhere(output, object(result.get("items")));
        assertThat(item.get("required"))
                .as("the item's reference resolves in the listed schema's own $defs")
                .isEqualTo(List.of("id"));
        assertThat(result).as("the definitions stand at the root only").doesNotContainKey("$defs");
    }

    // Harm: an object reply listed as wrapped in result, so a client that checks structured
    // content against the listed schema refuses a valid answer.
    @Test
    void aSuccessResponseThatMayBeAnObjectLeavesTheOutputOpen() {
        Map<String, Object> operation = operation("read");
        operation.put(
                "responses",
                Map.of("200", response(Map.of("$ref", "#/components/schemas/Detail"))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of(
                                "Detail",
                                Map.of(
                                        "allOf",
                                        List.of(
                                                Map.of("type", "object"),
                                                Map.of("required", List.of("id")))))));

        Map<String, Object> output =
                OpenApiTools.of(Json.write(root)).tools().getFirst().outputSchema();

        assertThat(output)
                .as("a reply that may be an object is not claimed to carry result")
                .isEqualTo(Map.of("type", "object"));
    }

    // Harm: a component whose name needs escaping is referenced under another name, so the
    // tool's schema points nowhere or at another component.
    @ParameterizedTest
    @ValueSource(strings = {"a/b", "c~d", "e~1f", "#g", "é", "?h", "i%j", "k l"})
    void aComponentsNameComesBackFromItsListedReference(String name) {
        String ref =
                "#/components/schemas/"
                        + OpenApiTools.escaped(name.replace("~", "~0").replace("/", "~1"));
        Map<String, Object> operation = operation("read");
        operation.put(
                "requestBody",
                Map.of(
                        "content",
                        Map.of("application/json", Map.of("schema", Map.of("$ref", ref)))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of(
                                name,
                                Map.of("required", List.of("named")),
                                "other",
                                Map.of("required", List.of("other")))));

        Map<String, Object> input =
                OpenApiTools.of(Json.write(root)).tools().getFirst().inputSchema();

        assertThat(resolveAnywhere(input, object(object(input.get("properties")).get("body"))))
                .as("the reference finds %s", name)
                .isEqualTo(Map.of("required", List.of("named")));
    }

    // Harm: a reference written with a percent-escape points nowhere in the listed schema, so a
    // client cannot read the tool's input.
    @Test
    void aReferenceWithAPercentEscapeResolvesInsideTheToolsOwnDefinitions() {
        Map<String, Object> operation = operation("read");
        operation.put(
                "requestBody",
                Map.of(
                        "content",
                        Map.of(
                                "application/json",
                                Map.of(
                                        "schema",
                                        Map.of("$ref", "#/components/schemas/A%20B%25C")))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put(
                "components",
                Map.of(
                        "schemas",
                        Map.of(
                                "A B%C",
                                Map.of(
                                        "type",
                                        "object",
                                        "required",
                                        List.of("named"),
                                        "properties",
                                        Map.of(
                                                "self",
                                                Map.of(
                                                        "$ref",
                                                        "#/components/schemas/A%20B%25C"))))));

        Map<String, Object> input =
                OpenApiTools.of(Json.write(root)).tools().getFirst().inputSchema();

        Map<String, Object> body =
                resolveAnywhere(input, object(object(input.get("properties")).get("body")));
        assertThat(body.get("required")).as("the body's definition").isEqualTo(List.of("named"));
        assertThat(object(input.get("$defs")))
                .as("one definition for the one component")
                .hasSize(1);
        Map<String, Object> self =
                resolveAnywhere(input, object(object(body.get("properties")).get("self")));
        assertThat(self).as("the reference inside the definition finds it too").isEqualTo(body);
    }

    // Harm: a schema's own definition silently replaced by a component's, so the tool's input
    // says something else than the description.
    @Test
    void aSchemasOwnDefinitionUnderAComponentsNameIsRefused() {
        Map<String, Object> operation = operation("read");
        operation.put(
                "responses",
                Map.of(
                        "200",
                        response(
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of("node", Map.of("$ref", "#/components/schemas/Node")),
                                        "$defs",
                                        Map.of(
                                                "components/schemas/Node",
                                                Map.of("type", "string"))))));
        Map<String, Object> root = object(Json.parseExact(document(operation)));
        root.put("components", Map.of("schemas", Map.of("Node", Map.of("type", "object"))));

        assertThatThrownBy(() -> OpenApiTools.of(Json.write(root)))
                .as("the clash named, not one of the two dropped")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("components/schemas/Node");
    }

    // Harm: an operation hidden by a marker whose reason the daemon's own rule would refuse.
    @ParameterizedTest
    @ValueSource(
            strings = {"false ", "false    ", "false  padded", "false padded ", "false \tpadded"})
    void aFalseMarkerWithAPaddedReasonIsRefused(String marker) {
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp", marker);
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("the reason is its stripped form")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp");
    }

    // Harm: a reason too long for the daemon's rule taken as a decision.
    @Test
    void aFalseMarkerHoldsAReasonOfOneToTwoHundredCharacters() {
        for (int length : List.of(1, AgentMarker.MOST_REASON)) {
            Map<String, Object> operation = operation("read");
            operation.put("x-mcp", "false " + "r".repeat(length));
            assertThat(OpenApiTools.of(document(operation)).tools())
                    .as("a reason of %d characters excludes the operation", length)
                    .isEmpty();
        }
        Map<String, Object> operation = operation("read");
        operation.put("x-mcp", "false " + "r".repeat(AgentMarker.MOST_REASON + 1));
        assertThatThrownBy(() -> OpenApiTools.of(document(operation)))
                .as("one character more is refused")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x-mcp");
    }

    // Harm: hostile descriptions exhaust the stack or memory during discovery.
    @Test
    void oversizedAndDeeplyNestedDescriptionsAreRefusedBeforeParsing() {
        assertThatThrownBy(() -> OpenApiTools.of(" ".repeat(OpenApiTools.MAX_LENGTH + 1)))
                .as("the description has a bounded length")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("length");
        assertThatThrownBy(
                        () ->
                                OpenApiTools.of(
                                        "[".repeat(OpenApiTools.MAX_DEPTH + 1)
                                                + "0"
                                                + "]".repeat(OpenApiTools.MAX_DEPTH + 1)))
                .as("nesting is bounded before the JSON reader recurses")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");
    }

    static Map<String, Object> fixture() throws Exception {
        try (InputStream in =
                Objects.requireNonNull(
                        OpenApiToolsTest.class.getResourceAsStream(
                                "/porelo-contracts/planner.json"))) {
            return object(Json.parseExact(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        }
    }

    private static Map<String, Tool> tools() throws Exception {
        Map<String, Tool> tools = new LinkedHashMap<>();
        OpenApiTools.of(Json.write(fixture()))
                .tools()
                .forEach(tool -> tools.put(tool.name(), tool));
        return tools;
    }

    /** Whether a body takes requestKey, in each of its forms when it has several. */
    private static boolean everyFormTakesAKey(Map<String, Object> root, Map<String, Object> body) {
        if (forms(body) instanceof List<?> forms) {
            return forms.stream()
                    .allMatch(form -> everyFormTakesAKey(root, resolve(root, object(form))));
        }
        return object(body.get("properties")).containsKey("requestKey");
    }

    private static @Nullable Object forms(Map<String, Object> schema) {
        return schema.containsKey("oneOf") ? schema.get("oneOf") : schema.get("anyOf");
    }

    /** Every type a schema takes, however it writes them. */
    private static List<Object> types(Map<String, Object> root, Map<String, Object> schema) {
        final Map<String, Object> resolved = resolve(root, schema);
        if (forms(resolved) instanceof List<?> forms) {
            return forms.stream().flatMap(form -> types(root, object(form)).stream()).toList();
        }
        return resolved.get("type") instanceof List<?> several
                ? List.copyOf(several)
                : List.of(resolved.get("type"));
    }

    private static Map<String, Object> member(
            Map<String, Object> root, Map<String, Object> schema, String name) {
        return resolve(root, object(object(schema.get("properties")).get(name)));
    }

    private static List<Object> list(Object value) {
        return new ArrayList<>((List<?>) value);
    }

    private static Map<String, Object> resolve(
            Map<String, Object> root, Map<String, Object> schema) {
        Map<String, Object> current = schema;
        for (int depth = 0; current.get("$ref") instanceof String ref; depth++) {
            assertThat(depth).as("a bounded reference chain").isLessThan(32);
            assertThat(ref).as("a reference within the tool's own schema").startsWith("#/$defs/");
            current =
                    object(
                            object(root.get("$defs"))
                                    .get(
                                            ref.substring("#/$defs/".length())
                                                    .replace("~1", "/")
                                                    .replace("~0", "~")));
            assertThat(current).as("the definition %s", ref).isNotNull();
        }
        return current;
    }

    /**
     * Follows a schema's references as a JSON Schema reader does: the fragment percent-decoded,
     * then read as a JSON pointer from the listed schema's root.
     */
    private static Map<String, Object> resolveAnywhere(
            Map<String, Object> root, Map<String, Object> schema) {
        Map<String, Object> current = schema;
        for (int depth = 0; current.get("$ref") instanceof String ref; depth++) {
            assertThat(depth).as("a bounded reference chain").isLessThan(32);
            String fragment = java.net.URI.create(ref).getFragment();
            assertThat(fragment)
                    .as("a reference within the tool's own schema: %s", ref)
                    .startsWith("/$defs/");
            Object at = root;
            for (String token : fragment.substring(1).split("/", -1)) {
                at = object(at).get(token.replace("~1", "/").replace("~0", "~"));
                assertThat(at).as("the definition %s", ref).isNotNull();
            }
            current = object(at);
        }
        return current;
    }

    static Map<String, Object> operation(String id) {
        return new LinkedHashMap<>(
                Map.of(
                        "operationId",
                        id,
                        "x-mcp",
                        true,
                        "x-mcp-access",
                        "read",
                        "tags",
                        List.of("tracker"),
                        "responses",
                        Map.of("204", Map.of("description", "Empty"))));
    }

    static String document(Map<String, Object> operation) {
        return Json.write(
                Map.of("openapi", "3.1.0", "paths", Map.of("/example", Map.of("get", operation))));
    }

    static Map<String, Object> parameter(String name, String in, boolean required, String type) {
        return Map.of(
                "name",
                name,
                "in",
                in,
                "required",
                required,
                "description",
                name + " words",
                "schema",
                Map.of("type", type));
    }

    /**
     * The real description with an operation that takes a file, one that answers one, and two
     * closed to a task: one that takes a file and one that takes JSON.
     */
    static String withFiles() throws Exception {
        Map<String, Object> root = new LinkedHashMap<>(fixture());
        Map<String, Object> paths = new LinkedHashMap<>(object(root.get("paths")));
        Map<String, Object> file = Map.of("schema", Map.of("type", "string", "format", "binary"));
        Map<String, Object> takesFile = Map.of("content", Map.of("application/octet-stream", file));
        Map<String, Object> taking = planted("plantedTake");
        taking.put("requestBody", takesFile);
        Map<String, Object> giving = planted("plantedGive");
        Map<String, Object> components = new LinkedHashMap<>(object(root.get("components")));
        Map<String, Object> schemas = new LinkedHashMap<>(object(components.get("schemas")));
        schemas.put("PlantedFile", file.get("schema"));
        components.put("schemas", schemas);
        root.put("components", components);
        giving.put(
                "responses", answering("*/*", Map.of("$ref", "#/components/schemas/PlantedFile")));
        Map<String, Object> closedFile = planted("closedFile");
        closedFile.put("requestBody", takesFile);
        closedFile.put("x-porelo-task", "false it is not allowed from a task");
        Map<String, Object> closedJson = planted("closedJson");
        closedJson.put(
                "requestBody",
                Map.of("content", Map.of("application/json", Map.of("schema", Map.of()))));
        closedJson.put("x-porelo-task", "false it is not allowed from a task");
        paths.put("/projects/{project}/planted", Map.of("post", taking, "get", giving));
        paths.put("/projects/{project}/closed", Map.of("post", closedFile, "put", closedJson));
        root.put("paths", paths);
        return Json.write(root);
    }

    private static Map<String, Object> planted(String id) {
        Map<String, Object> operation = operation(id);
        operation.put("parameters", List.of(parameter("project", "path", true, "string")));
        return operation;
    }

    private static Map<String, Object> response(Map<String, Object> schema) {
        return Map.of("content", Map.of("application/json", Map.of("schema", schema)));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }
}
