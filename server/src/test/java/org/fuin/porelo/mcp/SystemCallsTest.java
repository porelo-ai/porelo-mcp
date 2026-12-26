package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Harm: on one architecture a folder is opened by a flag that means something else there. */
class SystemCallsTest {

    // The kernel's headers: asm-generic/fcntl.h (0x10000) and arch/arm64's fcntl.h (0x4000).
    @ParameterizedTest
    @CsvSource({"amd64, 0x10000", "aarch64, 0x4000"})
    void aFolderIsOpenedByTheNumberTheKernelGivesItOnEachArchitecture(
            String architecture, String number) {
        assertThat(SystemCalls.directory(architecture))
                .as("O_DIRECTORY on %s", architecture)
                .isEqualTo(Integer.decode(number));
    }

    @Test
    void anArchitectureWithoutKnownNumbersIsRefusedByName() {
        assertThatThrownBy(() -> SystemCalls.directory("riscv64"))
                .as("an architecture porelo-mcp is not built for")
                .hasMessageContaining("riscv64");
    }
}
