package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Harm: a file arrives changed, in the wrong place, or takes the process's memory. */
@Timeout(60)
class TransfersTest {

    private static final String FROM = "https://github.com/user-attachments/assets/1";

    private static final Planner.Request REQUEST = new Planner.Request("GET", "/x", null);

    @TempDir Path place;

    private Path work;

    private Path home;

    private final FilePlanner planner = new FilePlanner();

    /** What the daemon was asked, and what it answers. */
    private final List<Map<String, Object>> parts = new ArrayList<>();

    @BeforeEach
    void folder() throws IOException {
        work = Files.createDirectory(place.resolve("work"));
        home = Files.createDirectory(place.resolve("home"));
    }

    /** Transfers for a test that carries no file. */
    static Transfers noFolder() {
        return Transfers.of(WorkingFolder.none("a test has none"), Duration.ofSeconds(1));
    }

    @Test
    void aFileOfTheFolderIsSentByteForByteWithItsLength() throws IOException {
        final byte[] bytes = random(3_000_000);
        Files.write(work.resolve("film.mp4"), bytes);

        person().attach(planner, REQUEST, "film.mp4", new Cancellation());

        assertThat(planner.length).isEqualTo(bytes.length);
        assertThat(planner.sent).isEqualTo(bytes);
    }

    @ParameterizedTest
    @CsvSource({
        "image/png, 89504E470D0A1A0A",
        "image/jpeg, FFD8FFE000104A46",
        "image/gif, 4749463837610100",
        "image/gif, 4749463839610100",
        "image/webp, 524946460000000057454250",
        "'IMAGE/PNG; q=1', 89504E470D0A1A0A"
    })
    void aSmallPictureIsShownAndNotWritten(String type, String start) throws IOException {
        final byte[] bytes = HexFormat.of().parseHex(start);
        planner.gives(type, (long) bytes.length, "attachment; filename=a.png", "");
        planner.bytes = bytes;

        final Map<String, Object> reply = fetch(person());

        assertThat(reply).containsEntry("name", "a.png").containsEntry("size", (long) bytes.length);
        assertThat(reply.get(Image.KEY))
                .isInstanceOfSatisfying(
                        Image.class,
                        image -> {
                            assertThat(image.contentType()).isIn(Image.TYPES);
                            assertThat(image.bytes()).isEqualTo(bytes);
                        });
        assertThat(names()).isEmpty();
    }

    // Harm: a stranger's file is taken as the project's own by an agent, a build or a test run.
    @ParameterizedTest
    @CsvSource({"CLAUDE.md", "AGENTS.md", "conftest.py", "test_x.py", "x_test.go"})
    void aFileInTheFolderNeverKeepsANameAToolLooksFor(String name) throws IOException {
        planner.gives("text/plain", null, "attachment; filename=" + name, "bytes");

        assertThat(fetch(person())).containsEntry("path", "attachments/_" + name);
        assertThat(names()).containsExactly("_" + name);
    }

    @Test
    void theLongestNameStillFitsTheFileSystem() throws IOException {
        planner.gives(
                "text/plain",
                null,
                "attachment; filename*=UTF-8''" + "%F0%A0%80%80".repeat(90) + ".txt",
                "bytes");

        assertThat(fetch(person()).get("path").toString()).endsWith(".txt");
        assertThat(names()).hasSize(1);
    }

    // Harm: an agent cannot tell that an old id gave it another file, or the signature in a
    // tracker's query reaches it.
    @ParameterizedTest
    @CsvSource({"''", "?sig=marker", "#marker", "#a?sig=marker"})
    void theAnswerNamesTheFilesAddressWithoutQueryAndFragment(String rest) throws IOException {
        final byte[] png = HexFormat.of().parseHex("89504E470D0A1A0A");
        for (final String type : List.of("image/png", "application/zip")) {
            planner.given =
                    new Planner.Given(
                            type, (long) png.length, "attachment; filename=a", FROM + rest);
            planner.bytes = png;

            final Map<String, Object> reply = fetch(person());

            assertThat(reply).as("a %s", type).containsEntry("url", FROM);
            assertThat(reply.toString()).doesNotContain("marker");
        }
    }

