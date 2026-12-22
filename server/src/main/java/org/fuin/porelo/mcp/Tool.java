package org.fuin.porelo.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One call of the daemon's or the planner's, offered as an MCP tool.
 *
 * @param name The tool's name: the call's {@code operationId}.
 * @param method The name the backend is called with.
 * @param description The call's words.
 * @param inputSchema The JSON Schema of its parameters.
 * @param outputSchema The JSON Schema of its reply.
 */
public record Tool(
        String name,
        String method,
        String description,
        Map<String, Object> inputSchema,
        Map<String, Object> outputSchema) {

    /** Copies the schemas, so a tool cannot change once listed. */
    public Tool {
        inputSchema = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
        outputSchema = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(outputSchema));
    }

    /** The MCP form of this tool, as {@code tools/list} lists it. */
    Map<String, Object> listed() {
        final Map<String, Object> listed = new LinkedHashMap<>();
        listed.put("name", name);
        if (!description.isEmpty()) {
            listed.put("description", description);
        }
        listed.put("inputSchema", inputSchema);
        listed.put("outputSchema", outputSchema);
        return listed;
    }
}
