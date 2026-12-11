package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class PlannerPageTest {

    private static final Path PAGE =
            Path.of("..").toAbsolutePath().normalize().resolve("doc/planner-mcp.md");

    private static final String TABLE_HEAD = "| Tool | What it does |";

    private static final String SEPARATOR = "|---|---|";

    private static final Pattern ROW = Pattern.compile("^\\| `([A-Za-z0-9]+)` \\|");

    // Harm: an agent reading the page misses a tool the planner offers, or looks for one it does
    // not.
    @Test
    void theToolTableNamesEveryOperationThePinnedPlannerMarksForAgentsOnce() throws Exception {
        List<String> named = tableNames(Files.readAllLines(PAGE, StandardCharsets.UTF_8));

        assertThat(named).as("tools named in %s", PAGE).doesNotHaveDuplicates();
        assertThat(named)
                .as("tools named in %s against the pinned description's x-mcp operations", PAGE)
                .containsExactlyInAnyOrderElementsOf(markedOperations());
    }

    private static List<String> markedOperations() throws Exception {
        List<String> marked = new ArrayList<>();
        for (Object path :
                OpenApiToolsTest.object(OpenApiToolsTest.fixture().get("paths")).values()) {
            for (Object value : OpenApiToolsTest.object(path).values()) {
                if (value instanceof Map<?, ?> operation
                        && Boolean.TRUE.equals(operation.get("x-mcp"))) {
                    marked.add((String) operation.get("operationId"));
                }
            }
        }
        return marked;
    }

    private static List<String> tableNames(List<String> lines) {
        int head = lines.indexOf(TABLE_HEAD);
        assertThat(head).as("the tool table's head %s in %s", TABLE_HEAD, PAGE).isNotNegative();
        assertThat(lines.lastIndexOf(TABLE_HEAD))
                .as("one tool table in %s, so no second one goes unread", PAGE)
                .isEqualTo(head);
        assertThat(head + 1 < lines.size() ? lines.get(head + 1) : "")
                .as("the line below the tool table's head in %s", PAGE)
                .isEqualTo(SEPARATOR);
        List<String> names = new ArrayList<>();
        for (int i = head + 2; i < lines.size() && lines.get(i).startsWith("|"); i++) {
            Matcher row = ROW.matcher(lines.get(i));
            assertThat(row.find()).as("a tool row: %s", lines.get(i)).isTrue();
            names.add(row.group(1));
        }
        return names;
    }
}
