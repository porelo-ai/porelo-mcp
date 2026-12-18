package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class PlannerPageTest {

    private static final Path PAGE =
            Path.of("..").toAbsolutePath().normalize().resolve("doc/planner-mcp.md");

    private static final String TABLE_HEAD = "| Tool | What it does |";

    private static final String SEPARATOR = "|---|---|";

    private static final Pattern ROW = Pattern.compile("^\\| `([A-Za-z0-9]+)` \\|");

    private static final Pattern GROUP = Pattern.compile("^### Group `([^`]+)`$");

    // Harm: an agent reading the page misses a tool the planner offers, looks for one it does not,
    // or takes a tool that touches a plan for one that only touches issues.
    @Test
    void eachGroupsToolTableNamesTheOperationsThePinnedPlannerMarksForAgentsInThatGroup()
            throws Exception {
        Map<String, List<String>> marked = markedOperations();
        assertThat(marked).as("the pinned description's groups").hasSizeGreaterThan(1);

        assertThat(tables(Files.readAllLines(PAGE, StandardCharsets.UTF_8)))
                .as("tools by group in %s against the pinned x-mcp operations", PAGE)
                .isEqualTo(marked);
    }

    /** The marked operations of each group, sorted by name. */
    private static Map<String, List<String>> markedOperations() throws Exception {
        Map<String, List<String>> marked = new TreeMap<>();
        for (Object path :
                OpenApiToolsTest.object(OpenApiToolsTest.fixture().get("paths")).values()) {
            for (Object value : OpenApiToolsTest.object(path).values()) {
                if (value instanceof Map<?, ?> operation
                        && Boolean.TRUE.equals(operation.get("x-mcp"))) {
                    marked.computeIfAbsent(
                                    (String) ((List<?>) operation.get("tags")).getFirst(),
                                    group -> new ArrayList<>())
                            .add((String) operation.get("operationId"));
                }
            }
        }
        marked.values().forEach(Collections::sort);
        return marked;
    }

    /** The rows of each group's table, sorted by name; a table outside a group fails. */
    private static Map<String, List<String>> tables(List<String> lines) {
        Map<String, List<String>> tables = new TreeMap<>();
        String group = "";
        for (int at = 0; at < lines.size(); at++) {
            Matcher heading = GROUP.matcher(lines.get(at));
            if (heading.find()) {
                group = heading.group(1);
            } else if (lines.get(at).startsWith("#")) {
                group = "";
            } else if (lines.get(at).equals(TABLE_HEAD)) {
                assertThat(group).as("the group of the table at line %d", at + 1).isNotEmpty();
                assertThat(tables.put(group, rows(lines, at)))
                        .as("one table for the group %s", group)
                        .isNull();
            }
        }
        return tables;
    }

    private static List<String> rows(List<String> lines, int head) {
        assertThat(head + 1 < lines.size() ? lines.get(head + 1) : "")
                .as("the line below the tool table's head in %s", PAGE)
                .isEqualTo(SEPARATOR);
        List<String> names = new ArrayList<>();
        for (int i = head + 2; i < lines.size() && lines.get(i).startsWith("|"); i++) {
            Matcher row = ROW.matcher(lines.get(i));
            assertThat(row.find()).as("a tool row: %s", lines.get(i)).isTrue();
            names.add(row.group(1));
        }
        Collections.sort(names);
        return names;
    }
}
