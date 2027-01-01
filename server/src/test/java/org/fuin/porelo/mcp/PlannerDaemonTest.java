package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.fuin.porelo.mcp.OpenApiToolsTest.object;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.contracts.base.Json;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PlannerDaemonTest {

    // Harm: a call addresses another resource or changes query values.
    @Test
    void aRealPathAndQueryOperationReachesItsDeclaredTarget() throws Exception {
        FakePlanner planner = new FakePlanner();
        PlannerDaemon daemon =
                new PlannerDaemon(
                        planner,
                        OpenApiTools.of(Json.write(OpenApiToolsTest.fixture())),
                        TransfersTest.noFolder());
        daemon.call("searchItems", Map.of("project", "sample", "words", List.of("one two", "a&b")));
        assertThat(planner.requests)
                .as("the real search operation's REST request")
                .containsExactly(
                        new Planner.Request(
                                "GET",
                                "/projects/sample/search?words=one%20two&words=a%26b",
                                null));
    }

    // Harm: a page cursor or a repeated filter is lost or altered, so the agent reads another page.
    @Test
    void aPagedFilteredReadSendsItsCursorAndEachFilterValue() throws Exception {
        FakePlanner planner = new FakePlanner();
        PlannerDaemon daemon =
                new PlannerDaemon(
                        planner,
                        OpenApiTools.of(Json.write(OpenApiToolsTest.fixture())),
                        TransfersTest.noFolder());
        daemon.call(
                "getOutline",
                Map.of(
                        "project",
                        "sample",
                        "limit",
                        20,
                        "after",
                        "eyJyIjoiYWIifQ-_",
                        "state",
                        List.of("Review", "In Progress"),
                        "repository",
                        List.of("porelo-mcp")));
        assertThat(planner.requests)
                .as("the real outline read's REST request")
                .containsExactly(
                        new Planner.Request(
                                "GET",
                                "/projects/sample/outline?limit=20&after=eyJyIjoiYWIifQ-_"
                                        + "&state=Review&state=In%20Progress"
                                        + "&repository=porelo-mcp",
                                null));
    }

    // Harm: a path value injects a segment, query or fragment into the signed target.
    @Test
    void aPathArgumentIsEncodedAsOneUtf8Segment() {
        FakePlanner planner = new FakePlanner();
        daemon(planner)
                .call(
                        "read",
                        Map.of(
                                "id",
                                "a/b c%é~_.-",
                                "q",
                                List.of(true, new BigDecimal("1.25"), "x/y")));
        assertThat(planner.requests)
                .as("RFC 3986 encoding and repeated query arguments")
                .containsExactly(
                        new Planner.Request(
                                "POST",
                                "/things/a%2Fb%20c%25%C3%A9~_.-?q=true&q=1.25&q=x%2Fy",
                                null));
    }

    // Harm: argument iteration order changes the signed query or corrupts its keys.
    @Test
    void queryArgumentsFollowTheirDeclaredOrderAndEncodeTheirNames() {
        FakePlanner planner = new FakePlanner();
        Map<String, Object> operation = OpenApiToolsTest.operation("read");
        operation.put(
                "parameters",
                List.of(
                        OpenApiToolsTest.parameter("a b", "query", false, "string"),
                        OpenApiToolsTest.parameter("second", "query", false, "integer")));
        PlannerDaemon daemon =
                new PlannerDaemon(
                        planner,
                        OpenApiTools.of(OpenApiToolsTest.document(operation)),
                        TransfersTest.noFolder());
        daemon.call("read", Map.of("second", 7, "a b", "&=+?#"));
        assertThat(planner.requests)
                .as("declared order and escaped delimiters")
                .containsExactly(
                        new Planner.Request(
                                "GET", "/example?a%20b=%26%3D%2B%3F%23&second=7", null));
    }

    // Harm: body values are filtered, rounded or confused with an absent body.
    @Test
    void theJsonBodyIsForwardedWithoutChangingItsValues() {
        FakePlanner planner = new FakePlanner();
        Object body =
                Json.parseDecimals(
                        "{\"nested\":[null,true,12345678901234567890.123456789],\"words\":\"a/b\"}");
        daemon(planner).call("read", Map.of("id", "one", "body", body));
        assertThat(planner.requests)
                .as("the planner receives exactly Json.write of the body")
                .containsExactly(new Planner.Request("POST", "/things/one", Json.write(body)));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", "one");
        args.put("body", null);
        daemon(planner).call("read", args);
        assertThat(planner.requests.getLast().body())
                .as("explicit JSON null is a body")
                .isEqualTo("null");
    }

    // Harm: successful JSON answers lose precision, nulls or their MCP object shape.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"answer\":12345678901234567890.123456789,\"empty\":null}",
                "[1,\"two\",null]",
                "null",
                "true",
                "\"words\"",
                "12345678901234567890.123456789"
            })
    void aSuccessfulJsonAnswerKeepsEveryValue(String body) {
        FakePlanner planner = new FakePlanner();
        planner.answer = new Planner.Answer(201, "application/json", body, null);
        Object parsed = Json.parseDecimals(body);
        Map<String, Object> expected = new LinkedHashMap<>();
        if (parsed instanceof Map<?, ?>) {
            expected.putAll(object(parsed));
        } else {
            expected.put("result", parsed);
        }
        assertThat(daemon(planner).call("read", Map.of("id", "one")))
                .as("objects pass through and other values are wrapped")
                .isEqualTo(expected);
    }

    // Harm: an empty or text success crashes the MCP reply writer.
    @Test
    void emptyAndNonJsonSuccessesHaveAnObjectReply() {
        FakePlanner planner = new FakePlanner();
        planner.answer = new Planner.Answer(204, "", "", null);
        assertThat(daemon(planner).call("read", Map.of("id", "one")))
                .as("an absent body is an empty object")
                .isEmpty();
        planner.answer = new Planner.Answer(200, "text/plain", "not JSON\n", null);
        assertThat(daemon(planner).call("read", Map.of("id", "one")))
                .as("text is retained verbatim")
                .containsExactlyEntriesOf(Map.of("result", "not JSON\n"));
    }

    // Harm: a planner refusal loses its name, status or diagnostic fields.
    @Test
    void aConflictKeepsTheProblemTitleStatusAndBody() {
        FakePlanner planner = new FakePlanner();
        String problem =
                "{\"title\":\"Revision changed\",\"detail\":\"Keep these words.\",\"extra\":[null,1.234567890123456789]}";
        planner.answer = new Planner.Answer(409, "application/problem+json", problem, null);
        assertThatThrownBy(() -> daemon(planner).call("read", Map.of("id", "one")))
                .as("the problem becomes a named tool error")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("the planner's title")
                                    .isEqualTo("Revision changed");
                            assertThat(error.parameters())
                                    .as("status and problem without filtering")
                                    .isEqualTo(
                                            Map.of(
                                                    "status",
                                                    409,
                                                    "body",
                                                    Json.parseDecimals(problem)));
                        });
    }

    // Harm: an agent told the board is loading asks again at once, again and again, or gives up,
    // since the seconds the planner asked it to wait never reach it.
    @Test
    void aRefusalsRetryAfterStandsBesideItsStatusAndBody() {
        FakePlanner planner = new FakePlanner();
        String problem = "{\"title\":\"BoardLoading\",\"parameters\":{\"read\":3}}";
        planner.answer = new Planner.Answer(503, "application/problem+json", problem, 2);
        assertThatThrownBy(() -> daemon(planner).call("read", Map.of("id", "one")))
                .as("the wait the planner asked for reaches the agent")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error ->
                                assertThat(error.parameters())
                                        .as("status, body and the seconds to wait")
                                        .isEqualTo(
                                                Map.of(
                                                        "status",
                                                        503,
                                                        "body",
                                                        Json.parseDecimals(problem),
                                                        "retryAfter",
                                                        2)));
    }

    // Harm: non-problem errors are swallowed or given invented diagnostics.
    @ParameterizedTest
    @ValueSource(
            strings = {"upstream failed\n", "[]", "{\"title\":7}", "{\"title\":\" \"}", "null"})
    void anErrorWithoutAStringTitleUsesItsHttpStatus(String body) {
        FakePlanner planner = new FakePlanner();
        planner.answer = new Planner.Answer(500, "text/plain", body, null);
        assertThatThrownBy(() -> daemon(planner).call("read", Map.of("id", "one")))
                .as("fallback errors still carry the complete body")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("status fallback")
                                    .isEqualTo("HttpStatus500");
                            assertThat(error.parameters())
                                    .as("the error's status")
                                    .containsEntry("status", 500);
                            Object expected =
                                    body.equals("upstream failed\n")
                                            ? body
                                            : Json.parseDecimals(body);
                            assertThat(object(error.parameters()).get("body"))
                                    .as("JSON or text remains intact")
                                    .isEqualTo(expected);
                        });
    }

    // Harm: a lost planner is misreported as the planner refusing a valid call.
    @Test
    void unavailabilityHasNoErrorNameAndKeepsItsReasonAndCause() {
        FakePlanner planner = new FakePlanner();
        Planner.Unavailable failure =
                new Planner.Unavailable(
                        Planner.Reason.NOT_RUNNING, "no planner runs: absent", null);
        planner.failure = failure;
        assertThatThrownBy(() -> daemon(planner).call("read", Map.of("id", "one")))
                .as("transport failures become internal MCP errors")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal()).as("no tool refusal name").isNull();
                            assertThat(error)
                                    .as("reason, words and original cause")
                                    .hasMessage("NOT_RUNNING: no planner runs: absent")
                                    .hasCause(failure);
                        });
    }

    // Harm: an invalid argument still sends a request that can change planner state.
    @Test
    void missingUnknownAndUnserializableArgumentsAreRefusedBeforeSending() {
        FakePlanner planner = new FakePlanner();
        PlannerDaemon daemon = daemon(planner);
        invalid(daemon, Map.of(), "id");
        invalid(daemon, Map.of("id", "one", "unknown", true), "unknown");
        invalid(daemon, Map.of("id", List.of("one")), "id");
        invalid(daemon, Map.of("id", Map.of("key", "one")), "id");
        invalid(daemon, Map.of("id", "one", "q", Map.of("key", "one")), "q");
        invalid(daemon, Map.of("id", "one", "q", List.of(List.of("one"))), "q");
        // Harm: a path argument that moves the call to another of the planner's paths.
        invalid(daemon, Map.of("id", ".."), "id");
        invalid(daemon, Map.of("id", "."), "id");
        invalid(daemon, Map.of("id", ""), "id");
        assertThat(planner.requests).as("no refused arguments reach the planner").isEmpty();
    }

    // Harm: a call missing an argument the planner requires is sent anyway, so the agent learns of
    // its own mistake only from a refusal the planner words for the window, or the planner acts on
    // a call that is not the one described.
    @Test
    void aMissingRequiredQueryArgumentOrBodyIsRefusedBeforeSending() throws Exception {
        FakePlanner planner = new FakePlanner();
        PlannerDaemon daemon = real(planner);
        assertThatThrownBy(() -> daemon.call("listIssues", Map.of("project", "sample")))
                .as("listIssues without its required story filter")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("a local argument refusal")
                                    .isEqualTo("InvalidArgument");
                            assertThat(error.parameters())
                                    .as("the missing argument named")
                                    .containsEntry("argument", "story")
                                    .containsKey("why");
                        });
        assertThatThrownBy(
                        () ->
                                daemon.call(
                                        "setStoryText",
                                        Map.of("project", "sample", "story", "porelo-project#386")))
                .as("setStoryText without its required body")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("a local argument refusal")
                                    .isEqualTo("InvalidArgument");
                            assertThat(error.parameters())
                                    .as("the missing body named")
                                    .containsEntry("argument", "body")
                                    .containsKey("why");
                        });
        Map<String, Object> nullStory = new LinkedHashMap<>();
        nullStory.put("project", "sample");
        nullStory.put("story", null);
        assertThatThrownBy(() -> daemon.call("listIssues", nullStory))
                .as("a required query argument given as null")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error ->
                                assertThat(error.parameters())
                                        .as("the null argument named")
                                        .containsEntry("argument", "story"));
        assertThat(planner.requests).as("nothing reaches the planner").isEmpty();
    }

    // Harm: refusing a missing argument also refuses one the planner leaves optional.
    @Test
    void anOptionalQueryArgumentLeftOutIsStillSent() throws Exception {
        FakePlanner planner = new FakePlanner();
        real(planner).call("getOutline", Map.of("project", "sample"));
        assertThat(planner.requests)
                .as("the outline read without any filter")
                .containsExactly(new Planner.Request("GET", "/projects/sample/outline", null));
    }

    // Harm: callers bypass x-mcp by directly dispatching an excluded operation.
    @Test
    void anExcludedOperationCannotBeDispatched() throws Exception {
        FakePlanner planner = new FakePlanner();
        PlannerDaemon daemon =
                new PlannerDaemon(
                        planner,
                        OpenApiTools.of(Json.write(OpenApiToolsTest.fixture())),
                        TransfersTest.noFolder());
        assertThatThrownBy(() -> daemon.call("getRun", Map.of()))
                .as("only offered operations can be called")
                .isInstanceOf(CallFailed.class);
        assertThat(planner.requests).as("no request for an excluded operation").isEmpty();
    }

    // Harm: a section's rewrite or removal reaches the planner altered, or a null that removes a
    // section or a part is dropped and the section stays.
    @Test
    void aStorysSectionsAreRewrittenAndRemovedAsSent() throws Exception {
        FakePlanner planner = new FakePlanner();
        String answer = answer("set-story-text.json");
        planner.answer = new Planner.Answer(200, "application/json", answer, null);
        Object body = Json.parseDecimals(answer("set-story-text.request.json"));
        String story = seenOne(body);
        Map<String, Object> reply =
                real(planner)
                        .call(
                                "setStoryText",
                                Map.of("project", "sample", "story", story, "body", body));
        assertThat(planner.requests)
                .as("the real story text write's REST request, the body as sent")
                .containsExactly(
                        new Planner.Request(
                                "PUT",
                                "/projects/sample/stories/" + story + "/text",
                                Json.write(body)));
        assertThat(reply).as("the saved answer as it came").isEqualTo(Json.parseDecimals(answer));
    }

    // Harm: the planner's refusal of a section it keeps for itself reaches the agent renamed or
    // without the part it names.
    @Test
    void aRefusedSectionReachesTheAgentAsThePlannerNamedIt() throws Exception {
        FakePlanner planner = new FakePlanner();
        String problem = answer("set-story-text-refused.json");
        planner.answer = new Planner.Answer(422, "application/problem+json", problem, null);
        Object body = Json.parseDecimals(answer("set-story-text-refused.request.json"));
        String story = seenOne(body);
        Map<String, Object> args = Map.of("project", "sample", "story", story, "body", body);
        assertThatThrownBy(() -> real(planner).call("setStoryText", args))
                .as("the planner's refusal, unchanged")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("the refusal's name")
                                    .isEqualTo("EditNotAllowed");
                            assertThat(error.parameters())
                                    .as("its status and every parameter")
                                    .isEqualTo(
                                            Map.of(
                                                    "status",
                                                    422,
                                                    "body",
                                                    Json.parseDecimals(problem)));
                        });
        assertThat(planner.requests)
                .as("the refused write reached the planner as sent")
                .containsExactly(
                        new Planner.Request(
                                "PUT",
                                "/projects/sample/stories/" + story + "/text",
                                Json.write(body)));
    }

    /** The one item a write's seen versions name, its target. */
    private static String seenOne(Object body) {
        return object(object(body).get("seen")).keySet().iterator().next();
    }

    // Harm: a move batch with a story beside an issue reaches the planner altered, or its queued
    // answer, a story's QUEUED or REFUSED and the save's id among them, reaches the agent changed.
    @ParameterizedTest
    @ValueSource(strings = {"move-story-beside-issue", "move-story-through-refused"})
    void aStorysMoveAndItsPerItemAnswerPassThroughUnchanged(String exchange) throws Exception {
        FakePlanner planner = new FakePlanner();
        String answer = answer(exchange + ".json");
        planner.answer = new Planner.Answer(202, "application/json", answer, null);
        Object body = Json.parseDecimals(answer(exchange + ".request.json"));
        Map<String, Object> reply =
                real(planner).call("moveIssues", Map.of("project", "sample", "body", body));
        assertThat(planner.requests)
                .as("the real state move's REST request, the body as sent")
                .containsExactly(
                        new Planner.Request("POST", "/projects/sample/states", Json.write(body)));
        assertThat(reply)
                .as("the per-item answer as the planner gave it")
                .isEqualTo(Json.parseDecimals(answer));
    }

    // Harm: an agent told its queued moves were saved when they were held, or not told why.
    @ParameterizedTest
    @ValueSource(strings = {"get-save-saved", "get-save-held"})
    void aSavesStateIsReadWithoutABodyAndComesBackUnchanged(String exchange) throws Exception {
        FakePlanner planner = new FakePlanner();
        String answer = answer(exchange + ".json");
        planner.answer = new Planner.Answer(200, "application/json", answer, null);
        String save = (String) object(Json.parseDecimals(answer)).get("id");
        Map<String, Object> reply =
                real(planner).call("getSave", Map.of("project", "sample", "save", save));
        assertThat(planner.requests)
                .as("the real save read's REST request")
                .containsExactly(
                        new Planner.Request("GET", "/projects/sample/saves/" + save, null));
        assertThat(reply)
                .as("the save's state as the planner answered it")
                .isEqualTo(Json.parseDecimals(answer));
    }

    // Harm: an agent asking for a save no longer kept is told something else, and waits for it.
    @Test
    void aSaveNoLongerKeptReachesTheAgentAsNoSuchSave() throws Exception {
        FakePlanner planner = new FakePlanner();
        String problem = answer("no-such-save.json");
        planner.answer = new Planner.Answer(404, "application/problem+json", problem, null);
        assertThatThrownBy(
                        () ->
                                real(planner)
                                        .call(
                                                "getSave",
                                                Map.of(
                                                        "project",
                                                        "sample",
                                                        "save",
                                                        "00000000-0000-4000-8000-0000000000ff")))
                .as("the planner's refusal, unchanged")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("the refusal's name")
                                    .isEqualTo("NoSuchSave");
                            assertThat(error.parameters())
                                    .as("its status and every parameter")
                                    .isEqualTo(
                                            Map.of(
                                                    "status",
                                                    404,
                                                    "body",
                                                    Json.parseDecimals(problem)));
                        });
    }

    // Harm: reading one item anew sends a body, addresses another item, or loses its answer.
    @Test
    void oneItemIsReadAnewWithoutABodyAndItsAnswerComesBack() throws Exception {
        FakePlanner planner = new FakePlanner();
        // refreshItem answers as getStory does; no planner store at hand reads one item anew.
        String answer = answer("get-story.json");
        planner.answer = new Planner.Answer(200, "application/json", answer, null);
        Map<String, Object> reply =
                real(planner)
                        .call(
                                "refreshItem",
                                Map.of("project", "sample", "item", "porelo-project#386"));
        assertThat(planner.requests)
                .as("the real one-item read's REST request")
                .containsExactly(
                        new Planner.Request(
                                "POST",
                                "/projects/sample/items/porelo-project%23386/refresh",
                                null));
        assertThat(reply)
                .as("the item as the planner answered it")
                .isEqualTo(Json.parseDecimals(answer));
    }

    // Harm: an agent told a store reads no single item anew is told something else, and retries
    // or gives up on the project.
    @Test
    void aStoreThatReadsNoItemAnewReachesTheAgentAsNotOffered() throws Exception {
        FakePlanner planner = new FakePlanner();
        String problem = answer("refresh-not-offered.json");
        planner.answer = new Planner.Answer(501, "application/problem+json", problem, null);
        assertThatThrownBy(
                        () ->
                                real(planner)
                                        .call(
                                                "refreshItem",
                                                Map.of(
                                                        "project",
                                                        "sample",
                                                        "item",
                                                        "porelo-project#386")))
                .as("the planner's refusal, unchanged")
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("the refusal's name")
                                    .isEqualTo("NotOffered");
                            assertThat(error.parameters())
                                    .as("its status and every parameter")
                                    .isEqualTo(
                                            Map.of(
                                                    "status",
                                                    501,
                                                    "body",
                                                    Json.parseDecimals(problem)));
                        });
    }

    /** What the planner was sent or answered, as a test resource. */
    static String answer(String name) throws Exception {
        try (InputStream in =
                Objects.requireNonNull(
                        PlannerDaemonTest.class.getResourceAsStream("/planner-answers/" + name),
                        name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static PlannerDaemon real(FakePlanner planner) throws Exception {
        return new PlannerDaemon(
                planner,
                OpenApiTools.of(Json.write(OpenApiToolsTest.fixture())),
                TransfersTest.noFolder());
    }

    private static void invalid(PlannerDaemon daemon, Map<String, Object> args, String argument) {
        assertThatThrownBy(() -> daemon.call("read", args))
                .as("argument %s cannot be sent", argument)
                .isInstanceOfSatisfying(
                        CallFailed.class,
                        error -> {
                            assertThat(error.refusal())
                                    .as("a local argument refusal")
                                    .isEqualTo("InvalidArgument");
                            assertThat(error.parameters())
                                    .as("the offending argument")
                                    .containsEntry("argument", argument)
                                    .containsKey("why");
                        });
    }

    private static PlannerDaemon daemon(FakePlanner planner) {
        Map<String, Object> operation = OpenApiToolsTest.operation("read");
        operation.put(
                "parameters",
                List.of(
                        OpenApiToolsTest.parameter("id", "path", true, "string"),
                        OpenApiToolsTest.parameter("q", "query", false, "array")));
        operation.put(
                "requestBody",
                Map.of("content", Map.of("application/json", Map.of("schema", Map.of()))));
        String json =
                Json.write(
                        Map.of(
                                "openapi",
                                "3.1.0",
                                "paths",
                                Map.of("/things/{id}", Map.of("post", operation))));
        return new PlannerDaemon(planner, OpenApiTools.of(json), TransfersTest.noFolder());
    }

    private static final class FakePlanner implements Planner {
        private final List<Request> requests = new ArrayList<>();
        private final List<@Nullable String> templates = new ArrayList<>();
        private Answer answer = new Answer(200, "application/json", "{}", null);
        private @Nullable Unavailable failure;

        @Override
        public String openApi(Cancellation cancellation) {
            throw new UnsupportedOperationException("The description is supplied separately");
        }

        @Override
        public Answer attach(
                Request request, long length, InputStream content, Cancellation cancellation) {
            throw new UnsupportedOperationException("No file is expected");
        }

        @Override
        public Answer fetch(Request request, long most, Sink sink, Cancellation cancellation) {
            throw new UnsupportedOperationException("No file is expected");
        }

        @Override
        public Answer call(Request request, Cancellation cancellation) {
            // What goes out; the template beside it is for the record alone.
            requests.add(new Request(request.method(), request.target(), request.body()));
            templates.add(request.template());
            if (failure != null) {
                throw failure;
            }
            return answer;
        }
    }
}