    // Harm: a picture the model's API refuses stays in the conversation and fails every later turn.
    @ParameterizedTest
    @CsvSource({"image/png", "image/jpeg", "image/gif", "image/webp"})
    void aPictureThatDoesNotBeginAsItsTypeSaysIsWritten(String type) throws IOException {
        for (final String content : List.of("", "RIFF", "RIFFsizeWAVE", "<svg/> and more")) {
            planner.gives(type, (long) content.length(), "attachment; filename=a.png", content);

            assertThat(fetch(person()))
                    .containsEntry("path", "attachments/_a.png")
                    .containsEntry("size", (long) content.length())
                    .doesNotContainKey(Image.KEY);
            assertThat(attachments().resolve("_a.png")).hasContent(content);
            Files.delete(attachments().resolve("_a.png"));

            assertThat(fetch(task())).containsEntry("path", "/porelo/files/a.png");
            assertThat(parts.getLast()).containsEntry("from", FROM);
        }
    }

    @ParameterizedTest
    @CsvSource({"image/svg+xml, 5", "image/png, 5000001", "image/png,", "text/html, 5"})
    void anyOtherFileIsWrittenIntoTheFolder(String type, Long length) throws IOException {
        planner.gives(type, length, "attachment; filename=\"a b.x\"", "bytes");

        final Map<String, Object> reply = fetch(person());

        assertThat(reply)
                .containsEntry("path", "attachments/_a_b.x")
                .containsEntry("contentType", type)
                .containsEntry("size", 5L)
                .doesNotContainKey(Image.KEY);
        assertThat(attachments().resolve("_a_b.x")).hasContent("bytes");
        assertThat(names()).containsExactly("_a_b.x");
    }

    @Test
    void aFetchThatBreaksOffOrIsTooLargeLeavesNothing() throws IOException {
        planner.gives("application/zip", null, null, "bytes");
        planner.breaks = true;
        assertThat(catchThrowableOfType(Planner.Unavailable.class, () -> fetch(person())))
                .isNotNull();

        planner.breaks = false;
        planner.gives("application/zip", null, null, "");
        planner.bytes = new byte[(int) WorkingFolder.MOST + 1];
        assertThat(catchThrowableOfType(CallFailed.class, () -> fetch(person())).refusal())
                .isEqualTo(WorkingFolder.FILE_REFUSED);
        assertThat(catchThrowableOfType(CallFailed.class, () -> fetch(task())).refusal())
                .isEqualTo(WorkingFolder.FILE_REFUSED);

        assertThat(names()).isEmpty();
        assertThat(parts).isEmpty();
    }

    // Harm: a file the client no longer wants appears all the same.
    @Test
    void aFetchCancelledWhileItRunsKeepsNoFile() throws IOException {
        planner.gives("application/zip", null, "attachment; filename=a.zip", "bytes");
        for (final Transfers transfers : List.of(person(), task())) {
            final Cancellation cancellation = new Cancellation();
            planner.meanwhile = cancellation::cancel;

            assertThat(
                            catchThrowableOfType(
                                    CallFailed.class,
                                    () -> transfers.fetch(planner, REQUEST, cancellation)))
                    .hasMessageContaining("cancelled");
        }
        assertThat(names()).isEmpty();
        assertThat(parts).isEmpty();
    }

    // Harm: a task's agent is told a path of the person's machine.
    @Test
    void aBrokenHandInNamesNoPathOfTheMachine() {
        planner.gives("application/zip", null, "attachment; filename=a.zip", "bytes");
        final TaskFiles.Asking broken =
                (method, part, cancellation) -> {
                    throw new CallFailed("The daemon at /run/user/1000/x.sock gave no answer");
                };

        assertThat(
                        catchThrowableOfType(
                                CallFailed.class,
                                () ->
                                        fetch(
                                                Transfers.of(
                                                        new TaskFiles(broken),
                                                        Duration.ofSeconds(5)))))
                .hasMessageNotContaining("/run/")
                .hasMessageContaining("may not have reached the task");
    }

    @Test
    void aRefusalOfThePlannersIsItsAnswerAndMakesNoFile() throws IOException {
        planner.status = 404;

        final Transfers.Fetched fetched = person().fetch(planner, REQUEST, new Cancellation());

        assertThat(fetched.answer().status()).isEqualTo(404);
        assertThat(fetched.reply()).isEmpty();
        assertThat(names()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"25000000, 12", "2097152, 1", "2097153, 2"})
    void aTasksFileIsHandedInWholeInPartsWithItsAddress(int size, int count) throws Exception {
        planner.gives("video/mp4", (long) size, "attachment; filename=film.mp4", "");
        planner.bytes = random(size);

        final Map<String, Object> reply = fetch(task());

        assertThat(reply)
                .containsEntry("path", "/porelo/files/film.mp4")
                .containsEntry("size", (long) size);
        assertThat(parts).hasSize(count);
        final byte[] whole = new byte[size];
        int offset = 0;
        for (final Map<String, Object> part : parts) {
            assertThat(part)
                    .containsEntry("name", "film.mp4")
                    .containsEntry("bytes", size)
                    .containsEntry("from", FROM)
                    .containsEntry("offset", offset)
                    .containsEntry(
                            "sha256",
                            HexFormat.of()
                                    .formatHex(
                                            MessageDigest.getInstance("SHA-256")
                                                    .digest(planner.bytes)));
            final byte[] bytes = Base64.getDecoder().decode((String) part.get("part"));
            assertThat(bytes.length).isLessThanOrEqualTo(TaskFiles.PART);
            System.arraycopy(bytes, 0, whole, offset, bytes.length);
            offset += bytes.length;
        }
        assertThat(whole).isEqualTo(planner.bytes);
        assertThat(names()).as("nothing on the host").isEmpty();
    }

