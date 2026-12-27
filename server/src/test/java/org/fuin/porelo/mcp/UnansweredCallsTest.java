package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** A call the daemon does not answer is refused in time, and one it works on is not cut off. */
@Timeout(30)
class UnansweredCallsTest {

    /** 3 seconds for a call, 6 for one that runs a program. */
    private static final LimitFactors SHORT = LimitFactors.parse("services=0.1,machines=0.1");

    /** The calls that run podman or git, or keep a task's picture. */
    private static final List<String> WORKING =
            List.of("Stop", "Show", "WorkHeld", "Pending", "Review", "ReviewPage");

    /** A streaming call the contract may gain, which nothing here knows by its name. */
    private static final String LATER =
            """
            "paths":{"/Later/Follow":{"post":{
            "operationId":"Follow","x-mcp":true,
            "description":"Follows.",
            "requestBody":{"required":true,"content":{"application/json":
            {"schema":{"type":"object"}}}},
            "responses":{"200":{"description":"OK","content":
            {"application/json":{"schema":{"type":"object"}},
            "text/event-stream":{"schema":{"type":"object"}}}}}}},""";

    @TempDir Path directory;

    // Harm: a task's run spends its time waiting for a porelod that hangs, whatever tool it calls,
    // or an agent waits for a start nobody began.
    @Test
    void everyReleasedToolIsRefusedInTimeAskedOnceOrAsAStream() throws Exception {
        final String document = StandInDaemon.document();
        final List<String> names = StandInDaemon.meantIn(document);
        final SocketDaemon daemon;
        try (var described = new StandInDaemon(directory, document, Map.of())) {
            daemon = described.reached(SHORT);
        }
        final Map<String, Duration> took = new ConcurrentHashMap<>();
        final Map<String, String> words = new ConcurrentHashMap<>();
        // The same path: a daemon that took its calls until now and answers none any more.
        try (var hung = HttpStandIn.at(directory.resolve("daemon.sock"))) {
            hung.otherwise((received, answering) -> answering.nothing());
            final List<Thread> calling = new ArrayList<>();
            for (final String name : names) {
                calling.add(
                        refused(name + " once", took, words, () -> daemon.call(name, Map.of())));
                calling.add(
                        refused(
                                name + " streamed",
                                took,
                                words,
                                () ->
                                        daemon.stream(
                                                name, Map.of(), reply -> {}, new Cancellation())));
            }
            for (final Thread each : calling) {
                each.join(Duration.ofSeconds(20));
            }

            assertThat(names).as("the released tools").contains("Start", "Tail").contains("List");
            assertThat(words).as("each call was refused").hasSize(2 * names.size());
            assertThat(hung.received())
                    .as("Start is never sent to a daemon that answers nothing")
                    .noneMatch(received -> received.target().endsWith("/Start"));
        }
        words.forEach(
                (call, said) -> {
                    final String name = call.substring(0, call.indexOf(' '));
                    final int seconds = WORKING.contains(name) ? 6 : 3;
                    assertThat(said)
                            .as(call)
                            .contains("porelod did not answer within " + seconds + " seconds")
                            .contains("daemon.sock")
                            .contains(name.equals("Start") ? "not sent" : "may have run");
                    assertThat(took.get(call))
                            .as("%s waits its limit", call)
                            .isGreaterThan(Duration.ofMillis(seconds * 1_000L - 100));
                });
    }

    // Harm: a call held for good by a porelod so stuck that it takes no connection any more.
    @Test
    void aDaemonThatTakesNoConnectionIsRefusedInTimeAndNothingWasSent() throws Exception {
        final SocketDaemon daemon;
        try (var described = new StandInDaemon(directory, StandInDaemon.document(), Map.of())) {
            daemon = described.reached(SHORT);
        }
        final UnixDomainSocketAddress at =
                UnixDomainSocketAddress.of(directory.resolve("daemon.sock"));
        final List<SocketChannel> waiting = new ArrayList<>();
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(at, 1);
            fill(at, waiting);
            for (final String name : List.of("List", "Tail", "Start")) {
                final CallFailed failed =
                        catchThrowableOfType(
                                CallFailed.class,
                                () ->
                                        daemon.stream(
                                                name, Map.of(), reply -> {}, new Cancellation()));

                assertThat(failed).as("%s is refused", name).isNotNull();
                assertThat(failed.getMessage())
                        .as(name)
                        .contains("porelod did not answer within 3 seconds")
                        .contains("not sent");
            }
        } finally {
            for (final SocketChannel each : waiting) {
                each.close();
            }
        }
    }

    /** Connects until the server's backlog takes no more. */
    private static void fill(UnixDomainSocketAddress at, List<SocketChannel> waiting)
            throws IOException {
        for (int i = 0; i < 16; i++) {
            final SocketChannel each = SocketChannel.open(StandardProtocolFamily.UNIX);
            waiting.add(each);
            each.configureBlocking(false);
            try {
                if (!each.connect(at)) {
                    return;
                }
            } catch (IOException full) {
                return;
            }
        }
        throw new IllegalStateException("The backlog took every connection");
    }

    // Harm: a finished start reported as failed, and started again.
    @Test
    void aStartThatTakesLongerThanTheLimitIsAnswered() throws Exception {
        try (var daemon =
                new StandInDaemon(
                        directory,
                        StandInDaemon.document(),
                        Map.of(
                                "Start",
                                (parameters, replies) -> {
                                    pause(4_000);
                                    replies.last(Map.of("task", "t-2"));
                                }))) {
            final SocketDaemon reached = daemon.reached(SHORT);

            assertThat(reached.call("Start", Map.of())).isEqualTo(Map.of("task", "t-2"));
            assertThat(reached.stream("Start", Map.of(), reply -> {}, new Cancellation()))
                    .as("asked for as a stream too")
                    .isEqualTo(Map.of("task", "t-2"));
        }
    }

    // Harm: following a quiet log breaks, or a streaming tool added later is cut off.
    @Test
    void aStreamMayBeQuietForLongerThanTheLimitAfterItsFirstAnswer() throws Exception {
        final StandInDaemon.Method quiet =
                (parameters, replies) -> {
                    replies.more(Map.of("line", "one"));
                    pause(4_000);
                    replies.last(Map.of("line", "two"));
                };
        final String document =
                StandInDaemon.document().replaceFirst("\"paths\":\\{", LATER.replace("$", "\\$"));
        try (var daemon =
                new StandInDaemon(directory, document, Map.of("Tail", quiet, "Follow", quiet))) {
            final SocketDaemon reached = daemon.reached(SHORT);
            for (final String name : List.of("Tail", "Follow")) {
                final List<Map<String, Object>> got = new CopyOnWriteArrayList<>();

                reached.stream(name, Map.of(), got::add, new Cancellation());

                assertThat(got)
                        .as("%s goes on to its end", name)
                        .containsExactly(Map.of("line", "one"), Map.of("line", "two"));
            }
        }
    }

    private static Thread refused(
            String call, Map<String, Duration> took, Map<String, String> words, Runnable calls) {
        return Thread.ofPlatform()
                .daemon()
                .start(
                        () -> {
                            final long begun = System.nanoTime();
                            try {
                                calls.run();
                            } catch (CallFailed ex) {
                                took.put(call, Duration.ofNanos(System.nanoTime() - begun));
                                words.put(call, String.valueOf(ex.getMessage()));
                            }
                        });
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
