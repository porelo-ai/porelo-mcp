package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.base.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The daemon's tools, built from a small document of its form. */
class DaemonToolsTest {

    private static final String DOCUMENT =
            """
            {"openapi":"3.1.0","info":{"title":"Porelo","version":"1.0"},"paths":{
              "/openapi":{"get":{"operationId":"getDescription","x-mcp":"false its own",
                "responses":{"200":{"description":"it"}}}},
              "/TaskControl/Info":{"post":{"operationId":"Info","x-mcp":"false its own",
                "parameters":[],
                "responses":{"200":{"description":"it"}}}},
              "/TaskControl/Watch":{"post":{"operationId":"Watch","x-mcp":true,
                "description":"Watches a task.",
                "requestBody":{"required":true,"content":{"application/json":{"schema":
                  {"$ref":"#/components/schemas/WatchRequest"}}}},
                "responses":{"200":{"description":"it","content":{
                  "application/json":{"schema":{"$ref":"#/components/schemas/WatchAnswer"}},
                  "text/event-stream":{"schema":{"type":"string"}}}}}}},
              "/TaskControl/Stop":{"post":{"operationId":"Stop"%s,
                "responses":{"200":{"description":"it","content":{
                  "application/json":{"schema":{"type":"object"}}}}}}}},
            "components":{"schemas":{
              "WatchRequest":{"type":"object","description":"The request.","required":["mode"],
                "properties":{"mode":{"$ref":"#/components/schemas/Mode"},
                  "given":{"type":"string","x-porelo-task":"false the person's"}}},
              "WatchAnswer":{"type":"object","properties":{
                  "mode":{"$ref":"#/components/schemas/ModeWord"}}},
              "ModeWord":{"type":"string","x-porelo-words":["SHORT","LONG"]},
              "Mode":{"type":"string","enum":["SHORT","LONG"]},
              "NoSuchTask":{"type":"object","description":"No task has this name.",
                "properties":{"error":{"type":"string","enum":["NoSuchTask"]},
                  "parameters":{"type":"object"}}}}}}
            """;

    private final ByteArrayOutputStream said = new ByteArrayOutputStream();

    private OpenApiTools.DaemonDescription read(String document) {
        return OpenApiTools.ofDaemon(
                document, Lines.printed(new PrintStream(said, true, StandardCharsets.UTF_8)));
    }

    private static String document(String stopsMarker) {
        return DOCUMENT.formatted(stopsMarker);
    }

    // Harm: the agent has to wrap its arguments in a body the daemon's contract does not name, or
    // sees the contract's inner marks.
    @Test
    void theMembersOfTheBodyAreTheToolsArguments() {
        Tool watch = read(document(",\"x-mcp\":true")).tools().getFirst();

        assertThat(watch.name()).as("the bare name of the call").isEqualTo("Watch");
        assertThat(watch.description()).as("its own words alone").isEqualTo("Watches a task.");
        assertThat(watch.inputSchema())
                .as("the request's members at the root")
                .containsEntry("type", "object")
                .containsEntry("required", List.of("mode"));
        assertThat(Json.write(watch.inputSchema()))
                .as("both arguments, without the contract's own mark")
                .contains("\"given\":{\"type\":\"string\"}")
                .doesNotContain("x-porelo-task");
    }

    // Harm: a reply carrying a value the contract added later is refused by the agent's client.
    @Test
    void anEnumerationIsClosedInTheArgumentsAndItsWordsAreExamplesInTheAnswer() {
        Tool watch = read(document(",\"x-mcp\":true")).tools().getFirst();

        assertThat(Json.write(watch.inputSchema().get("$defs")))
                .as("what the agent may send")
                .isEqualTo("{\"Mode\":{\"type\":\"string\",\"enum\":[\"SHORT\",\"LONG\"]}}");
        assertThat(watch.outputSchema())
                .as("the answer's members at the root")
                .containsKey("properties")
                .doesNotContainKey("$ref");
        assertThat(Json.write(watch.outputSchema().get("$defs")))
                .as("what the daemon may answer")
                .isEqualTo(
                        "{\"ModeWord\":{\"type\":\"string\",\"examples\":[\"SHORT\",\"LONG\"]}}");
    }

