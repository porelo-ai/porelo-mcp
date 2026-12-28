package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.fuin.porelo.mcp.ContractToolsTest.request;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A call that never left is tried again, one that was sent never is, and a daemon that stays away
 * is answered for at once.
 */
@Timeout(30)
class DaemonGuardTest {

    private static final StandInDaemon.Method ANSWERS =
            (parameters, replies) -> replies.last(Map.of("tasks", List.of()));

    private static final StandInDaemon.Method BREAKS_OFF =
            (parameters, replies) -> replies.breakOff();

    /** A first pause of ten seconds. */
    private static final LimitFactors SLOW_TRIES = LimitFactors.parse("services=4,retries=100");

    /** The breaker lets a call through after one second. */
    private static final LimitFactors SHORT_REFUSAL = LimitFactors.parse("retries=0.1");

    private final List<String> printed = new CopyOnWriteArrayList<>();

    private final List<String> exported = new CopyOnWriteArrayList<>();

    @TempDir Path directory;

    // Harm: a call lost to a restart of porelod, which an agent takes for a failed one.
    @Test
    void aCallMadeWhileNoDaemonListensIsAnsweredOnceItIsBack() throws Exception {
        final SocketDaemon daemon = gone(LimitFactors.DEFAULT);
        final CompletableFuture<Map<String, Object>> once =
                CompletableFuture.supplyAsync(() -> daemon.call("List", Map.of()));
        final List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
        final CompletableFuture<Map<String, Object>> streamed =
                CompletableFuture.supplyAsync(
                        () -> daemon.stream("Tail", Map.of(), got::add, new Cancellation()));
        final CompletableFuture<Map<String, Object>> started =
                CompletableFuture.supplyAsync(() -> daemon.call("Start", Map.of()));
        Thread.sleep(1_000);

        try (var back = standIn(Map.of("List", ANSWERS, "Tail", ANSWERS, "Start", ANSWERS))) {
            assertThat(once.get(10, TimeUnit.SECONDS)).as("asked once").containsKey("tasks");
            assertThat(streamed.get(10, TimeUnit.SECONDS)).as("as a stream").containsKey("tasks");
            assertThat(started.get(10, TimeUnit.SECONDS)).as("a start").containsKey("tasks");

            assertThat(back.calls.stream().map(Map.Entry::getKey))
                    .as("each call reached the daemon one time")
                    .containsExactlyInAnyOrder("List", "Tail", "Start");
            assertThat(got).as("the stream's one answer").hasSize(1);
        }
        assertThat(printed)
                .as("the failed tries and their pauses")
                .anyMatch(line -> line.matches("List: try 1 failed after .* follows in \\d+ ms"))
                .anyMatch(line -> line.startsWith("List: try 2 failed after "))
                .anyMatch(line -> line.startsWith("Tail: try 1 failed after "))
                .anyMatch(line -> line.startsWith("Info: try 1 failed after "));
    }

    // Harm: a task started twice, or any writing call carried out twice.
    @Test
    void aCallThatWasSentIsNeverSentAgain() throws Exception {
        try (var daemon = standIn(Map.of("Start", BREAKS_OFF, "List", BREAKS_OFF))) {
            final SocketDaemon reached = reached(daemon, LimitFactors.DEFAULT);

            for (final String name : List.of("Start", "List")) {
                assertThat(refused(() -> reached.call(name, Map.of())))
                        .as(name)
                        .contains("may have run");
            }

            assertThat(daemon.calls.stream().map(Map.Entry::getKey))
                    .as("each was sent one time")
                    .containsExactly("Start", "List");
        }
    }

    // Harm: an agent waits longer for a daemon that is gone than for one that hangs.
    @Test
    void aCallTriedAgainEndsWithinItsLimit() throws Exception {
        final SocketDaemon daemon = gone(LimitFactors.parse("services=0.1"));
        final long begun = System.nanoTime();

        final String said = refused(() -> daemon.call("List", Map.of()));

        assertThat(said).as("nothing was sent").contains("the call was not sent");
        assertThat(Duration.ofNanos(System.nanoTime() - begun))
                .as("its limit is 3 seconds")
                .isLessThan(Duration.ofSeconds(3));
        assertThat(printed).as("it was tried again").hasSizeGreaterThan(1);
    }

