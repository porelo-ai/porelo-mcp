package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One call of the daemon over its socket, answered, refused, streamed, broken or cancelled. */
class SocketDaemonTest {

    @TempDir Path directory;

    // Harm: an agent told a start was refused without the reason the daemon gave, or told the
    // daemon broke when it only said no.
    @Test
    void aRefusalComesBackWithTheNameAndParametersTheDaemonGave() throws Exception {
        try (var daemon =
                standIn(
                        "Stop",
                        (parameters, replies) -> {
                            throw new CallFailed("NoSuchTask", Map.of("task", "t-1"));
                        })) {
            final CallFailed failed =
                    failed(() -> daemon.reached().call("Stop", Map.of("task", "t-1")));

            assertThat(failed.refusal()).as("the refusal's name").isEqualTo("NoSuchTask");
            assertThat(failed.parameters()).as("its parameters").isEqualTo(Map.of("task", "t-1"));
        }
    }

    // Harm: a call the daemon carried out reported as one it never got, so the agent repeats it.
    @Test
    void aCallCutOffAfterItWasSentMayHaveRun() throws Exception {
        try (var daemon = standIn("Stop", (parameters, replies) -> replies.breakOff())) {
            final CallFailed failed =
                    failed(() -> daemon.reached().call("Stop", Map.of("task", "t-1")));

            assertThat(failed.refusal()).as("no refusal of the daemon's").isNull();
            assertThat(failed.getMessage()).as("what is known").contains("it may have run");
        }
    }

    // Harm: half a stream taken for the whole one, its end never reported missing.
    @Test
    void aStreamThatEndsWithoutItsLastAnswerIsBroken() throws Exception {
        final List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
        try (var daemon =
                standIn(
                        "Watch",
                        (parameters, replies) -> {
                            replies.more(Map.of("tasks", List.of()));
                            replies.breakOff();
                        })) {
            final SocketDaemon reached = daemon.reached();

            final CallFailed failed =
                    failed(() -> reached.stream("Watch", Map.of(), got::add, new Cancellation()));

            assertThat(got).as("what came before is passed on").hasSize(1);
            assertThat(failed.refusal()).as("no refusal of the daemon's").isNull();
        }
    }

    // Harm: a refusal in the middle of a stream lost, or shown as one more answer.
    @Test
    void aRefusalWithinAStreamEndsItAsThatRefusal() throws Exception {
        final List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
        try (var daemon =
                standIn(
                        "Watch",
                        (parameters, replies) -> {
                            replies.more(Map.of("tasks", List.of()));
                            throw new CallFailed("NoSuchTask", Map.of("task", "t-1"));
                        })) {
            final SocketDaemon reached = daemon.reached();

            final CallFailed failed =
                    failed(() -> reached.stream("Watch", Map.of(), got::add, new Cancellation()));

            assertThat(got).as("only the answer before it").hasSize(1);
            assertThat(failed.refusal()).as("the refusal").isEqualTo("NoSuchTask");
        }
    }

    // Harm: a cancelled call that keeps its connection, so the daemon works on for nobody.
    @Test
    void aCancelClosesTheCallsConnection() throws Exception {
        final CountDownLatch working = new CountDownLatch(1);
        final CountDownLatch gone = new CountDownLatch(1);
        try (var daemon =
                standIn(
                        "Stop",
                        (parameters, replies) -> {
                            working.countDown();
                            replies.awaitGone();
                            gone.countDown();
                        })) {
            final SocketDaemon reached = daemon.reached();
            final Cancellation cancellation = new Cancellation();
            final Thread calling =
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            failed(
                                                    () ->
                                                            reached.call(
                                                                    "Stop",
                                                                    Map.of("task", "t-1"),
                                                                    cancellation)));
            assertThat(working.await(10, TimeUnit.SECONDS)).as("the call arrived").isTrue();

            cancellation.cancel();

            assertThat(gone.await(10, TimeUnit.SECONDS)).as("the daemon sees it end").isTrue();
            assertThat(calling.join(java.time.Duration.ofSeconds(10))).as("it returns").isTrue();
        }
    }

    // Harm: a call cancelled before it began sent all the same.
    @Test
    void aCallCancelledBeforeItBeginsReachesNobody() throws Exception {
        try (var daemon = standIn("Stop", (parameters, replies) -> replies.last(Map.of()))) {
            final SocketDaemon reached = daemon.reached();
            final Cancellation cancellation = new Cancellation();
            cancellation.cancel();

            final CallFailed failed =
                    failed(() -> reached.call("Stop", Map.of("task", "t-1"), cancellation));

            assertThat(failed.getMessage()).as("said so").contains("the call was not sent");
            assertThat(daemon.calls).as("the daemon got no call").isEmpty();
        }
    }

    // Harm: an argument dropped or changed on its way, so the daemon judges another call than the
    // agent made.
    @Test
    void argumentsReachTheDaemonUnchangedNullAndUnknownOnesToo() throws Exception {
        final Map<String, Object> sent = new java.util.LinkedHashMap<>();
        sent.put("task", null);
        sent.put("unknown", List.of("a", Map.of("b", new java.math.BigDecimal("1.50"))));
        try (var daemon = standIn("Stop", (parameters, replies) -> replies.last(Map.of()))) {
            daemon.reached().call("Stop", sent);

            assertThat(daemon.calls).as("one call").hasSize(1);
            assertThat(daemon.calls.getFirst().getValue()).as("as sent").isEqualTo(sent);
        }
    }

    private StandInDaemon standIn(String name, StandInDaemon.Method method) throws Exception {
        return new StandInDaemon(directory, StandInDaemon.document(), Map.of(name, method));
    }

    private static CallFailed failed(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        final CallFailed failed = catchThrowableOfType(CallFailed.class, call);
        assertThat(failed).as("the call fails").isNotNull();
        return failed;
    }
}
