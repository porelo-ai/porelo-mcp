package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlannerFormsTest {

    // The planner's signed forms and its address file are the planner's client jar's alone, so a
    // second copy here cannot drift from the planner's own.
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
            if (text.contains("porelo-planner-")
                    || text.contains("porelo-service-")
                    || text.contains("planner.json")) {
                holding.add(root.relativize(file).toString());
            }
        }
        assertThat(holding)
                .as("a planner form label or the address file's name in a class of porelo-mcp")
                .isEmpty();
    }
}
