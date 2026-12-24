package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Harm: a key of the person's is sent to the forge, or a file of theirs is overwritten. */
@Timeout(60)
class WorkingFolderTest {

    private static final String MARKER = "marker of a file outside";

    @TempDir Path place;

    private Path work;

    private Path outside;

    private WorkingFolder folder;

    @BeforeEach
    void makeAFolderBesideAFileOutside() throws IOException {
        work = Files.createDirectory(place.resolve("work"));
        outside = Files.writeString(place.resolve("outside.txt"), MARKER);
        folder = WorkingFolder.of(work, List.of(Files.createDirectory(place.resolve("home"))));
    }

    @Test
    void aLinkInsideTheFolderToAFileOutsideIsRefused() throws IOException {
        Files.createSymbolicLink(work.resolve("picture.png"), outside);

        refused("picture.png");
    }

    @Test
    void aLinkAsAParentIsRefusedAlsoWhenItStaysInside() throws IOException {
        Files.writeString(Files.createDirectory(work.resolve("real")).resolve("a.txt"), "a");
        Files.createSymbolicLink(work.resolve("inside"), Path.of("real"));
        Files.createSymbolicLink(work.resolve("above"), place);

        refused("inside/a.txt");
        refused("above/outside.txt");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "/etc/hostname",
                "/workspace/x",
                "..",
                ".",
                "../outside.txt",
                "sub/../../outside.txt",
                "./a.txt",
                ".hidden",
                "sub/.hidden/a.txt",
                "sub//a.txt",
                "a.txt/",
                "a\u0000.txt",
                "a\n.txt"
            })
    void aPathThatIsNoPlainRelativeOneIsRefused(String path) throws IOException {
        Files.writeString(work.resolve("a.txt"), "a");
        Files.writeString(work.resolve(".hidden"), "a");

        refused(path);
    }

    @Test
    void whatIsNoSingleRegularFileIsRefusedAtOnce() throws Exception {
        Files.createLink(work.resolve("second-name.txt"), outside);
        Files.createDirectory(work.resolve("folder"));
        final Process fifo = new ProcessBuilder("mkfifo", work.resolve("fifo").toString()).start();
        assertThat(fifo.waitFor()).as("mkfifo").isZero();

        refused("second-name.txt");
        refused("folder");
        refused("missing.txt");
        // Opening a FIFO nobody writes to would wait for a writer.
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(10), () -> refused("fifo"));
    }

    @Test
    void aFileOfTheMostBytesIsReadAndOneMoreIsRefused() throws IOException {
        sized("most.bin", WorkingFolder.MOST);
        sized("more.bin", WorkingFolder.MOST + 1);

        try (WorkingFolder.Opened opened = folder.open("most.bin")) {
            assertThat(opened.length()).as("its length").isEqualTo(WorkingFolder.MOST);
            assertThat(opened.content().transferTo(java.io.OutputStream.nullOutputStream()))
                    .as("the bytes read")
                    .isEqualTo(WorkingFolder.MOST);
        }
        refused("more.bin");
    }

    // Harm: the agent is told the planner may hold a file that was cut on its way.
    @Test
    void aFileCutWhileItIsReadIsRefusedByName() throws IOException {
        sized("log.txt", 100);
        try (WorkingFolder.Opened opened = folder.open("log.txt")) {
            sized("log.txt", 10);

            final CallFailed ex =
                    catchThrowableOfType(CallFailed.class, () -> opened.content().readAllBytes());

            assertThat(ex).as("reading on after the cut").isNotNull();
            assertThat(ex.parameters())
                    .isEqualTo(
                            Map.of(
                                    "file",
                                    "log.txt",
                                    "why",
                                    "it became shorter while it was sent"));
        }
    }

    // Harm: a folder of the person's mounted into the project is read by the agent.
    @Test
    void aFileBehindAMountInTheFolderIsRefused() throws IOException {
        final Path mounted = Path.of("/dev/shm");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.isDirectory(mounted)
                        && !Files.getFileStore(mounted).equals(Files.getFileStore(Path.of("/dev"))),
                "/dev/shm is no mount of its own here");
        final Path file = Files.createTempFile(mounted, "porelo-mcp-test", ".txt");
        try {
            folder = WorkingFolder.of(Path.of("/dev"), List.of(place));

            refused("shm/" + file.getFileName());
        } finally {
            Files.delete(file);
        }
    }

    @Test
    void aFileExchangedForALinkAfterItsCheckIsStillTheOneChecked() throws IOException {
        Files.createDirectory(work.resolve("sub"));
        Files.writeString(work.resolve("sub/a.txt"), "its own");

        try (WorkingFolder.Opened opened = folder.open("sub/a.txt")) {
            Files.delete(work.resolve("sub/a.txt"));
            Files.createSymbolicLink(work.resolve("sub/a.txt"), outside);

            assertThat(new String(opened.content().readAllBytes(), StandardCharsets.UTF_8))
                    .as("what is read")
                    .isEqualTo("its own");
        }
    }

    @Test
    void aFolderExchangedForALinkWhileItRunsLeadsNowhereElse() throws IOException {
        Files.writeString(work.resolve("outside.txt"), "its own");
        Files.move(work, place.resolve("moved"));
        Files.createSymbolicLink(work, place);

        try (WorkingFolder.Opened opened = folder.open("outside.txt")) {
            assertThat(new String(opened.content().readAllBytes(), StandardCharsets.UTF_8))
                    .as("what is read")
                    .isEqualTo("its own");
        }
    }

    @Test
    void aWholeNewFileGetsItsNameAndNothingElseIsLeft() throws IOException {
        try (WorkingFolder.Put put = folder.put("new.txt")) {
            put.write("content".getBytes(StandardCharsets.UTF_8));
            assertThat(attachments().resolve("new.txt")).as("before it is whole").doesNotExist();
            assertThat(put.keep()).as("its path").isEqualTo("attachments/new.txt");
        }

        assertThat(attachments().resolve("new.txt")).hasContent("content");
        assertThat(names(work)).as("the folder").containsExactly("attachments");
        assertThat(names(attachments())).as("the subfolder").containsExactly("new.txt");
        try (WorkingFolder.Opened opened = folder.open("attachments/new.txt")) {
            assertThat(opened.length()).as("it can be attached from there").isEqualTo(7);
        }
    }

    @Test
    void anExistingNameIsNeverReplacedNorALinkThereFollowed() throws IOException {
        Files.createDirectory(attachments());
        Files.writeString(attachments().resolve("there.txt"), "the person's");
        Files.createSymbolicLink(attachments().resolve("link.txt"), outside);
        Files.createSymbolicLink(
                attachments().resolve("dangling.txt"), place.resolve("not-there.txt"));

        for (final String name : List.of("there.txt", "link.txt", "dangling.txt")) {
            try (WorkingFolder.Put put = folder.put(name)) {
                put.write('x');
                assertThat(catchThrowableOfType(CallFailed.class, put::keep).refusal())
                        .as("keeping %s", name)
                        .isEqualTo(WorkingFolder.FILE_EXISTS);
            }
        }

        assertThat(attachments().resolve("there.txt")).hasContent("the person's");
        assertThat(outside).hasContent(MARKER);
        assertThat(place.resolve("not-there.txt")).doesNotExist();
        assertThat(names(attachments()))
                .as("the subfolder")
                .containsExactly("dangling.txt", "link.txt", "there.txt");
    }

    @Test
    void aFileThatBreaksOffOrGrowsTooLargeLeavesNothing() throws IOException {
        try (WorkingFolder.Put put = folder.put("broken.bin")) {
            put.write(1);
        }
        try (WorkingFolder.Put put = folder.put("large.bin")) {
            final byte[] piece = new byte[1_000_000];
            for (int i = 0; i < WorkingFolder.MOST / piece.length; i++) {
                put.write(piece);
            }
            assertThatExceptionOfType(CallFailed.class).isThrownBy(() -> put.write(1));
        }

        assertThat(names(attachments())).as("the subfolder").isEmpty();
    }

    // Harm: a stranger's file lands wherever a link of the project leads.
    @ParameterizedTest
    @ValueSource(strings = {"link outside", "link inside", "dangling link", "file"})
    void attachmentsThatIsNoFolderOfItsOwnIsRefused(String kind) throws IOException {
        final Path elsewhere =
                Files.createDirectory(
                        (kind.equals("link inside") ? work : place).resolve("elsewhere"));
        switch (kind) {
            case "file" -> Files.writeString(attachments(), "the person's");
            case "dangling link" ->
                    Files.createSymbolicLink(attachments(), place.resolve("not-there"));
            default -> Files.createSymbolicLink(attachments(), elsewhere);
        }

        final CallFailed ex =
                catchThrowableOfType(CallFailed.class, () -> folder.put("new.txt").close());

        assertThat(ex).as("putting a file").isNotNull();
        assertThat(ex.refusal()).isEqualTo(WorkingFolder.FILE_REFUSED);
        assertThat(ex.parameters().get("why").toString()).doesNotContain(place.toString());
        assertThat(names(elsewhere)).as("where the link leads").isEmpty();
        assertThat(place.resolve("not-there")).doesNotExist();
    }

    @Test
    void aNewFileLiesInTheSubfolderItself() throws IOException {
        Files.createSymbolicLink(Files.createDirectory(attachments()).resolve("up"), place);

        for (final String name : List.of("up/new.txt", "../new.txt", "/new.txt", ".new", "")) {
            assertThat(catchThrowableOfType(CallFailed.class, () -> folder.put(name)).refusal())
                    .as("putting '%s'", name)
                    .isEqualTo(WorkingFolder.FILE_REFUSED);
        }
        assertThat(place.resolve("new.txt")).doesNotExist();
        assertThat(work.resolve("new.txt")).doesNotExist();
    }

    @Test
    void theRootTheHomeFolderAndOneAboveItAreNoWorkingFolder() throws IOException {
        Files.writeString(work.resolve("a.txt"), "a");
        final Path home = Files.createDirectory(work.resolve("me"));
        final Path linked = Files.createSymbolicLink(place.resolve("linked-home"), work);

        for (final WorkingFolder refusing :
                List.of(
                        WorkingFolder.of(Path.of("/"), List.of(home)),
                        WorkingFolder.of(work, List.of(work)),
                        WorkingFolder.of(work, List.of(home)),
                        WorkingFolder.of(work, List.of(linked)),
                        WorkingFolder.of(work, List.of(place.resolve("home"), work)),
                        WorkingFolder.of(work, List.of(place.resolve("not-there"))))) {
            assertThat(catchThrowableOfType(CallFailed.class, () -> refusing.open("a.txt")))
                    .as("opening a file there")
                    .isNotNull();
            assertThat(catchThrowableOfType(CallFailed.class, () -> refusing.put("b.txt")))
                    .as("putting a file there")
                    .isNotNull();
        }
    }

    private void refused(String path) {
        final CallFailed ex = catchThrowableOfType(CallFailed.class, () -> folder.open(path));
        assertThat(ex).as("opening '%s'", path).isNotNull();
        assertThat(ex.refusal()).as("the refusal").isEqualTo(WorkingFolder.FILE_REFUSED);
        final Map<String, Object> parameters = ex.parameters();
        assertThat(parameters).as("its parameters").containsOnlyKeys("file", "why");
        assertThat(parameters).as("the agent's own path").containsEntry("file", path);
        assertThat(parameters.get("why").toString())
                .as("fixed words")
                .doesNotContain(place.toString(), MARKER, "errno");
    }

    private void sized(String name, long bytes) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(work.resolve(name).toFile(), "rw")) {
            file.setLength(bytes);
        }
    }

    private Path attachments() {
        return work.resolve(WorkingFolder.ATTACHMENTS);
    }

    private static List<String> names(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(each -> each.getFileName().toString()).sorted().toList();
        }
    }
}
