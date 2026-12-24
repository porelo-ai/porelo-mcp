package org.fuin.porelo.mcp;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** A person's agent and its files over stdio. */
@Timeout(120)
class PersonFilesTest {

    @TempDir Path place;

    private PersonFiles files;

    @BeforeEach
    void start() throws Exception {
        files =
                new PersonFiles(
                        List.of(
                                ProcessHandle.current().info().command().orElseThrow(),
                                "--enable-native-access=ALL-UNNAMED",
                                "-cp",
                                System.getProperty("java.class.path"),
                                Main.class.getName(),
                                "planner"),
                        place);
    }

    // Harm: a file reaches the forge changed or cut.
    @Test
    void aFileOfTheFolderArrivesByteForByte() throws Exception {
        files.attaches();
    }

    // Harm: an agent tries one type after another, since nobody says which are taken.
    @Test
    void aTypeThePlannerRefusesIsToldWithTheTypesTaken() throws Exception {
        files.learnsWhichTypesAreTaken();
    }

    // Harm: a key of the person's is sent to the forge.
    @Test
    void whatIsNoPlainFileOfTheFolderIsNeverSent() throws Exception {
        files.isRefusedWhatIsNoFileOfTheFolder();
    }

    // Harm: a fetched file overwrites one of the person's or arrives changed.
    @Test
    void aFetchedFileIsShownOrWrittenAndReplacesNothing() throws Exception {
        files.fetches();
    }

    // Harm: every file of the person's home is within an agent's reach.
    @Test
    void theRootAndTheHomeFolderAreNoWorkingFolder() throws Exception {
        files.hasNoFolderInTheRootAndAtHome();
    }
}
