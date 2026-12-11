package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The version a client sees in {@code serverInfo} is the one the packages carry. */
class VersionTest {

    // Harm: a client cannot tell which build of the packages it talks to.
    @Test
    void theVersionIsThePackagesVersionAsTheBuildNamesIt() {
        assertThat(Commands.version())
                .as("the packages' version the build gave the tests")
                .isEqualTo(System.getProperty("mcp.version"))
                .matches("\\d+\\.\\d+\\.\\d+(~snapshot\\.\\d+(\\+local\\.\\d{8}T\\d{6})?)?");
    }
}