    // Harm: two files fetched at once refuse each other, since the daemon takes one at a time.
    @Test
    void twoFilesFetchedAtOnceAreHandedInOneAfterTheOther() throws Exception {
        final List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
        final TaskFiles.Asking slow =
                (method, part, cancellation) -> {
                    order.add((String) part.get("name"));
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return taken(part);
                };
        final Transfers transfers = Transfers.of(new TaskFiles(slow), Duration.ofSeconds(20));
        final List<Thread> running = new ArrayList<>();
        for (final String name : List.of("a.zip", "b.zip")) {
            final FilePlanner own = new FilePlanner();
            own.gives("application/zip", null, "attachment; filename=" + name, "");
            own.bytes = random(3 * TaskFiles.PART);
            running.add(
                    Thread.ofVirtual()
                            .start(() -> transfers.fetch(own, REQUEST, new Cancellation())));
        }
        for (final Thread each : running) {
            each.join();
        }

        assertThat(order).hasSize(6);
        assertThat(order.subList(0, 3)).as("one whole file first").containsOnly(order.getFirst());
        assertThat(order.subList(3, 6)).as("then the other").containsOnly(order.getLast());
    }

    // Harm: a file that broke off once can never be fetched again while the daemon holds its part.
    @Test
    void aHandInThatBrokeOffBeforeGoesOnWhereTheDaemonIsButOnlyOnce() {
        planner.gives("application/zip", null, "attachment; filename=a.zip", "");
        planner.bytes = random(3 * TaskFiles.PART);
        final AtomicInteger refusals = new AtomicInteger();
        final TaskFiles.Asking resuming =
                (method, part, cancellation) -> {
                    parts.add(part);
                    if (refusals.getAndIncrement() == 0) {
                        throw outOfOrder(TaskFiles.PART);
                    }
                    return taken(part);
                };

        fetch(Transfers.of(new TaskFiles(resuming), Duration.ofSeconds(5)));

        assertThat(parts)
                .extracting(part -> part.get("offset"))
                .containsExactly(0, TaskFiles.PART, 2 * TaskFiles.PART);

        parts.clear();
        final TaskFiles.Asking never =
                (method, part, cancellation) -> {
                    parts.add(part);
                    throw outOfOrder(TaskFiles.PART);
                };
        assertThat(
                        catchThrowableOfType(
                                        CallFailed.class,
                                        () ->
                                                fetch(
                                                        Transfers.of(
                                                                new TaskFiles(never),
                                                                Duration.ofSeconds(5))))
                                .refusal())
                .isEqualTo("PartOutOfOrder");
        assertThat(parts).hasSize(2);
    }

    @Test
    void aRefusalOfTheDaemonsReachesTheAgentAndNoOtherNameIsTried() {
        planner.gives("application/zip", null, "attachment; filename=a.zip", "bytes");
        final TaskFiles.Asking refusing =
                (method, part, cancellation) -> {
                    parts.add(part);
                    throw new CallFailed("FileNameRefused", Map.of("name", "a.zip"));
                };

        assertThat(
                        catchThrowableOfType(
                                        CallFailed.class,
                                        () ->
                                                fetch(
                                                        Transfers.of(
                                                                new TaskFiles(refusing),
                                                                Duration.ofSeconds(5))))
                                .refusal())
                .isEqualTo("FileNameRefused");
        assertThat(parts).hasSize(1);
    }