    // Harm: a call the agent was already told has failed is done all the same.
    @Test
    void aThreadWokenAfterTheLimitTriesNoMore() throws Exception {
        final Lines late =
                (whole, outside) -> {
                    printed.add(whole);
                    LockSupport.parkNanos(Duration.ofMillis(3_100).toNanos());
                };
        final SocketDaemon daemon;
        try (var described = standIn(Map.of())) {
            daemon =
                    new SocketDaemon(
                            described.socket(),
                            LimitFactors.parse("services=0.1"),
                            Tracing.NONE,
                            late);
            daemon.describe(Lines.printed(System.err));
        }

        refused(() -> daemon.call("List", Map.of()));

        assertThat(printed)
                .as("one try, its limit being 3 seconds")
                .singleElement()
                .asString()
                .contains("the next one follows");
    }

    // Harm: a daemon that refuses what it should refuse taken for one that is down.
    @Test
    void aNamedRefusalIsNotTriedAgainAndSetsTheCountBack() throws Exception {
        final StandInDaemon.Method refuses =
                (parameters, replies) -> {
                    throw new CallFailed("NoSuchTask", Map.of("task", "t-9"));
                };
        try (var daemon = standIn(Map.of("List", BREAKS_OFF, "Tail", refuses))) {
            final SocketDaemon reached = reached(daemon, LimitFactors.DEFAULT);
            fail(reached, 4);
            final CallFailed refusal =
                    catchThrowableOfType(
                            CallFailed.class, () -> reached.call("Tail", Map.of("task", "t-9")));
            fail(reached, 4);

            assertThat(refusal.refusal()).as("its name").isEqualTo("NoSuchTask");
            assertThat(refusal.parameters()).as("as it came").isEqualTo(Map.of("task", "t-9"));
            assertThat(daemon.calls).as("every call reached the daemon, each once").hasSize(9);
        }
    }

    // Harm: every call of an agent waiting for itself while porelod is down, or none let through
    // once it is back.
    @Test
    void afterFiveCallsWithoutAnAnswerTheNextIsRefusedAtOnceUntilOneIsAnswered() throws Exception {
        final SocketDaemon reached;
        try (var daemon = standIn(Map.of("List", BREAKS_OFF))) {
            reached = reached(daemon, SHORT_REFUSAL);
            fail(reached, 5);
            final long begun = System.nanoTime();
            final String said = refused(() -> reached.call("List", Map.of()));
            final Duration took = Duration.ofNanos(System.nanoTime() - begun);

            assertThat(took).as("refused at once").isLessThan(Duration.ofMillis(100));
            assertThat(said)
                    .as("the count, the pause, the last failure and that nothing was sent")
                    .contains("5 calls in a row")
                    .containsPattern("asked again in [0-9.]+ seconds")
                    .contains("BROKEN_OFF")
                    .contains("the call was not sent");
            assertThat(daemon.calls).as("it reached no socket").hasSize(5);
        }
        try (var daemon = standIn(Map.of("List", ANSWERS))) {
            Thread.sleep(1_100);

            reached.call("List", Map.of());
            reached.call("List", Map.of());

            assertThat(daemon.calls).as("answered, and the next one goes too").hasSize(2);
            assertThat(printed)
                    .as("both changes are said")
                    .contains("porelod gives no answer, calls are refused for now")
                    .contains("porelod answers again");
        }
    }

    // Harm: one long start or followed log keeping every other call out for hours.
    @Test
    void aStartOrAStreamLetThroughFirstDoesNotKeepTheOthersOut() throws Exception {
        for (final String name : List.of("Start", "Tail")) {
            final CountDownLatch end = new CountDownLatch(1);
            final StandInDaemon.Method lasting =
                    (parameters, replies) -> {
                        if (replies.streaming()) {
                            replies.more(Map.of("line", "one"));
                        }
                        await(end);
                        replies.last(Map.of("line", "two"));
                    };
            try (var daemon = standIn(Map.of("Show", BREAKS_OFF, "List", ANSWERS, name, lasting))) {
                final SocketDaemon reached = reached(daemon, SHORT_REFUSAL);
                for (int i = 0; i < 5; i++) {
                    refused(() -> reached.call("Show", Map.of()));
                }
                Thread.sleep(1_100);
                final CompletableFuture<?> first =
                        CompletableFuture.supplyAsync(
                                () ->
                                        name.equals("Start")
                                                ? reached.call(name, Map.of())
                                                : reached.stream(
                                                        name,
                                                        Map.of(),
                                                        reply -> {},
                                                        new Cancellation()));
                until(() -> printed.contains("porelod answers again"), name + " is under way");

                reached.call("List", Map.of());

                assertThat(first).as("%s still runs", name).isNotDone();
            } finally {
                end.countDown();
                printed.clear();
            }
        }
    }

