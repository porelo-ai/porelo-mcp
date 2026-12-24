package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.http.HttpClient.Header;

/**
 * What a person's agent does with files over stdio, played against {@code porelo-mcp planner} as
 * the classes and as the native executable start it.
 */
final class PersonFiles {

    static final String FROM = "https://github.com/user-attachments/assets/1";

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private final List<String> command;

    private final Path place;

    private final Path work;

    /**
     * Plays with a command.
     *
     * @param command How {@code porelo-mcp planner} is started.
     * @param place A folder of the test's own.
     */
    PersonFiles(List<String> command, Path place) throws IOException {
        this.command = command;
        this.place = place;
        this.work = Files.createDirectory(place.resolve("work"));
    }

    /** Files of the folder reach the planner byte for byte, one of the most bytes among them. */
    void attaches() throws Exception {
        final Map<String, byte[]> files =
                Map.of(
                        "a.png", bytes(70),
                        "film.mp4", bytes((int) WorkingFolder.MOST));
        try (StandInPlanner planner = planner()) {
            for (final Map.Entry<String, byte[]> each : files.entrySet()) {
                Files.write(work.resolve(each.getKey()), each.getValue());

                final Map<?, ?> answer = call(planner, "plantedTake", each.getKey());

                assertThat(answer.get("isError"))
                        .as("%s: %s", each.getKey(), answer)
                        .isEqualTo(false);
                assertThat(planner.files)
                        .filteredOn(sent -> sent.getKey().startsWith("planner POST"))
                        .last()
                        .satisfies(
                                sent ->
                                        assertThat(sent.getValue())
                                                .as("the bytes of %s", each.getKey())
                                                .isEqualTo(each.getValue()));
            }
        }
    }

    /** The planner's refusal of a type reaches the agent by its name, with the types taken. */
    void learnsWhichTypesAreTaken() throws Exception {
        Files.write(work.resolve("a.zip"), bytes(100));
        try (StandInPlanner planner = planner()) {
            planner.status = 415;
            planner.body =
                    "{\"title\":\"AttachmentTypeRefused\",\"parameters\":{\"allowed\":[\"image/png\"]}}";

            final Map<?, ?> answer = call(planner, "plantedTake", "a.zip");

            assertThat(answer.get("isError")).isEqualTo(true);
            assertThat(answer.get("structuredContent").toString())
                    .contains("AttachmentTypeRefused")
                    .contains("image/png");
        }
    }

    /** Nothing but a plain file of the folder is sent, and no path of the machine is told. */
    void isRefusedWhatIsNoFileOfTheFolder() throws Exception {
        final Path outside = Files.writeString(place.resolve("outside.txt"), "marker");
        // Files of one name each, so that only the link stands in the way.
        final Path linked = Files.writeString(place.resolve("linked.txt"), "marker");
        Files.createSymbolicLink(work.resolve("link.txt"), linked);
        Files.createSymbolicLink(work.resolve("up"), place);
        Files.createLink(work.resolve("second.txt"), outside);
        Files.writeString(work.resolve(".hidden"), "marker");
        assertThat(new ProcessBuilder("mkfifo", work.resolve("fifo").toString()).start().waitFor())
                .as("mkfifo")
                .isZero();
        final List<String> paths =
                List.of(
                        outside.toString(),
                        "../outside.txt",
                        "link.txt",
                        "up/linked.txt",
                        "second.txt",
                        ".hidden",
                        "fifo",
                        "up",
                        "missing.txt");
        try (StandInPlanner planner = planner()) {
            for (final Map<?, ?> answer : calls(planner, work, "plantedTake", paths)) {
                assertThat(answer.get("isError")).as("refused: %s", answer).isEqualTo(true);
                final Map<?, ?> content = (Map<?, ?>) answer.get("structuredContent");
                assertThat(content.get("error")).isEqualTo(WorkingFolder.FILE_REFUSED);
                assertThat(((Map<?, ?>) content.get("parameters")).get("why").toString())
                        .doesNotContain(place.toString());
            }
            assertThat(planner.seen).noneMatch(line -> line.startsWith("planner POST"));
        }
    }