    @Test
    void aThirdTransferWaitsAndIsRefusedOrCancelledUnsent() throws Exception {
        Files.writeString(work.resolve("a.txt"), "a");
        planner.hold = new CountDownLatch(1);
        planner.under = new CountDownLatch(Transfers.AT_ONCE);
        final Transfers transfers =
                Transfers.of(WorkingFolder.of(work, List.of(home)), Duration.ofMillis(500));
        final List<Thread> running = new ArrayList<>();
        for (int i = 0; i < Transfers.AT_ONCE; i++) {
            running.add(
                    Thread.ofVirtual()
                            .start(
                                    () ->
                                            transfers.attach(
                                                    planner,
                                                    REQUEST,
                                                    "a.txt",
                                                    new Cancellation())));
        }
        assertThat(planner.under.await(20, TimeUnit.SECONDS)).as("two are under way").isTrue();

        assertThat(
                        catchThrowableOfType(
                                CallFailed.class,
                                () ->
                                        transfers.attach(
                                                planner, REQUEST, "a.txt", new Cancellation())))
                .hasMessageContaining("nothing was sent");
        final Cancellation cancelled = new Cancellation();
        cancelled.cancel();
        assertThat(
                        catchThrowableOfType(
                                CallFailed.class,
                                () -> transfers.attach(planner, REQUEST, "a.txt", cancelled)))
                .hasMessageContaining("cancelled");
        assertThat(planner.calls).as("only the two were sent").hasValue(Transfers.AT_ONCE);

        planner.hold.countDown();
        for (final Thread each : running) {
            each.join();
        }
        transfers.attach(planner, REQUEST, "a.txt", new Cancellation());
        assertThat(planner.calls).as("room again").hasValue(Transfers.AT_ONCE + 1);
    }

    private Transfers person() {
        return Transfers.of(WorkingFolder.of(work, List.of(home)), Duration.ofSeconds(5));
    }

    private Transfers task() {
        return Transfers.of(
                new TaskFiles(
                        (method, part, cancellation) -> {
                            assertThat(method).isEqualTo("HandInFetched");
                            parts.add(part);
                            return taken(part);
                        }),
                Duration.ofSeconds(5));
    }

    private static Map<String, Object> taken(Map<String, Object> part) {
        final int received =
                (int) part.get("offset")
                        + Base64.getDecoder().decode((String) part.get("part")).length;
        return received == (int) part.get("bytes")
                ? Map.of("received", received, "file", Map.of("name", part.get("name")))
                : Map.of("received", received);
    }

    private static CallFailed outOfOrder(int received) {
        return new CallFailed("PartOutOfOrder", Map.of("name", "a.zip", "received", received));
    }

    private Map<String, Object> fetch(Transfers transfers) {
        return transfers.fetch(planner, REQUEST, new Cancellation()).reply();
    }

    private static byte[] random(int size) {
        final byte[] bytes = new byte[size];
        new Random(7).nextBytes(bytes);
        return bytes;
    }

    private Path attachments() {
        return work.resolve(WorkingFolder.ATTACHMENTS);
    }

    /** What was fetched into the folder. */
    private List<String> names() throws IOException {
        if (!Files.exists(attachments())) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(attachments())) {
            return files.map(each -> each.getFileName().toString()).sorted().toList();
        }
    }

    /** A planner that takes and gives one file. */
    private static final class FilePlanner implements Planner {

        private final AtomicInteger calls = new AtomicInteger();

        private byte[] sent = new byte[0];

        private long length = -1;

        private Given given = new Given("", null, null, FROM);

        private byte[] bytes = new byte[0];

        private int status = 200;

        private boolean breaks;

        private Runnable meanwhile = () -> {};

        private CountDownLatch hold = new CountDownLatch(0);

        private CountDownLatch under = new CountDownLatch(0);

        void gives(String type, Long size, String disposition, String content) {
            given = new Given(type, size, disposition, FROM);
            bytes = content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String openApi(Cancellation cancellation) {
            throw new UnsupportedOperationException("no description is asked");
        }

        @Override
        public Answer call(Request request, Cancellation cancellation) {
            throw new UnsupportedOperationException("only files go here");
        }

        @Override
        public Answer attach(
                Request request, long size, InputStream content, Cancellation cancellation) {
            calls.incrementAndGet();
            length = size;
            try {
                sent = content.readAllBytes();
                under.countDown();
                hold.await();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return new Answer(200, "application/json", "{}", null);
        }

        @Override
        public Answer fetch(Request request, long most, Sink sink, Cancellation cancellation) {
            if (status == 200) {
                try {
                    final OutputStream out = sink.into(given);
                    for (int at = 0; at < bytes.length; at += 65536) {
                        out.write(bytes, at, Math.min(65536, bytes.length - at));
                    }
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
                meanwhile.run();
                if (breaks) {
                    throw new Unavailable(Reason.NO_ANSWER, "broke off", null);
                }
            }
            return new Answer(status, "", "", null);
        }
    }
}