    // Harm: a client that cancels the one call let through shuts every later one out for good.
    @Test
    void aCancelOfTheCallLetThroughLetsTheNextOneThrough() throws Exception {
        final StandInDaemon.Method waits = (parameters, replies) -> replies.awaitGone();
        try (var daemon = standIn(Map.of("Show", BREAKS_OFF, "Tail", waits, "List", ANSWERS))) {
            final SocketDaemon reached = reached(daemon, SHORT_REFUSAL);
            for (int i = 0; i < 5; i++) {
                refused(() -> reached.call("Show", Map.of()));
            }
            Thread.sleep(1_100);
            final Cancellation cancellation = new Cancellation();
            final CompletableFuture<String> first =
                    CompletableFuture.supplyAsync(
                            () -> refused(() -> reached.call("Tail", Map.of(), cancellation)));
            until(() -> daemon.calls.size() == 6, "the call let through");

            assertThat(refused(() -> reached.call("List", Map.of())))
                    .as("one is let through at a time")
                    .contains("by another call just now");
            cancellation.cancel();
            first.get(5, TimeUnit.SECONDS);

            assertThat(reached.call("List", Map.of())).as("the next one").containsKey("tasks");
        }
    }

    // Harm: a daemon that dies in every answer keeps every caller of a stream waiting for itself.
    @Test
    void aStreamThatBreaksOffBeforeItsFirstAnswerCountsAsNone() throws Exception {
        final StandInDaemon.Method begins = (parameters, replies) -> replies.breakOffInFirstEvent();
        try (var daemon = standIn(Map.of("Tail", begins))) {
            final SocketDaemon reached = reached(daemon, LimitFactors.DEFAULT);
            for (int i = 0; i < 5; i++) {
                refused(() -> tail(reached, new Cancellation()));
            }

            assertThat(refused(() -> tail(reached, new Cancellation())))
                    .as("the sixth")
                    .contains("5 calls in a row");
        }
    }

    // Harm: a daemon taken to be down gets several calls at once, by the cancel of an old one.
    @Test
    void theCancelOfAnEarlierTrialDoesNotGiveALaterOneAway() throws Exception {
        final CountDownLatch end = new CountDownLatch(1);
        final StandInDaemon.Method waits = (parameters, replies) -> replies.awaitGone();
        final StandInDaemon.Method late =
                (parameters, replies) -> {
                    await(end);
                    replies.last(Map.of("tasks", List.of()));
                };
        try (var daemon = standIn(Map.of("Tail", waits, "Watch", late, "List", BREAKS_OFF))) {
            final SocketDaemon reached = reached(daemon, SHORT_REFUSAL);
            final CompletableFuture<?> old =
                    CompletableFuture.supplyAsync(() -> reached.call("Watch", Map.of()));
            until(() -> daemon.calls.size() == 1, "a call from before");
            fail(reached, 5);
            Thread.sleep(1_100);
            final Cancellation first = new Cancellation();
            final CompletableFuture<String> earlier =
                    CompletableFuture.supplyAsync(() -> refused(() -> tail(reached, first)));
            until(() -> daemon.calls.size() == 7, "the first trial");
            end.countDown();
            old.get(5, TimeUnit.SECONDS);
            fail(reached, 5);
            Thread.sleep(1_100);
            final Cancellation second = new Cancellation();
            final CompletableFuture<String> later =
                    CompletableFuture.supplyAsync(() -> refused(() -> tail(reached, second)));
            until(() -> daemon.calls.size() == 13, "the second trial");
            first.cancel();
            earlier.get(5, TimeUnit.SECONDS);

            assertThat(refused(() -> reached.call("List", Map.of())))
                    .as("the second trial is still the only call")
                    .contains("by another call just now");
            second.cancel();
            later.get(5, TimeUnit.SECONDS);
        }
    }

