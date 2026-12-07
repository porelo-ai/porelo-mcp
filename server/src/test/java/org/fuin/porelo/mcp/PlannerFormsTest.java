package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlannerFormsTest {

    // The planner's forms and its sockets are the planner's client jar's alone, so a
    // second copy here cannot drift from the planner's own.
    /**
     * What no class may hold: the planner's form labels and the address file's name, which the
     * planner's client keeps; the token forms that went with the sockets; and the JDK's HTTP
     * client, which reaches no Unix socket.
     */
    private static final List<String> FORBIDDEN =
            List.of(
                    "porelo-planner-",
                    "porelo-service-",
                    "planner.json",
                    "PlannerAddress",
                    "Porelo-Signature",
                    "Porelo-Answer",
                    "HmacSHA256",
                    "java/net/http/");

    @Test
    void noClassOfThisProgramHoldsAFormOrTheAddressFileOfThePlanner() throws Exception {
        final Path root =
                Path.of(
                        McpSession.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI());
        final List<Path> classes;
        try (var files = Files.walk(root)) {
            classes = files.filter(path -> path.toString().endsWith(".class")).toList();
        }
        assertThat(classes).as("the scan must see the program's classes").isNotEmpty();
        final List<String> holding = new ArrayList<>();
        for (final Path file : classes) {
            final String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            if (FORBIDDEN.stream().anyMatch(text::contains)) {
                holding.add(root.relativize(file).toString());
            }
        }
        assertThat(holding)
                .as(
                        "a planner form label, the address file, its token forms or an HTTP client"
                                + " of its own in a class of porelo-mcp")
                .isEmpty();
    }
}
