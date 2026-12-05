package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.client.PlannerAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The planner's address, read through the planner's client: its port and token, and each of its
 * refusals reaching an agent under this program's reasons. The client's own tests hold every check
 * of the file.
 */
class PlannerAddressesTest {

    private static final String TOKEN = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    @TempDir Path parent;

    private Path runtime;

    private Path directory;

    private long own;

    @BeforeEach
    void runtimeDirectoryAsTheSystemMakesIt() throws Exception {
        runtime = owned(Files.createDirectory(parent.resolve("run")));
        directory = owned(Files.createDirectory(runtime.resolve(PlannerAddress.DIRECTORY)));
        own = SocketPlace.ownUid();
    }

    // Harm: calls signed for a planner that is not there, or a token shown in a log.
    @Test
    void aFileAsThePlannerWritesItGivesItsPortAndHidesItsToken() throws Exception {
        write("{\"port\":41234,\"token\":\"" + TOKEN + "\",\"pid\":7,\"log\":\"/x\"}");

        final PlannerAddress address = PlannerAddresses.read(runtime, own);

        assertThat(address.port()).as("the port written").isEqualTo(41234);
        assertThat(address.token()).as("the token written").isEqualTo(TOKEN);
        assertThat(address.toString()).as("what a log line shows").doesNotContain(TOKEN);
    }

    // Harm: a dead planner taken for a refusal, or a refusal hidden as a missing planner.
    @Test
    void noFileMeansNoPlannerRuns() {
        assertThat(reason()).as("no planner.json").isEqualTo(Planner.Reason.NOT_RUNNING);
    }

    // Harm: a runtime directory named relative to wherever the process runs, or through a step
    // that a link could turn elsewhere, taken as the account's own.
    @Test
    void aRuntimeDirectoryNotNamedFromTheRootStepByStepIsRefused() {
        for (final String given : List.of("run/user", runtime + "/../run", runtime + "/./x")) {
            assertThat(
                            catchThrowableOfType(
                                    Planner.Unavailable.class,
                                    () -> PlannerAddresses.read(Map.of("XDG_RUNTIME_DIR", given))))
                    .as("XDG_RUNTIME_DIR %s", given)
                    .extracting(Planner.Unavailable::reason)
                    .isEqualTo(refused());
        }
    }

    // Harm: a token another account could read, or a file another account placed.
    @Test
    void aFileOthersCouldReadOrPlaceIsRefused() throws Exception {
        final Path file = write("{\"port\":41234,\"token\":\"" + TOKEN + "\"}");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThat(reason()).as("a file the group may read").isEqualTo(refused());

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-x---"));
        assertThat(reason()).as("a directory the group may open").isEqualTo(refused());

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        assertThat(
                        catchThrowableOfType(
                                Planner.Unavailable.class,
                                () -> PlannerAddresses.read(runtime, own + 1)))
                .as("a file of another account")
                .extracting(Planner.Unavailable::reason)
                .isEqualTo(refused());
    }

    private Planner.Reason reason() {
        return catchThrowableOfType(
                        Planner.Unavailable.class, () -> PlannerAddresses.read(runtime, own))
                .reason();
    }

    private static Planner.Reason refused() {
        return Planner.Reason.ADDRESS_REFUSED;
    }

    private Path write(String text) throws Exception {
        final Path file = directory.resolve(PlannerAddress.FILE);
        Files.deleteIfExists(file);
        Files.writeString(Files.createFile(file), text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private static Path owned(Path path) throws Exception {
        Files.setPosixFilePermissions(
                path,
                PosixFilePermissions.fromString(
                        Files.isDirectory(path) ? "rwx------" : "rw-------"));
        return path;
    }
}