    // Harm: a client's cancels taken for a daemon that is down.
    @Test
    void cancelledCallsDoNotCount() throws Exception {
        final StandInDaemon.Method waits = (parameters, replies) -> replies.awaitGone();
        try (var daemon = standIn(Map.of("Tail", waits, "List", ANSWERS))) {
            final SocketDaemon reached = reached(daemon, LimitFactors.DEFAULT);
            for (int i = 1; i <= 6; i++) {
                final int count = i;
                final Cancellation cancellation = new Cancellation();
                final CompletableFuture<String> call =
                        CompletableFuture.supplyAsync(
                                () -> refused(() -> reached.call("Tail", Map.of(), cancellation)));
                until(() -> daemon.calls.size() == count, "call " + count);
                cancellation.cancel();
                call.get(5, TimeUnit.SECONDS);
            }

            assertThat(reached.call("List", Map.of())).as("still let through").isNotEmpty();
            assertThat(printed).as("a cancel is no failure to name").isEmpty();
        }
    }

    // Harm: what an agent wrote, or a path of the machine, leaving it in a line.
    @Test
    void noLineHoldsAParameterAndNoExportedOneThePath() throws Exception {
        final String marker = "marker-7f3a";
        final SocketDaemon daemon;
        try (var up = standIn(Map.of("List", BREAKS_OFF, "Tail", ANSWERS))) {
            daemon = reached(up, LimitFactors.parse("services=0.1"));
            daemon.call("Tail", Map.of("task", marker));
            assertThat(printed).as("a call that succeeds says nothing").isEmpty();
            refused(() -> daemon.call("List", Map.of("task", marker)));
        }
        refused(() -> daemon.call("List", Map.of("task", marker)));

        assertThat(printed).as("there are lines of both failures").hasSizeGreaterThan(2);
        assertThat(printed).as("printed").noneMatch(line -> line.contains(marker));
        assertThat(exported)
                .as("exported")
                .hasSameSizeAs(printed)
                .noneMatch(line -> line.contains(marker) || line.contains(directory.toString()));
    }

