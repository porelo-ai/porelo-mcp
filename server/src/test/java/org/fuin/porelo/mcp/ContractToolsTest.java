package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every method of the daemon's contract reaches an agent as a tool, generated, never listed by
 * hand.
 */
class ContractToolsTest {

    @TempDir Path directory;

    // Harm: a method of the contract the agent cannot reach, or reaches under a wrong name.
    @Test
    void everyCallTheDaemonsDocumentMarksForAgentsIsATool() throws Exception {
        String document = StandInDaemon.document();
        List<String> meant = StandInDaemon.meantIn(document);
        assertThat(meant)
                .as("the reference is the document's own marks, not an empty or made-up set")
                .contains("List", "Start", "HandIns")
                .hasSizeGreaterThan(20)
                .doesNotHaveDuplicates();

        List<Tool> tools = StandInDaemon.read(document).tools();

        assertThat(tools)
                .as("one tool per marked call, in the document's order")
                .extracting(Tool::name)
                .containsExactlyElementsOf(meant);
    }

    // Harm: a task's agent offered a member of Start only a person may set, or a person denied it.
    @Test
    void theSevenMembersOfStartThatAreThePersonsAreMissingOnATasksSocketAlone() throws Exception {
        assertThat(members(StandInDaemon.document()))
                .as("the person's own socket")
                .contains(PERSONS)
                .contains("project");
        assertThat(members(StandInDaemon.signing()))
                .as("a task's socket")
                .doesNotContain(PERSONS)
                .contains("project");
    }

    private static final String[] PERSONS = {
        "waitForSignIn",
        "stopOnExit",
        "endWithAgent",
        "allRepositories",
        "readOnly",
        "given",
        "conversation"
    };

    private static List<String> members(String document) {
        final Tool start =
                StandInDaemon.read(document).tools().stream()
                        .filter(tool -> tool.name().equals("Start"))
                        .findFirst()
                        .orElseThrow();
        return ((Map<?, ?>) start.inputSchema().get("properties"))
                .keySet().stream().map(String::valueOf).toList();
    }

    // Harm: a method added to the contract that never reaches the agent until someone edits this
    // code.
    @Test
    void aCallAddedToTheDaemonsDocumentIsOfferedWithNoChangeHere() throws Exception {
        String added =
                StandInDaemon.document()
                        .replaceFirst(
                                "\"paths\":\\{",
                                """
                                "paths":{"/Later/HelloFromTheFuture":{"post":{
                                "operationId":"HelloFromTheFuture","x-mcp":true,
                                "description":"Says hello.",
                                "requestBody":{"required":true,"content":{"application/json":
                                {"schema":{"type":"object","required":["name"],
                                "properties":{"name":{"type":"string"}}}}}},
                                "responses":{"200":{"description":"OK","content":
                                {"application/json":{"schema":{"type":"object"}}}}}}},""");
        try (var daemon =
                new StandInDaemon(
                        directory,
                        added,
                        Map.of(
                                "HelloFromTheFuture",
                                (parameters, replies) ->
                                        replies.last(
                                                Map.of("greeting", parameters.get("name")))))) {
            SocketDaemon socket = new SocketDaemon(daemon.socket(), LimitFactors.DEFAULT);
            McpSession session =
                    new McpSession(socket.describe(Lines.printed(System.err)).tools(), socket, "0");

            Map<?, ?> listed =
                    (Map<?, ?>) result(session.handle(request(1, "tools/list", Map.of())));
            Map<?, ?> called =
                    (Map<?, ?>)
                            result(
                                    session.handle(
                                            request(
                                                    2,
                                                    "tools/call",
                                                    Map.of(
                                                            "name",
                                                            "HelloFromTheFuture",
                                                            "arguments",
                                                            Map.of("name", "you")))));

            assertThat((List<?>) listed.get("tools"))
                    .as("the new call is a tool, with its words and its parameter")
                    .anySatisfy(
                            tool -> {
                                Map<?, ?> each = (Map<?, ?>) tool;
                                assertThat(each.get("name"))
                                        .as("its name")
                                        .isEqualTo("HelloFromTheFuture");
                                assertThat(each.get("description"))
                                        .as("its words")
                                        .isEqualTo("Says hello.");
                                assertThat(Json.write(each.get("inputSchema")))
                                        .as("its parameter")
                                        .contains("\"name\":{\"type\":\"string\"}");
                            });
            assertThat(called.get("structuredContent"))
                    .as("called at the path the document gives")
                    .isEqualTo(Map.of("greeting", "you"));
        }
    }

    static String request(Object id, String method, Map<String, Object> params) {
        return Json.write(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
    }

    static Object result(String answer) {
        @SuppressWarnings("unchecked")
        Map<String, Object> response = (Map<String, Object>) Json.parseDecimals(answer);
        assertThat(response)
                .as("an answer with a result, not an error: %s", answer)
                .containsKey("result");
        return response.get("result");
    }
}