    /** A small picture is shown; any other file, one of the most bytes too, lies in the folder. */
    void fetches() throws Exception {
        try (StandInPlanner planner = planner()) {
            final byte[] picture = picture(70);
            gives(planner, picture, "image/png", "a.png");
            final Map<?, ?> shown = call(planner, "plantedGive", null);
            final Map<?, ?> image =
                    ((List<?>) shown.get("content"))
                            .stream()
                                    .map(each -> (Map<?, ?>) each)
                                    .filter(each -> "image".equals(each.get("type")))
                                    .findFirst()
                                    .orElseThrow(() -> new AssertionError("no image: " + shown));
            assertThat(shown.toString()).as("its address").contains(FROM);
            assertThat(image.get("mimeType")).isEqualTo("image/png");
            assertThat(Base64.getDecoder().decode((String) image.get("data"))).isEqualTo(picture);
            assertThat(names()).as("a shown picture is not written").isEmpty();

            final List<Map<String, Object>> streamed =
                    PlannerCommandTest.linesUntilAnswered(
                            work,
                            command,
                            planner.runtime(),
                            ContractToolsTest.request(
                                    1,
                                    "tools/call",
                                    Map.of(
                                            "name",
                                            "plantedGive",
                                            "arguments",
                                            Map.of("project", "p"),
                                            "_meta",
                                            Map.of("progressToken", "t"))));
            assertThat(((Map<?, ?>) streamed.getLast().get("result")).get("content").toString())
                    .as("a client that asks for progress is shown it too")
                    .contains("mimeType=image/png");
            assertThat(streamed)
                    .filteredOn(line -> "notifications/progress".equals(line.get("method")))
                    .as("the progress holds no picture")
                    .isNotEmpty()
                    .noneMatch(line -> line.toString().contains("iVBOR"));

            final byte[] film = bytes((int) WorkingFolder.MOST);
            gives(planner, film, "video/mp4", "../film.mp4");
            final Map<?, ?> written = call(planner, "plantedGive", null);
            assertThat(((Map<?, ?>) written.get("structuredContent")).get("path"))
                    .as("the answer: %s", written)
                    .isEqualTo("attachments/_attachment.mp4");
            assertThat(Files.readAllBytes(work.resolve("attachments/_attachment.mp4")))
                    .isEqualTo(film);

            final Map<?, ?> again = call(planner, "plantedGive", null);
            assertThat(((Map<?, ?>) again.get("structuredContent")).get("error"))
                    .as("the same name again")
                    .isEqualTo(WorkingFolder.FILE_EXISTS);

            gives(planner, bytes((int) WorkingFolder.MOST + 1), "video/mp4", "more.mp4");
            final Map<?, ?> more = call(planner, "plantedGive", null);
            assertThat(((Map<?, ?>) more.get("structuredContent")).get("error"))
                    .as("one byte more: %s", more)
                    .isEqualTo(WorkingFolder.FILE_REFUSED);
            assertThat(names()).as("nothing else is kept").containsExactly("_attachment.mp4");
        }
    }