    // Harm: a client over stdio that can neither work on nor give up while one call waits.
    @Test
    void overStdioOthersAreAnsweredAndACancelEndsAPause() throws Exception {
        final Map<String, StandInDaemon.Method> methods =
                Map.of(
                        "McpMethods",
                        (parameters, replies) -> replies.last(StdioCommandTest.never(List.of())),
                        "List",
                        ANSWERS);
        final StandInDaemon first = standIn(methods);
        final Process process =
                new ProcessBuilder(
                                ProcessHandle.current().info().command().orElseThrow(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                Main.class.getName(),
                                "tasks",
                                "--daemon-socket",
                                first.socket().toString(),
                                "--limits",
                                SLOW_TRIES.line())
                        .redirectError(directory.resolve("err").toFile())
                        .start();
        try (OutputStream in = process.getOutputStream();
                BufferedReader out =
                        new BufferedReader(
                                new InputStreamReader(
                                        process.getInputStream(), StandardCharsets.UTF_8))) {
            write(in, request(1, "tools/call", Map.of("name", "List", "arguments", Map.of())));
            assertThat(out.readLine()).as("the first call").contains("\"id\":1");
            first.close();
            write(in, request(2, "tools/call", Map.of("name", "List", "arguments", Map.of())));
            until(
                    () -> read(directory.resolve("err")).contains("List: try 1 failed"),
                    "the second call waits");
            try (var back = standIn(methods)) {
                write(in, request(3, "tools/call", Map.of("name", "List", "arguments", Map.of())));
                assertThat(out.readLine())
                        .as("the third is answered while the second waits")
                        .contains("\"id\":3");
                write(
                        in,
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                + "\"params\":{\"requestId\":2}}");
                final long begun = System.nanoTime();
                in.close();

                assertThat(process.waitFor(5, TimeUnit.SECONDS))
                        .as("nothing waits after the cancel")
                        .isTrue();
                assertThat(Duration.ofNanos(System.nanoTime() - begun))
                        .as("the pause ended at once")
                        .isLessThan(Duration.ofSeconds(5));
                assertThat(back.calls).as("the cancelled call was never sent").hasSize(1);
            }
        } finally {
            process.destroyForcibly();
            first.close();
        }
    }

    // Harm: a file the client no longer wants handed to the task once porelod is back.
    @Test
    void aFileWhoseCallIsCancelledInAPauseIsNotHandedInLater() throws Exception {
        final SocketDaemon daemon;
        try (var described = new StandInDaemon(directory, StandInDaemon.signing(), Map.of())) {
            daemon = reached(described, SLOW_TRIES);
        }
        final Cancellation cancellation = new Cancellation();
        final Destination.Landing landing =
                new TaskFiles(daemon::ask).begin("a.txt", "https://example.org/a", cancellation);
        landing.write(new byte[] {1}, 0, 1);
        final CompletableFuture<String> handed =
                CompletableFuture.supplyAsync(() -> refused(landing::keep));
        until(
                () -> printed.stream().anyMatch(line -> line.startsWith("HandInFetched: try 1")),
                "the part waits");
        cancellation.cancel();

        assertThat(handed.get(5, TimeUnit.SECONDS)).as("ended at once").isNotEmpty();
        assertThat(printed).as("not tried again").hasSize(1);
    }

    // Harm: a check whether porelod is there that keeps a person or a script waiting.
    @Test
    void theCheckDoesNotTryAgain() {
        final SocketDaemon check =
                new SocketDaemon(directory.resolve("daemon.sock"), LimitFactors.DEFAULT);
        final long begun = System.nanoTime();

        refused(() -> check.describe(Lines.printed(System.err)));

        assertThat(Duration.ofNanos(System.nanoTime() - begun))
                .as("before a second try would have begun its longest pause")
                .isLessThan(Duration.ofSeconds(2));
    }

    // Harm: porelo-mcp not starting at all for a limits line that is allowed.
    @Test
    void everyAllowedPairOfFactorsMakesAGuard() {
        for (final String services : List.of("0.1", "1", "100")) {
            for (final String retries : List.of("0.1", "1", "100")) {
                final LimitFactors limits =
                        LimitFactors.parse("services=" + services + ",retries=" + retries);

                assertThat(DaemonGuard.trying("d", limits, (whole, outside) -> {}))
                        .as(limits.line())
                        .isNotNull();
            }
        }
    }

    private StandInDaemon standIn(Map<String, StandInDaemon.Method> methods) throws Exception {
        return new StandInDaemon(directory, StandInDaemon.document(), methods);
    }

    /** The daemon's description read, and the daemon gone since. */
    private SocketDaemon gone(LimitFactors limits) throws Exception {
        try (var described = standIn(Map.of())) {
            return reached(described, limits);
        }
    }

    private SocketDaemon reached(StandInDaemon daemon, LimitFactors limits) {
        final SocketDaemon reached =
                new SocketDaemon(
                        daemon.socket(),
                        limits,
                        Tracing.NONE,
                        (whole, outside) -> {
                            printed.add(whole);
                            exported.add(outside);
                        });
        reached.describe(Lines.printed(System.err));
        return reached;
    }

    private static Map<String, Object> tail(SocketDaemon daemon, Cancellation cancellation) {
        return daemon.stream("Tail", Map.of(), reply -> {}, cancellation);
    }

    private static void fail(SocketDaemon daemon, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(refused(() -> daemon.call("List", Map.of())))
                    .as("sent and broken off")
                    .contains("BROKEN_OFF");
        }
    }

    private static String refused(Runnable call) {
        final CallFailed failed = catchThrowableOfType(CallFailed.class, call::run);
        assertThat(failed).as("the call fails").isNotNull();
        return String.valueOf(failed.getMessage());
    }

    private static void write(OutputStream in, String message) throws Exception {
        in.write((message + "\n").getBytes(StandardCharsets.UTF_8));
        in.flush();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    private static void until(BooleanSupplier reached, String what) throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!reached.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(end);
            Thread.sleep(10);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
