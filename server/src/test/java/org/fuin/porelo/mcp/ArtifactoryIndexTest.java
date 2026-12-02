package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the Build's {@code artifactory-index.sh} against a stand-in for {@code curl}, as a Publish
 * step does: an index that does not exist is an empty one, and one that cannot be read ends the
 * step.
 */
class ArtifactoryIndexTest {

    private static final Path REPOSITORY = Path.of("..").toAbsolutePath().normalize();

    private static final String URL = "https://artifactory.invalid/Packages";

    /** Answers with ANSWER's status, the body "listed"; hangs on its first call when told so. */
    private static final String CURL =
            """
            #!/bin/bash
            echo "$*" >> "$HOME/calls"
            file=""
            prev=""
            for a in "$@"; do
                [ "$prev" = "-o" ] && file="$a"
                prev="$a"
            done
            if [ -n "${HANGS_FIRST:-}" ] && [ ! -e "$HOME/hung" ]; then
                touch "$HOME/hung"
                sleep 20
            fi
            [ "$ANSWER" != refused ] || exit 7
            echo listed > "$file"
            [ "$ANSWER" != broken ] || { printf 200; exit 18; }
            printf '%s' "$ANSWER"
            """;

    private static final String STEP =
            """
            set -euo pipefail
            . .github/scripts/artifactory-index.sh
            pinned_pause() { [ "$1" -lt 3 ] && echo 0; }
            index_read "%s" "$HOME/index"
            echo went-on
            """
                    .formatted(URL);

    @Test
    void anIndexThatIsServedIsReadIntoTheFile(@TempDir final Path dir) throws Exception {
        final Result run = run(dir, Map.of("ANSWER", "200"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isZero();
        assertThat(dir.resolve("index")).as("the index read").hasContent("listed");
    }

    @Test
    void anIndexThatDoesNotExistIsEmptyAndNotTriedAgain(@TempDir final Path dir) throws Exception {
        final Result run = run(dir, Map.of("ANSWER", "404"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isZero();
        assertThat(dir.resolve("index"))
                .as("the index read, the answer's page left out")
                .isEmptyFile();
        assertThat(calls(dir)).as("calls for an index that does not exist").isEqualTo(1);
    }

    @Test
    void anIndexThatAnswersAnErrorOnEveryAttemptEndsTheStep(@TempDir final Path dir)
            throws Exception {
        final Result run = run(dir, Map.of("ANSWER", "503"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isNotZero();
        assertThat(run.output())
                .as("what the step says, the server's own status in it")
                .contains(URL + " answered HTTP 503")
                .doesNotContain("went-on");
        assertThat(calls(dir)).as("attempts").isEqualTo(3);
    }

    @Test
    void anIndexWhoseServerRefusesEveryConnectionEndsTheStep(@TempDir final Path dir)
            throws Exception {
        final Result run = run(dir, Map.of("ANSWER", "refused"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isNotZero();
        assertThat(run.output()).as("what the step says").doesNotContain("went-on");
        assertThat(calls(dir)).as("attempts").isEqualTo(3);
    }

    @Test
    void anIndexWhoseTransferBreaksOffEndsTheStep(@TempDir final Path dir) throws Exception {
        final Result run = run(dir, Map.of("ANSWER", "broken"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isNotZero();
        assertThat(run.output()).as("what the step says").doesNotContain("went-on");
        assertThat(calls(dir)).as("attempts").isEqualTo(3);
    }

    @Test
    void aBrokenTransferFailsTheReadInAConditionToo(@TempDir final Path dir) throws Exception {
        final Result run =
                run(
                        dir,
                        STEP.replace("index_read", "if index_read")
                                .replace("\necho went-on", "; then echo went-on; fi"),
                        Map.of("ANSWER", "broken"));

        assertThat(run.output()).as("what the step says").doesNotContain("went-on");
    }

    @Test
    void eachAttemptIsLimitedAndLeavesHttpsForNothingElse(@TempDir final Path dir)
            throws Exception {
        run(dir, Map.of("ANSWER", "200"));

        assertThat(Files.readString(dir.resolve("calls")))
                .as("curl's arguments")
                .contains(
                        "-sSL",
                        "--proto =https",
                        "--proto-redir =https",
                        "--connect-timeout 30",
                        "--speed-limit 1024 --speed-time 60");
    }

    @Test
    void aReadThatHangsIsEndedAndTriedAgain(@TempDir final Path dir) throws Exception {
        final Result run =
                run(dir, Map.of("ANSWER", "200", "HANGS_FIRST", "yes", "INDEX_ATTEMPT", "1"));

        assertThat(run.exit()).as("exit of the step:%n%s", run.output()).isZero();
        assertThat(calls(dir)).as("attempts").isEqualTo(2);
        assertThat(dir.resolve("index")).as("the index read").hasContent("listed");
    }

    private record Result(int exit, String output) {}

    private static int calls(final Path dir) throws IOException {
        return Files.readAllLines(dir.resolve("calls")).size();
    }

    private static Result run(final Path dir, final Map<String, String> env)
            throws IOException, InterruptedException {
        return run(dir, STEP, env);
    }

    private static Result run(final Path dir, final String script, final Map<String, String> env)
            throws IOException, InterruptedException {
        final Path bin = Files.createDirectories(dir.resolve("bin"));
        final Path curl = bin.resolve("curl");
        Files.writeString(curl, CURL);
        Files.setPosixFilePermissions(curl, PosixFilePermissions.fromString("rwx------"));
        final Path step = dir.resolve("step.sh");
        Files.writeString(step, script);
        final Path out = dir.resolve("step.out");
        // As a workflow runs a step whose shell is bash by default.
        final ProcessBuilder builder =
                new ProcessBuilder("bash", "--noprofile", "--norc", "-e", step.toString())
                        .directory(REPOSITORY.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(out.toFile());
        builder.environment().clear();
        builder.environment()
                .put("PATH", bin + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        builder.environment().put("HOME", dir.toString());
        builder.environment().put("LC_ALL", "C");
        builder.environment().putAll(env);
        final Process process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS))
                    .as("the step ended within 30 s")
                    .isTrue();
        } finally {
            process.destroyForcibly();
        }
        return new Result(process.exitValue(), Files.readString(out));
    }
}
