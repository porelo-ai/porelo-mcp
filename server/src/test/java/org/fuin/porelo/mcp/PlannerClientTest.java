package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.HttpClient.Header;
import org.fuin.porelo.contracts.http.HttpClient.PlainAnswer;
import org.fuin.porelo.contracts.http.HttpClient.PlainRequest;
import org.fuin.porelo.contracts.http.Limits;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.planner.client.PlannerSockets;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * porelo-mcp reaches the planner over its sockets: the person's calls on {@code planner.sock},
 * unsigned; a task's on {@code tasks.sock} alone, each signed over the planner's run, read for each
 * call and once more after a 401.
 */
class PlannerClientTest {

    private static final Path PLANNER = Path.of("/run/user/1000/porelo-planner/planner.sock");

    private static final Path TASKS = Path.of("/run/user/1000/porelo-planner/tasks.sock");

    private static final byte[] RUN = filled(1);

    private static final byte[] OTHER_RUN = filled(2);

    private static final Clock CLOCK =
            Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);

    /** Every exchange on every socket, in order: the socket's name, then what was sent. */
    private final List<String> seen = Collections.synchronizedList(new ArrayList<>());

    private final StandIn planner = new StandIn("planner");

    private final StandIn tasks = new StandIn("tasks");

    /** The runs each signature was made over, in order. */
    private final List<byte[]> signedOver = new ArrayList<>();

    /** The requests each signature was made over, in order. */
    private final List<PlannerSignature.Request> signedRequests = new ArrayList<>();

    // Harm: a transfer nobody waits for runs on for minutes and keeps one of the two places.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aCancelEndsATransferThatIsUnderWay(
            boolean fetching, @org.junit.jupiter.api.io.TempDir Path place) throws Exception {
        final Cancellation cancellation = new Cancellation();
        final java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        try (StandInPlanner stalling = new StandInPlanner(place)) {
            stalling.release = held;
            final PlannerClient client =
                    PlannerClient.of(
                            java.util.Map.of("XDG_RUNTIME_DIR", stalling.runtime().toString()),
                            LimitFactors.DEFAULT,
                            Tracing.NONE);
            final Thread cancelling =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            stalling.arrived.await();
                                            cancellation.cancel();
                                        } catch (InterruptedException ex) {
                                            Thread.currentThread().interrupt();
                                        }
                                    });

            final Planner.Unavailable ended =
                    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                            java.time.Duration.ofSeconds(20),
                            () ->
                                    org.assertj.core.api.Assertions.catchThrowableOfType(
                                            Planner.Unavailable.class,
                                            () -> {
                                                if (fetching) {
                                                    client.fetch(
                                                            new Planner.Request("GET", "/x", null),
                                                            10,
                                                            given ->
                                                                    java.io.OutputStream
                                                                            .nullOutputStream(),
                                                            cancellation);
                                                } else {
                                                    client.attach(
                                                            new Planner.Request("POST", "/x", null),
                                                            1,
                                                            new java.io.ByteArrayInputStream(
                                                                    new byte[1]),
                                                            cancellation);
                                                }
                                            }));

            cancelling.join();
            held.countDown();
            assertThat(ended).as("the call ended with the cancel").isNotNull();
        }
    }

    // Harm: the person's board read or changed wrongly, a refusal of the planner's lost, or a
    // person's call sent where tasks are judged.
    @Test
    void aPersonsCallGoesUnsignedToThePlannersSocketAloneAndGetsItsAnswer() {
        planner.answers.add(answer(409, "{\"title\":\"RunChanged\"}"));

        final Planner.Answer answer =
                person().call(
                                new Planner.Request("POST", "/projects/p/moves?x=1", "{\"a\":1}"),
                                new Cancellation());

        assertThat(answer.status()).as("the refusal's status").isEqualTo(409);
        assertThat(answer.body()).as("the refusal's body").isEqualTo("{\"title\":\"RunChanged\"}");
        assertThat(answer.contentType()).as("its type").isEqualTo("application/json");
        assertThat(seen)
                .as("one call on planner.sock, no run read, nothing on tasks.sock")
                .containsExactly(
                        "planner POST /projects/p/moves?x=1 [Accept] application/json {\"a\":1}");
    }

    // Harm: a task's request sent where the person's calls are taken, or sent unsigned.
    @Test
    void aTasksCallGoesToTheTasksSocketAloneSignedOverTheRunReadForIt() {
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(200, "{\"ok\":true}"));
        tasks.answers.add(answer(200, "{\"ok\":true}"));
        final PlannerClient client = task(signing());

        client.call(new Planner.Request("GET", "/projects/p", null), new Cancellation());
        client.call(new Planner.Request("GET", "/projects/p", null), new Cancellation());

        assertThat(seen)
                .as("each call reads the run, then sends signed, all on tasks.sock")
                .containsExactly(
                        "tasks GET /run",
                        "tasks GET /projects/p [Signed, Accept] ",
                        "tasks GET /run",
                        "tasks GET /projects/p [Signed, Accept] ");
        assertThat(signedOver)
                .as("each signature is over the run read right before it")
                .containsExactly(RUN, OTHER_RUN);
    }

    // Harm: a request porelod did not sign reaches the planner.
    @Test
    void aTasksCallThatCannotBeSignedIsSentNowhereButTheRunsRead() {
        tasks.runs.add(RUN);
        final PlannerClient client =
                task(
                        (request, run, cancellation) -> {
                            throw new Planner.Unavailable(
                                    Planner.Reason.NOT_SIGNED, "refused", null);
                        });

        final Planner.Unavailable failed =
                unavailable(client, new Planner.Request("POST", "/projects/p/changes", "{}"));

        assertThat(failed.reason()).as("why").isEqualTo(Planner.Reason.NOT_SIGNED);
        assertThat(seen).as("only the run was read").containsExactly("tasks GET /run");
    }

    // Harm: a task cut off for good by a planner that was started anew, or a refused request sent
    // again and again.
    @Test
    void aRefusedTaskCallIsSentOnceMoreOnlyWhenThePlannerRunsAnew() {
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(401, ""));
        tasks.answers.add(answer(200, "{\"ok\":true}"));

        final Planner.Answer answer =
                task(signing())
                        .call(new Planner.Request("GET", "/projects/p", null), new Cancellation());

        assertThat(answer.status()).as("the second planner's answer").isEqualTo(200);
        assertThat(signedOver).as("signed over each run").containsExactly(RUN, OTHER_RUN);
        assertThat(seen)
                .containsExactly(
                        "tasks GET /run",
                        "tasks GET /projects/p [Signed, Accept] ",
                        "tasks GET /run",
                        "tasks GET /projects/p [Signed, Accept] ");
    }

    // Harm: a request the planner refused sent again to the same planner.
    @Test
    void aRefusedTaskCallUnderTheSameRunIsNotAccepted() {
        tasks.runs.add(RUN);
        tasks.runs.add(RUN);
        tasks.answers.add(answer(401, ""));

        final Planner.Unavailable failed =
                unavailable(task(signing()), new Planner.Request("GET", "/projects/p", null));

        assertThat(failed.reason()).as("why").isEqualTo(Planner.Reason.NOT_ACCEPTED);
        assertThat(seen)
                .as("the run read again, the call sent once")
                .containsExactly(
                        "tasks GET /run",
                        "tasks GET /projects/p [Signed, Accept] ",
                        "tasks GET /run");
    }

    // Harm: a request refused twice sent a third time.
    @Test
    void aSecondRefusalAfterThePlannerRanAnewEndsTheCall() {
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(401, ""));
        tasks.answers.add(answer(401, ""));

        assertThat(unavailable(task(signing()), new Planner.Request("GET", "/p", null)).reason())
                .isEqualTo(Planner.Reason.NOT_ACCEPTED);
        assertThat(seen).filteredOn(line -> line.startsWith("tasks GET /p ")).hasSize(2);
    }

    // Harm: the person's call retried against a planner that answers the person nothing but 401.
    @Test
    void aRefusalOnThePlannersSocketIsNotAcceptedAtOnce() {
        planner.answers.add(answer(401, ""));

        assertThat(unavailable(person(), new Planner.Request("GET", "/p", null)).reason())
                .isEqualTo(Planner.Reason.NOT_ACCEPTED);
        assertThat(seen).containsExactly("planner GET /p [Accept] ");
    }

    // Harm: the wait a busy planner asks for lost, or a wait of hours believed.
    @Test
    void aRefusalsRetryAfterIsKeptOnlyAsPlainSecondsUpToAnHour() {
        for (final String wait : List.of("1", "3600")) {
            planner.answers.add(answer(503, "{\"title\":\"VerifierBusy\"}", "Retry-After", wait));
            assertThat(
                            person().call(
                                            new Planner.Request("GET", "/p", null),
                                            new Cancellation())
                                    .retryAfter())
                    .as("Retry-After " + wait)
                    .isEqualTo(Integer.valueOf(wait));
        }
        planner.answers.add(answer(503, "{}"));
        assertThat(
                        person().call(new Planner.Request("GET", "/p", null), new Cancellation())
                                .retryAfter())
                .as("no Retry-After")
                .isNull();
        planner.answers.add(answer(503, "{}", "Retry-After", "0"));
        assertThat(
                        person().call(new Planner.Request("GET", "/p", null), new Cancellation())
                                .retryAfter())
                .as("Retry-After 0")
                .isZero();
        for (final String wait :
                List.of("3601", "-1", "1.5", "", "00002", "Wed, 21 Oct 2015 07:28:00 GMT")) {
            planner.answers.add(answer(503, "{}", "Retry-After", wait));
            assertThat(
                            person().call(
                                            new Planner.Request("GET", "/p", null),
                                            new Cancellation())
                                    .retryAfter())
                    .as("Retry-After " + wait)
                    .isNull();
        }
    }

    // Harm: a write the agent took back carried out all the same, since its cancel came once the
    // signature was there, the first one or that of the resend.
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aCallCancelledOnceItsSignatureIsThereIsNotSent(int cancelledAt) {
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(401, ""));
        tasks.answers.add(answer(200, "{}"));
        final Cancellation cancellation = new Cancellation();
        final PlannerClient.Signer signing = signing();
        final PlannerClient client =
                task(
                        (request, run, given) -> {
                            final Map<String, String> headers = signing.sign(request, run, given);
                            if (signedRequests.size() == cancelledAt) {
                                cancellation.cancel();
                            }
                            return headers;
                        });

        final CallFailed failed =
                catchThrowableOfType(
                        CallFailed.class,
                        () ->
                                client.call(
                                        new Planner.Request("POST", "/p/changes", "{}"),
                                        cancellation));

        assertThat(failed).as("the call ends").hasMessageContaining("cancelled");
        assertThat(seen.stream().filter(each -> each.contains("/p/changes")))
                .as("what was sent before the cancel, and nothing after")
                .hasSize(cancelledAt - 1);
    }

    // Harm: a resent request that repeats its nonce refused as a replay, or one signed over a body
    // type it is not sent with.
    @Test
    void aResentTaskCallIsSignedAnewOverItsOwnTypeAndBody() {
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(401, ""));
        tasks.answers.add(answer(200, "{}"));

        task(signing())
                .call(new Planner.Request("POST", "/p/changes", "{\"a\":1}"), new Cancellation());

        assertThat(signedRequests).hasSize(2);
        assertThat(signedRequests.get(0).nonce())
                .as("a fresh nonce for the resend")
                .isNotEqualTo(signedRequests.get(1).nonce());
        assertThat(signedRequests)
                .as("signed over the type and body sent")
                .allSatisfy(
                        signed -> {
                            assertThat(signed.contentType()).isEqualTo("application/json");
                            assertThat(new String(signed.body(), StandardCharsets.UTF_8))
                                    .isEqualTo("{\"a\":1}");
                            assertThat(signed.time()).isEqualTo(1_800_000_000L);
                        });
        assertThat(seen)
                .filteredOn(line -> line.startsWith("tasks POST "))
                .containsOnly("tasks POST /p/changes [Signed, Accept] application/json {\"a\":1}");
    }

    // Harm: a resend after a planner's restart sent over a socket nobody checked since.
    @Test
    void aResendFindsAndChecksTheSocketsAnew() {
        final int[] found = {0};
        tasks.runs.add(RUN);
        tasks.runs.add(OTHER_RUN);
        tasks.answers.add(answer(401, ""));
        tasks.answers.add(answer(200, "{}"));
        final PlannerClient client =
                new PlannerClient(
                        () -> {
                            found[0]++;
                            return new PlannerSockets(PLANNER, TASKS);
                        },
                        this::socket,
                        LimitFactors.DEFAULT,
                        CLOCK,
                        signing());

        client.call(new Planner.Request("GET", "/p", null), new Cancellation());

        assertThat(found[0]).as("found for the call and again for its resend").isEqualTo(2);
    }

    // Harm: a call sent while the run's read found nobody, or named as one that may have been
    // carried out.
    @Test
    void aRunFindingNobodyIsNotRunningAndNothingIsSent() {
        tasks.failures.add(notConnected());

        assertThat(unavailable(task(signing()), new Planner.Request("GET", "/p", null)).reason())
                .isEqualTo(Planner.Reason.NOT_RUNNING);
        assertThat(signedOver).as("nothing signed").isEmpty();
    }

    // Harm: the run's read waiting longer than a read may, or cut off before.
    @Test
    void theRunIsReadWithinAReadsLimitTimesTheFactor() {
        tasks.runs.add(RUN);
        tasks.answers.add(answer(200, "{}"));
        final PlannerClient client =
                new PlannerClient(
                        () -> new PlannerSockets(PLANNER, TASKS),
                        this::socket,
                        LimitFactors.parse("services=0.1"),
                        CLOCK,
                        signing());

        client.call(new Planner.Request("POST", "/p/changes", "{}"), new Cancellation());

        assertThat(tasks.deadlines).containsExactly(Duration.ofSeconds(3), Duration.ofSeconds(60));
    }

    // Harm: a runtime directory the environment names that is no path taken as a refused
    // description, or ending the process.
    @Test
    void aRuntimeDirectoryThatIsNoPathIsASocketRefused() {
        final Planner.Unavailable failed =
                catchThrowableOfType(
                        Planner.Unavailable.class,
                        () -> PlannerClient.sockets(Map.of("XDG_RUNTIME_DIR", "/run/a\u0000b")));

        assertThat(failed).as("refused").isNotNull();
        assertThat(failed.reason()).isEqualTo(Planner.Reason.SOCKET_REFUSED);
    }

    // Harm: an account without a login session, whose environment names no runtime directory,
    // looking for its planner anywhere but its own /run/user/<uid>.
    @Test
    void withNoRuntimeDirectoryNamedThePlannerIsLookedForInTheAccountsOwn() throws Exception {
        final String own = "/run/user/" + SocketPlace.ownUid() + "/porelo-planner/";
        for (final Map<String, String> environment :
                List.of(Map.<String, String>of(), Map.of("XDG_RUNTIME_DIR", ""))) {
            try {
                assertThat(PlannerClient.sockets(environment).tasks().toString())
                        .as("found under %s", environment)
                        .startsWith(own);
            } catch (Planner.Unavailable | PlannerSockets.Unreachable ex) {
                assertThat(ex.getMessage()).as("looked for under %s", environment).contains(own);
            }
        }
    }

    // Harm: a request line broken by a method no description names.
    @Test
    void aMethodThatIsNotOneUpperCaseWordIsNeverSent() {
        for (final String method : List.of("", "get", "GET /x HTTP/1.1\r\nX:", "G T")) {
            assertThat(
                            catchThrowableOfType(
                                    IllegalArgumentException.class,
                                    () ->
                                            person().call(
                                                            new Planner.Request(method, "/p", null),
                                                            new Cancellation())))
                    .as(method)
                    .isNotNull();
        }
        assertThat(seen).isEmpty();
    }

    // Harm: an agent told the planner may still carry out a call that never left, or the reverse.
    @Test
    void nothingSentIsNotRunningAndNoAnswerSaysThePlannerMayStillCarryItOut() {
        planner.failures.add(notConnected());
        planner.failures.add(timedOut());

        final Planner.Unavailable notSent =
                unavailable(person(), new Planner.Request("POST", "/p/changes", "{}"));
        final Planner.Unavailable sent =
                unavailable(person(), new Planner.Request("POST", "/p/changes", "{}"));

        assertThat(notSent.reason()).isEqualTo(Planner.Reason.NOT_RUNNING);
        assertThat(notSent.getMessage()).contains("nothing was sent");
        assertThat(sent.reason()).isEqualTo(Planner.Reason.NO_ANSWER);
        assertThat(sent.getMessage()).contains("WHOLE_DEADLINE", "may still carry it out");
    }

    // Harm: an agent whose save lost its answer makes it twice, since it was not told its key makes
    // the repeat safe, or was told so for a save that carried none.
    @Test
    void aLostAnswerNamesTheKeyAsTheWayBackOnlyForASaveThatCarriedOneAndIsSentOnce() {
        planner.failures.add(timedOut());
        planner.failures.add(timedOut());

        final Planner.Unavailable keyed =
                unavailable(
                        person(),
                        new Planner.Request("POST", "/p/issues", "{\"requestKey\":\"k-1\"}"));
        final int sentWithKey = planner.deadlines.size();
        final Planner.Unavailable unkeyed =
                unavailable(
                        person(),
                        new Planner.Request("POST", "/p/issues", "{\"title\":\"no requestKey\"}"));

        assertThat(sentWithKey).as("the keyed save reached the planner once").isEqualTo(1);
        assertThat(planner.deadlines).as("porelo-mcp sends neither again itself").hasSize(2);
        assertThat(keyed.getMessage())
                .as("a save with a key is sent again as it was")
                .contains("send the same call again", "same requestKey")
                .as("a key the planner may have forgotten is asked for first")
                .contains("ask getSave with the key first")
                .doesNotContain("read what it holds");
        assertThat(unkeyed.getMessage())
                .as("a save without a key is looked up first")
                .contains("read what it holds before sending it again")
                .doesNotContain("send the same call again");
    }

    // Harm: an agent told a call may have been carried out when only the run's read failed.
    @Test
    void aRunThatCannotBeReadSaysTheCallWasNotSent() {
        tasks.runs.add(new byte[31]);

        final Planner.Unavailable failed =
                unavailable(task(signing()), new Planner.Request("POST", "/p/changes", "{}"));

        assertThat(failed.reason()).isEqualTo(Planner.Reason.NO_ANSWER);
        assertThat(failed.getMessage()).contains("status 200, 31 bytes", "was not sent");
        assertThat(seen).containsExactly("tasks GET /run");
    }

    // Harm: a socket another account placed used, or a missing planner shown as a foreign one.
    @ParameterizedTest
    @EnumSource(PlannerSockets.Reason.class)
    void socketsThatCannotBeFoundAreNamedAndNothingIsSent(PlannerSockets.Reason reason) {
        final PlannerClient client =
                new PlannerClient(
                        () -> {
                            throw new PlannerSockets.Unreachable(reason, "the check", null);
                        },
                        this::socket,
                        LimitFactors.DEFAULT,
                        CLOCK,
                        null);

        assertThat(unavailable(client, new Planner.Request("GET", "/p", null)).reason())
                .isEqualTo(
                        reason == PlannerSockets.Reason.NOT_RUNNING
                                ? Planner.Reason.NOT_RUNNING
                                : Planner.Reason.SOCKET_REFUSED);
        assertThat(seen).isEmpty();
    }

    // Harm: a planner started anew on new sockets never reached again.
    @Test
    void theSocketsAreFoundAnewForEveryCall() {
        final int[] found = {0};
        planner.answers.add(answer(200, "{}"));
        planner.answers.add(answer(200, "{}"));
        final PlannerClient client =
                new PlannerClient(
                        () -> {
                            found[0]++;
                            return new PlannerSockets(PLANNER, TASKS);
                        },
                        this::socket,
                        LimitFactors.DEFAULT,
                        CLOCK,
                        null);

        client.call(new Planner.Request("GET", "/p", null), new Cancellation());
        client.call(new Planner.Request("GET", "/p", null), new Cancellation());

        assertThat(found[0]).isEqualTo(2);
    }

    // Harm: a slow board write cut off while the planner still works on it, its outcome unknown.
    @Test
    void aWriteWaitsTenMinutesAndAReadThirtySecondsTimesTheFactor() {
        final PlannerClient client =
                new PlannerClient(
                        () -> new PlannerSockets(PLANNER, TASKS),
                        this::socket,
                        LimitFactors.parse("services=0.1"),
                        CLOCK,
                        null);
        planner.answers.add(answer(200, "{}"));
        planner.answers.add(answer(200, "{}"));

        client.call(new Planner.Request("POST", "/p/changes", "{}"), new Cancellation());
        client.call(new Planner.Request("GET", "/p", null), new Cancellation());

        assertThat(planner.deadlines)
                .containsExactly(Duration.ofSeconds(60), Duration.ofSeconds(3));
    }

    // Harm: a request line broken or a request sent to another host than the planner.
    @Test
    void aTargetThatIsNotOnePathAndQueryIsNeverSent() {
        for (final String target :
                List.of("http://elsewhere/p", "//elsewhere/p", "/p#x", "/p q", "/p\r\nX: y", "p")) {
            assertThat(
                            catchThrowableOfType(
                                    IllegalArgumentException.class,
                                    () ->
                                            person().call(
                                                            new Planner.Request(
                                                                    "GET", target, null),
                                                            new Cancellation())))
                    .as(target)
                    .isNotNull();
        }
        assertThat(seen).isEmpty();
    }

    // Harm: an error page taken as the planner's description.
    @Test
    void aDescriptionAnsweredWithAnotherStatusIsNoDescription() {
        planner.answers.add(answer(404, "not here"));

        final Planner.Unavailable failed =
                catchThrowableOfType(
                        Planner.Unavailable.class, () -> person().openApi(new Cancellation()));

        assertThat(failed.reason()).isEqualTo(Planner.Reason.NO_DESCRIPTION);
    }

    private PlannerClient person() {
        return new PlannerClient(
                () -> new PlannerSockets(PLANNER, TASKS),
                this::socket,
                LimitFactors.DEFAULT,
                CLOCK,
                null);
    }

    private PlannerClient task(PlannerClient.Signer signer) {
        return new PlannerClient(
                () -> new PlannerSockets(PLANNER, TASKS),
                this::socket,
                LimitFactors.DEFAULT,
                CLOCK,
                signer);
    }

    /** Signs as porelod would, keeping the run each signature binds. */
    private PlannerClient.Signer signing() {
        return (request, run, cancellation) -> {
            assertThat(request.host()).as("the signed Host").isEqualTo("localhost");
            signedOver.add(run.clone());
            signedRequests.add(request);
            return Map.of("Signed", HexFormat.of().formatHex(run));
        };
    }

    private PlannerClient.Socket socket(Path path) {
        if (path.equals(PLANNER)) {
            return planner;
        }
        if (path.equals(TASKS)) {
            return tasks;
        }
        throw new AssertionError("no socket at " + path);
    }

    private static Planner.Unavailable unavailable(PlannerClient client, Planner.Request request) {
        final Planner.Unavailable failed =
                catchThrowableOfType(
                        Planner.Unavailable.class, () -> client.call(request, new Cancellation()));
        assertThat(failed).as("the call fails").isNotNull();
        return failed;
    }

    private static PlainAnswer answer(int status, String body, String... headers) {
        final List<Header> list = new ArrayList<>();
        list.add(new Header("Content-Type", "application/json"));
        for (int i = 0; i < headers.length; i += 2) {
            list.add(new Header(headers[i], headers[i + 1]));
        }
        return new PlainAnswer(status, list, body.getBytes(StandardCharsets.UTF_8));
    }

    private static CallFailedException notConnected() {
        return new CallFailedException(
                CallFailedException.Why.NOT_CONNECTED, false, null, "refused", null);
    }

    private static CallFailedException timedOut() {
        return new CallFailedException(
                CallFailedException.Why.WHOLE_DEADLINE, true, null, "timed out", null);
    }

    private static byte[] filled(int value) {
        final byte[] bytes = new byte[PlannerSignature.RUN_BYTES];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    /** One socket of a planner for the tests, answering from its queues. */
    private final class StandIn implements PlannerClient.Socket {

        private final String name;

        final Deque<PlainAnswer> answers = new ArrayDeque<>();

        final Deque<byte[]> runs = new ArrayDeque<>();

        final Deque<CallFailedException> failures = new ArrayDeque<>();

        final List<Duration> deadlines = new ArrayList<>();

        StandIn(String name) {
            this.name = name;
        }

        @Override
        public PlainAnswer call(PlainRequest request, Limits limits) throws CallFailedException {
            deadlines.add(limits.whole());
            assertThat(limits.largestAnswer()).as("the bound of an answer").isEqualTo(16 << 20);
            if (request.target().equals("/run")) {
                seen.add(name + " " + request.method() + " /run");
                fail();
                final byte @Nullable [] run = runs.poll();
                if (run == null) {
                    throw new AssertionError("no run left on " + name);
                }
                return new PlainAnswer(200, List.of(), run);
            }
            fail();
            final byte @Nullable [] body = request.body();
            seen.add(
                    name
                            + " "
                            + request.method()
                            + " "
                            + request.target()
                            + " "
                            + request.headers().stream()
                                    .map(Header::name)
                                    .filter(header -> !header.equals("Content-Type"))
                                    .toList()
                            + request.headers().stream()
                                    .filter(header -> header.name().equals("Content-Type"))
                                    .map(header -> " " + header.value())
                                    .collect(java.util.stream.Collectors.joining())
                            + " "
                            + (body == null ? "" : new String(body, StandardCharsets.UTF_8)));
            final @Nullable PlainAnswer next = answers.poll();
            if (next == null) {
                throw new AssertionError("no answer left on " + name);
            }
            return next;
        }

        private void fail() throws CallFailedException {
            final @Nullable CallFailedException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
        }
    }
}