    // Harm: a stream asked of a call that has none, or a running answer never asked for.
    @Test
    void aRouteSaysWhetherItsCallCanAnswerMoreThanOnce() {
        assertThat(read(document(",\"x-mcp\":true")).routes())
                .as("every call, porelo-mcp's own among them, and not the description")
                .containsOnly(
                        Map.entry("Info", new OpenApiTools.Route("/TaskControl/Info", false)),
                        Map.entry("Watch", new OpenApiTools.Route("/TaskControl/Watch", true)),
                        Map.entry("Stop", new OpenApiTools.Route("/TaskControl/Stop", false)));
    }

    // Harm: a call porelo never judged fit for agents offered to one, or all tools lost for it.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                ",\"x-mcp\":false",
                ",\"x-mcp\":\"true\"",
                ",\"x-mcp\":\"false \"",
                ",\"x-mcp\":\"false  padded\""
            })
    void anOperationWithoutAValidMarkerIsNamedAndTheOthersStayTools(String marker) {
        assertThat(read(document(marker)).tools())
                .as("the marked one alone")
                .extracting(Tool::name)
                .containsExactly("Watch");
        assertThat(said.toString(StandardCharsets.UTF_8))
                .as("the other one named")
                .startsWith("porelo-mcp: Stop is no tool: ");
    }

    // Harm: an agent that can have any request signed as its task, or that gets porelo-mcp's own
    // calls, by one wrong marker.
    @ParameterizedTest
    @ValueSource(strings = {"SignFor", "ToolsGranted", "Info", "getDescription"})
    void poreloMcpsOwnCallsAreNeverToolsWhateverTheirMarkerSays(String own) {
        String document = document(",\"x-mcp\":true").replace("\"false its own\"", "true");
        if (StandInDaemon.OF_THE_PLANNER.contains(own)) {
            document =
                    document.replace("\"operationId\":\"Stop\"", "\"operationId\":\"" + own + "\"");
        }

        assertThat(read(document).tools())
                .as("the tools")
                .extracting(Tool::name)
                .contains("Watch")
                .doesNotContain(own);
        assertThat(said.toString(StandardCharsets.UTF_8))
                .as("the contradiction named")
                .contains("porelo-mcp: " + own + " is no tool: it is marked for agents");
    }

    // Harm: another program's operations offered as the daemon's, called with the person's rights.
    @Test
    void aDocumentWithoutInfoIsNotTheDaemons() {
        assertThatThrownBy(() -> read(document(",\"x-mcp\":true").replace("\"Info\"", "\"Other\"")))
                .as("a document of something else")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Info");
    }

    // Harm: every tool missing, since the daemon's document names an empty list of parameters.
    @Test
    void anEmptyListOfParametersIsNoneAndAnyParameterIsRefused() {
        assertThat(read(document(",\"x-mcp\":true,\"parameters\":[]")).tools())
                .as("an empty list")
                .extracting(Tool::name)
                .contains("Stop");
        assertThatThrownBy(
                        () ->
                                read(
                                        document(
                                                ",\"x-mcp\":true,\"parameters\":[{\"name\":\"q\",\"in\":\"query\",\"schema\":{\"type\":\"string\"}}]")))
                .as("a parameter no call of porelo-mcp would send")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Stop is no POST with a body alone");
    }

    // Harm: a path no request line can carry taken from the document, so each call of it ends
    // without any answer to the agent.
    @ParameterizedTest
    @ValueSource(strings = {"/Task/St\u00f6p", "/Task/St op", "/Task/St\\u0000op"})
    void aPathNoRequestCanCarryIsRefusedWithTheDocument(String path) {
        final String moved = document(",\"x-mcp\":true").replace("/TaskControl/Stop", path);

        assertThatThrownBy(() -> read(moved))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute request path");
    }

    // Harm: the agent reads a refusal's bare name and never the daemon's words for it.
    @Test
    void anErrorsWordsAreFoundByItsName() {
        assertThat(read(document(",\"x-mcp\":true")).errors())
                .as("the one error, and no other schema")
                .containsOnly(Map.entry("NoSuchTask", "No task has this name."));
    }
}