    /** In {@code /} and in the home folder both file tools refuse and every other tool works. */
    void hasNoFolderInTheRootAndAtHome() throws Exception {
        final Path home = Files.createDirectory(place.resolve("home"));
        Files.writeString(home.resolve("a.txt"), "marker");
        try (StandInPlanner planner = planner()) {
            for (final Path start : List.of(Path.of("/"), home)) {
                // Small enough to be shown, which needs no folder.
                gives(planner, picture(70), "image/png", "a.png");
                final List<Map<String, Object>> answers =
                        PlannerCommandTest.ranIn(
                                        start,
                                        command,
                                        Map.of(
                                                "XDG_RUNTIME_DIR",
                                                planner.runtime().toString(),
                                                "HOME",
                                                home.toString()),
                                        message(1, "plantedTake", "a.txt"),
                                        message(2, "plantedGive", null))
                                .answers();
                assertThat(answers).hasSize(2);
                for (final Map<String, Object> answer : answers) {
                    assertThat(answer.toString())
                            .as("started in %s", start)
                            .contains(WorkingFolder.FILE_REFUSED)
                            .contains(
                                    start.equals(home)
                                            ? "started in the home folder"
                                            : "started in /,");
                }
                planner.file = null;
                assertThat(
                                PlannerCommandTest.runIn(
                                                start,
                                                command,
                                                planner.runtime(),
                                                TaskPlannerTest.call(
                                                        1, "getWorkflow", Map.of("project", "p")))
                                        .answers()
                                        .get(0)
                                        .toString())
                        .as("another tool in %s", start)
                        .contains("isError=false");
            }
            assertThat(planner.seen)
                    .as("no file was asked for or sent")
                    .noneMatch(line -> line.contains("/planted"));
        }
        assertThat(home.resolve(WorkingFolder.ATTACHMENTS)).doesNotExist();
    }

    private static String message(int id, String tool, String file) {
        return TaskPlannerTest.call(
                id,
                tool,
                file == null ? Map.of("project", "p") : Map.of("project", "p", "file", file));
    }

    private StandInPlanner planner() throws Exception {
        final StandInPlanner planner = new StandInPlanner(place);
        planner.openApi = OpenApiToolsTest.withFiles();
        return planner;
    }

    static void gives(StandInPlanner planner, byte[] bytes, String type, String name) {
        planner.fileHeaders =
                List.of(
                        new Header("Content-Type", type),
                        new Header("Content-Disposition", "attachment; filename=\"" + name + "\""),
                        new Header("Content-Location", FROM));
        planner.file = bytes;
    }

    private Map<?, ?> call(StandInPlanner planner, String tool, String file) throws Exception {
        return calls(planner, work, tool, one(file)).get(0);
    }

    private static List<String> one(String file) {
        final List<String> one = new ArrayList<>();
        one.add(file);
        return one;
    }

    private List<Map<?, ?>> calls(
            StandInPlanner planner, Path start, String tool, List<String> files) throws Exception {
        final List<Map<?, ?>> results = new ArrayList<>();
        for (final Map<String, Object> answer : answers(planner, start, tool, files)) {
            assertThat(answer).as("a result").containsKey("result");
            results.add((Map<?, ?>) answer.get("result"));
        }
        return results;
    }

    private List<Map<String, Object>> answers(
            StandInPlanner planner, Path start, String tool, List<String> files) throws Exception {
        final List<String> messages = new ArrayList<>();
        for (final String file : files) {
            messages.add(
                    TaskPlannerTest.call(
                            messages.size() + 1,
                            tool,
                            file == null
                                    ? Map.of("project", "p")
                                    : Map.of("project", "p", "file", file)));
        }
        final PlannerCommandTest.Ran ran =
                PlannerCommandTest.runIn(
                        start, command, planner.runtime(), messages.toArray(String[]::new));
        assertThat(ran.err()).as("standard error").doesNotContain("no tools offered");
        return ran.answers();
    }

    private List<String> names() throws IOException {
        final Path attachments = work.resolve(WorkingFolder.ATTACHMENTS);
        if (!Files.exists(attachments)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(attachments)) {
            return files.map(each -> each.getFileName().toString()).sorted().toList();
        }
    }

    /** Bytes that begin as a PNG does. */
    static byte[] picture(int size) {
        final byte[] bytes = bytes(size);
        System.arraycopy(PNG, 0, bytes, 0, PNG.length);
        return bytes;
    }

    static byte[] bytes(int size) {
        final byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }
}
