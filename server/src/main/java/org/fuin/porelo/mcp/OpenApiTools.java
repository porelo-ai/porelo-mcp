package org.fuin.porelo.mcp;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.JsonException;
import org.jspecify.annotations.Nullable;

/** Reads the planner's operations and their MCP schemas from its OpenAPI description. */
final class OpenApiTools {

    static final int MAX_LENGTH = 8 * 1024 * 1024;
    static final int MAX_DEPTH = 64;
    private static final Set<String> METHODS =
            Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** The daemon's call that says which daemon it is; only porelod's document has it. */
    static final String INFO = "Info";

    /** The operation that answers the document itself, no call of the contract's. */
    private static final String DESCRIPTION = "getDescription";

    /** What porelo-mcp calls itself; SignFor would sign any request for whoever may call it. */
    private static final Set<String> OWN =
            Set.of(INFO, DESCRIPTION, TaskSigner.NAME, PlannerGrant.NAME, TaskFiles.NAME);

    /** The argument that names the file an operation takes. */
    static final String FILE = "file";

    private static final Map<String, Object> FILE_SCHEMA =
            Map.of(
                    "type",
                    "string",
                    "description",
                    "The file whose bytes are sent: a path relative to the working folder this server"
                            + " was started in. No part of it may start with a dot or be a link,"
                            + " and the file has at most "
                            + WorkingFolder.MOST
                            + " bytes.");

    /** What a tool answers that fetches a file. */
    private static final Map<String, Object> FETCHED_SCHEMA =
            Map.of(
                    "type",
                    "object",
                    "description",
                    "A small picture is shown as an image, with its name; any other file is written"
                            + " and its path given.",
                    "properties",
                    Map.of(
                            "path",
                            Map.of("type", "string", "description", "Where the file was written."),
                            "name",
                            Map.of("type", "string", "description", "The shown picture's name."),
                            "contentType",
                            Map.of("type", "string"),
                            "size",
                            Map.of("type", "integer", "description", "Its bytes."),
                            "url",
                            Map.of(
                                    "type",
                                    "string",
                                    "description",
                                    "Its address at the tracker, without query and fragment.")),
                    "required",
                    List.of("contentType", "size"));

    /** An old id can answer another file, which only the file's address shows. */
    private static final String FETCHED_WORDS =
            "Compare the answer's `url` with the attachment's `url`, both without query and"
                    + " fragment, and read the item again when they differ.";

    private static final String APPLICATION_JSON = "application/json";

    private static final String EVENTS = "text/event-stream";

    private static final Set<String> SCHEMA_MAPS =
            Set.of("$defs", "properties", "patternProperties", "dependentSchemas");
    private static final Set<String> SCHEMA_ARRAYS =
            Set.of("allOf", "anyOf", "oneOf", "prefixItems");
    private static final Set<String> SCHEMAS =
            Set.of(
                    "items",
                    "additionalProperties",
                    "unevaluatedProperties",
                    "contains",
                    "not",
                    "if",
                    "then",
                    "else",
                    "propertyNames",
                    "unevaluatedItems",
                    "contentSchema");

    /** Names the values an answer's text is known to take, where it is no closed enumeration. */
    private static final String WORDS = "x-porelo-words";

    /** Where a document's schemas stand. */
    private static final String SCHEMAS_OF_DOCUMENT = "#/components/schemas/";

    /** A refusal's name: two words or more, each with a capital. */
    private static final Pattern NAME = Pattern.compile("\\b(?:[A-Z][a-z]+){2,}\\b");

    private final Map<String, Object> document;

    private OpenApiTools(Map<String, Object> document) {
        this.document = document;
    }

    /**
     * The daemon's tools, the route of each of its calls, and its own words for each of its errors.
     */
    record DaemonDescription(
            List<Tool> tools, Map<String, Route> routes, Map<String, String> errors) {
        DaemonDescription {
            tools = List.copyOf(tools);
            routes = Map.copyOf(routes);
            errors = Map.copyOf(errors);
        }
    }

    /**
     * Where a call of the daemon goes.
     *
     * @param path Its request path.
     * @param streams Whether it can answer more than once.
     */
    record Route(String path, boolean streams) {}

    /**
     * The tools, the REST operations to which their calls are forwarded, and the names the
     * description gives in the words of its answers.
     */
    record Description(List<Tool> tools, List<Operation> operations, Set<String> refusals) {
        Description {
            refusals = Set.copyOf(refusals);
            tools = List.copyOf(tools);
            operations = List.copyOf(operations);
        }

        /**
         * Only the operations that take a path argument of the given name, the argument taken out
         * of each tool's input, since the caller fills it and the agent never names it.
         *
         * @param argument The path argument's name.
         * @return The operations that take it, without it in their tools.
         */
        Description fixing(String argument) {
            final List<Tool> kept = new ArrayList<>();
            final List<Operation> routed = new ArrayList<>();
            for (final Operation operation : operations) {
                if (!operation.pathArguments().contains(argument)) {
                    continue;
                }
                final Tool tool =
                        tools.stream()
                                .filter(each -> each.name().equals(operation.id()))
                                .findFirst()
                                .orElseThrow(
                                        () ->
                                                new IllegalArgumentException(
                                                        "no tool for the operation "
                                                                + operation.id()));
                final Map<String, Object> input = new LinkedHashMap<>(tool.inputSchema());
                if (input.get("properties") instanceof Map<?, ?> properties) {
                    final Map<Object, Object> left = new LinkedHashMap<>(properties);
                    left.remove(argument);
                    input.put("properties", left);
                }
                if (input.get("required") instanceof List<?> required) {
                    final List<Object> left = new ArrayList<>(required);
                    left.remove(argument);
                    if (left.isEmpty()) {
                        input.remove("required");
                    } else {
                        input.put("required", left);
                    }
                }
                kept.add(
                        new Tool(
                                tool.name(),
                                tool.method(),
                                tool.description(),
                                input,
                                tool.outputSchema()));
                final List<String> required = new ArrayList<>(operation.requiredArguments());
                required.remove(argument);
                routed.add(
                        new Operation(
                                operation.id(),
                                operation.method(),
                                operation.path(),
                                operation.pathArguments(),
                                operation.queryArguments(),
                                operation.body(),
                                operation.answersFile(),
                                required,
                                operation.access(),
                                operation.notForTasks()));
            }
            return new Description(kept, routed, refusals);
        }
    }

    /**
     * The routing information of one offered operation, with the arguments its description
     * requires: every path parameter, each query parameter marked required, and the body when its
     * requestBody is required. {@code access} is the planner's own word for whether it reads or
     * writes. {@code notForTasks} is the planner's reason why no task may call it, by its mark
     * alone and never by what it carries, or {@code null}.
     */
    record Operation(
            String id,
            String method,
            String path,
            List<String> pathArguments,
            List<String> queryArguments,
            Body body,
            boolean answersFile,
            List<String> requiredArguments,
            String access,
            @Nullable String notForTasks) {
        Operation {
            pathArguments = List.copyOf(pathArguments);
            queryArguments = List.copyOf(queryArguments);
            requiredArguments = List.copyOf(requiredArguments);
        }
    }

    /** What an operation's request carries. */
    enum Body {
        /** Nothing. */
        NONE,
        /** The argument {@code body}, as JSON. */
        JSON,
        /** The bytes of the file the argument {@value #FILE} names. */
        FILE
    }

    /**
     * Reads the daemon's description. Every call is a POST whose body's members are the tool's
     * arguments. An operation without a valid {@code x-mcp} is no tool and is named; porelo-mcp's
     * own calls are never tools, whatever their marker says.
     *
     * @param openApiJson The document as the daemon serves it.
     * @param err Where an operation that is no tool against its marker is named.
     * @return The tools and what calling them needs.
     * @throws IllegalArgumentException When it is no OpenAPI 3.1 document of the daemon's.
     */
    static DaemonDescription ofDaemon(String openApiJson, Lines err) {
        final OpenApiTools reader = new OpenApiTools(parsed(openApiJson));
        return reader.readDaemon(err);
    }

    /**
     * Reads and bounds the planner's description, refusing ambiguous operation names or visibility.
     *
     * @param openApiJson The document as the planner serves it.
     * @return The tools and what calling them needs.
     * @throws IllegalArgumentException When it is no OpenAPI 3.1 document that can be offered.
     */
    static Description of(String openApiJson) {
        return new OpenApiTools(parsed(openApiJson)).read();
    }

    private static Map<String, Object> parsed(String openApiJson) {
        bound(openApiJson);
        final Object parsed;
        try {
            parsed = Json.parseDecimals(openApiJson);
        } catch (JsonException ex) {
            throw new IllegalArgumentException(
                    "The OpenAPI description is not JSON: " + ex.getMessage(), ex);
        }
        final Map<String, Object> document = object(parsed, "OpenAPI document");
        if (!(document.get("openapi") instanceof String version)
                || !version.matches("3\\.1\\.[0-9]+")) {
            throw new IllegalArgumentException("OpenAPI version must be 3.1.x");
        }
        return document;
    }

    private DaemonDescription readDaemon(Lines err) {
        final List<Tool> tools = new ArrayList<>();
        final Map<String, Route> routes = new LinkedHashMap<>();
        final Set<String> ids = new HashSet<>();
        long size = 0;
        for (final var path : object(document.get("paths"), "OpenAPI paths").entrySet()) {
            if (path.getKey().startsWith("x-")) {
                continue;
            }
            final Map<String, Object> item = dereference(path.getValue());
            for (final var entry : item.entrySet()) {
                if (!METHODS.contains(entry.getKey())) {
                    continue;
                }
                final Map<String, Object> operation = object(entry.getValue(), "operation");
                final String id = text(operation.get("operationId"), "operationId");
                if (!ids.add(id)) {
                    throw new IllegalArgumentException("Duplicate operationId: " + id);
                }
                final AgentMarker marker = AgentMarker.of(operation.get("x-mcp"));
                final @Nullable String no = noTool(id, marker);
                if (no != null) {
                    err.say(
                            "porelo-mcp: " + id + " is no tool: " + no,
                            "porelo-mcp: a call of the daemon is no tool");
                }
                if (id.equals(DESCRIPTION)) {
                    continue;
                }
                if (!entry.getKey().equals("post")
                        || hasParameters(item)
                        || hasParameters(operation)) {
                    throw new IllegalArgumentException(
                            "The daemon's " + id + " is no POST with a body alone");
                }
                validatePath(path.getKey(), List.of());
                routes.put(id, new Route(path.getKey(), streams(operation)));
                if (no != null || marker.kind() != AgentMarker.Kind.MEANT) {
                    continue;
                }
                final Tool tool = daemonTool(id, operation);
                size += Json.write(tool.listed()).length();
                if (size > MAX_LENGTH) {
                    throw new IllegalArgumentException(
                            "OpenAPI tools exceed the maximum length " + MAX_LENGTH);
                }
                tools.add(tool);
            }
        }
        if (!routes.containsKey(INFO)) {
            throw new IllegalArgumentException("it describes no " + INFO + ", so no porelod's");
        }
        return new DaemonDescription(tools, routes, errors());
    }

    private static boolean hasParameters(Map<String, Object> of) {
        final Object parameters = of.get("parameters");
        return parameters != null && !List.of().equals(parameters);
    }

    /** Why an operation is no tool although nothing says so rightly, or {@code null}. */
    private static @Nullable String noTool(String id, AgentMarker marker) {
        return switch (marker.kind()) {
            case MEANT ->
                    OWN.contains(id)
                            ? "it is marked for agents, yet it is porelo-mcp's own call"
                            : null;
            case NOT_MEANT -> null;
            case MISSING, MALFORMED -> marker.why();
        };
    }

    private boolean streams(Map<String, Object> operation) {
        final @Nullable String first = success(operation);
        return first != null
                && dereference(object(operation.get("responses"), "responses").get(first))
                                .get("content")
                        instanceof Map<?, ?> content
                && content.containsKey(EVENTS);
    }

    private Tool daemonTool(String id, Map<String, Object> operation) {
        final Map<String, Object> body = new LinkedHashMap<>();
        if (operation.containsKey("requestBody")) {
            final @Nullable Object schema = jsonSchema(dereference(operation.get("requestBody")));
            if (schema == null) {
                throw new IllegalArgumentException("Unsupported requestBody content for " + id);
            }
            body.putAll(opened(schema));
            if (!"object".equals(body.get("type"))) {
                throw new IllegalArgumentException("The request body of " + id + " is no object");
            }
        }
        body.put("type", "object");
        body.putIfAbsent("properties", Map.of());
        final List<String> words = new ArrayList<>();
        for (final String field : List.of("summary", "description")) {
            if (operation.get(field) instanceof String value && !value.isBlank()) {
                words.add(value);
            }
        }
        return new Tool(
                id,
                id,
                String.join("\n\n", words),
                new Schema(true).root(body),
                output(operation, new Schema(true)));
    }

    /**
     * A request's or answer's own type with its members at the root, as an agent reads them; its
     * description names a type the agent never sees, and the operation's words say what the call
     * is.
     */
    private Map<String, Object> opened(Object schema) {
        final Map<String, Object> root = new LinkedHashMap<>(dereference(schema));
        root.remove("description");
        return root;
    }

    /**
     * The daemon's words for each error: a schema whose {@code error} can hold one name alone is
     * that error's.
     */
    private Map<String, String> errors() {
        final Map<String, String> words = new LinkedHashMap<>();
        if (!(document.get("components") instanceof Map<?, ?> components)
                || !(components.get("schemas") instanceof Map<?, ?> schemas)) {
            return words;
        }
        for (final Object each : schemas.values()) {
            if (each instanceof Map<?, ?> schema
                    && schema.get("properties") instanceof Map<?, ?> properties
                    && properties.get("error") instanceof Map<?, ?> error
                    && schema.get("description") instanceof String described) {
                final @Nullable Object only =
                        error.get("enum") instanceof List<?> names && names.size() == 1
                                ? names.getFirst()
                                : error.get("const");
                if (only instanceof String name) {
                    words.put(name, described);
                }
            }
        }
        return words;
    }

    private static @Nullable String success(Map<String, Object> operation) {
        return object(operation.get("responses"), "responses").keySet().stream()
                .filter(status -> status.matches("2[0-9]{2}"))
                .min(String::compareTo)
                .orElse(null);
    }

    /**
     * The names in the words of every answer: a planner's description names its refusals there
     * alone. A word that is no refusal does no harm, since it is still the description's own.
     */
    private Set<String> refusals() {
        final Set<String> names = new HashSet<>();
        for (final Object item : object(document.get("paths"), "OpenAPI paths").values()) {
            for (final Object operation : members(item).values()) {
                for (final Object answer : members(members(operation).get("responses")).values()) {
                    if (members(answer).get("description") instanceof String words) {
                        NAME.matcher(words).results().forEach(each -> names.add(each.group()));
                    }
                }
            }
        }
        return names;
    }

    /** What an object holds, a reference followed; nothing of what is none or leads nowhere. */
    private Map<String, Object> members(@Nullable Object value) {
        try {
            return dereference(value);
        } catch (IllegalArgumentException ex) {
            // Only names are looked for; what a tool needs is read, and refused, elsewhere.
            return Map.of();
        }
    }

    private Description read() {
        final List<Tool> tools = new ArrayList<>();
        final List<Operation> operations = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        long size = 0;
        for (final var path : object(document.get("paths"), "OpenAPI paths").entrySet()) {
            if (path.getKey().startsWith("x-")) {
                continue;
            }
            final Map<String, Object> item = dereference(path.getValue());
            for (final var entry : item.entrySet()) {
                if (!METHODS.contains(entry.getKey())) {
                    continue;
                }
                final Map<String, Object> operation = object(entry.getValue(), "operation");
                final String id = text(operation.get("operationId"), "operationId");
                if (!ids.add(id)) {
                    throw new IllegalArgumentException("Duplicate operationId: " + id);
                }
                final Object marker = operation.get("x-mcp");
                if (!Boolean.TRUE.equals(marker)) {
                    excluded("x-mcp", id, String.valueOf(marker));
                    continue;
                }
                final Tool tool =
                        tool(id, item, operation, path.getKey(), entry.getKey(), operations);
                size += Json.write(tool.listed()).length();
                if (size > MAX_LENGTH) {
                    throw new IllegalArgumentException(
                            "OpenAPI tools exceed the maximum length " + MAX_LENGTH);
                }
                tools.add(tool);
            }
        }
        return new Description(tools, operations, refusals());
    }

    private Tool tool(
            String id,
            Map<String, Object> item,
            Map<String, Object> operation,
            String path,
            String method,
            List<Operation> operations) {
        final Map<List<String>, Map<String, Object>> parameters = new LinkedHashMap<>();
        parameters(item.get("parameters"), parameters);
        parameters(operation.get("parameters"), parameters);
        final Map<String, Object> properties = new LinkedHashMap<>();
        final List<String> required = new ArrayList<>();
        final List<String> paths = new ArrayList<>();
        final List<String> queries = new ArrayList<>();
        for (final Map<String, Object> parameter : parameters.values()) {
            final String in = text(parameter.get("in"), "parameter in");
            if (!in.equals("path") && !in.equals("query")) {
                throw new IllegalArgumentException("Unsupported parameter location: " + in);
            }
            final String name = text(parameter.get("name"), "parameter name");
            Object schema = schema(parameter.get("schema"));
            styled(parameter, in, name);
            if (parameter.get("description") instanceof String description
                    && !description.isBlank()) {
                final Map<String, Object> described =
                        schema instanceof Map<?, ?>
                                ? new LinkedHashMap<>(object(schema, "parameter schema"))
                                : new LinkedHashMap<>(Map.of("allOf", List.of(schema)));
                described.put("description", description);
                schema = described;
            }
            if (properties.put(name, schema) != null) {
                throw new IllegalArgumentException("Clashing parameter name: " + name);
            }
            (in.equals("path") ? paths : queries).add(name);
            if (in.equals("path") || Boolean.TRUE.equals(parameter.get("required"))) {
                required.add(name);
            }
        }
        final Map<String, Object> body =
                operation.containsKey("requestBody")
                        ? dereference(operation.get("requestBody"))
                        : Map.of();
        final boolean file = isFile(body);
        final @Nullable Object bodySchema = file ? null : jsonSchema(body);
        if (operation.containsKey("requestBody") && !file && bodySchema == null) {
            throw new IllegalArgumentException("Unsupported requestBody content for " + id);
        }
        if (bodySchema != null) {
            if (properties.put("body", bodySchema) != null) {
                throw new IllegalArgumentException("Parameter body clashes with the request body");
            }
            if (Boolean.TRUE.equals(body.get("required"))) {
                required.add("body");
            }
        }
        if (file) {
            if (properties.put(FILE, FILE_SCHEMA) != null) {
                throw new IllegalArgumentException("Parameter file clashes with the request body");
            }
            required.add(FILE);
        }
        final boolean answersFile = answersFile(operation);
        final Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "object");
        input.put("properties", properties);
        if (!required.isEmpty()) {
            input.put("required", required);
        }
        validatePath(path, paths);
        operations.add(
                new Operation(
                        id,
                        method.toUpperCase(Locale.ROOT),
                        path,
                        paths,
                        queries,
                        file ? Body.FILE : bodySchema != null ? Body.JSON : Body.NONE,
                        answersFile,
                        required,
                        access(id, operation),
                        notForTasks(id, operation)));
        final List<String> words = new ArrayList<>();
        words.add("Group: " + group(id, operation) + ".");
        for (final String field : List.of("summary", "description")) {
            if (operation.get(field) instanceof String value && !value.isBlank()) {
                words.add(value);
            }
        }
        if (answersFile) {
            words.add(FETCHED_WORDS);
        }
        return new Tool(
                id,
                id,
                String.join("\n\n", words),
                new Schema(false).root(input),
                answersFile ? FETCHED_SCHEMA : output(operation, new Schema(false)));
    }

    /**
     * The reason an operation's mark gives why no task may call it, or {@code null} when it has no
     * such mark. The mark has the form of {@code x-mcp}; any other refuses the description.
     */
    private static @Nullable String notForTasks(String id, Map<String, Object> operation) {
        final Object marker = operation.get("x-porelo-task");
        if (!operation.containsKey("x-porelo-task") || Boolean.TRUE.equals(marker)) {
            return null;
        }
        return excluded("x-porelo-task", id, marker);
    }

    /** The reason of a mark {@code "false <reason>"}. */
    private static String excluded(String mark, String id, @Nullable Object marker) {
        if (marker instanceof String excluded && excluded.startsWith("false ")) {
            final String reason = excluded.substring(6);
            if (!reason.isEmpty()
                    && reason.equals(reason.strip())
                    && reason.length() <= AgentMarker.MOST_REASON) {
                return reason;
            }
        }
        throw new IllegalArgumentException("Invalid " + mark + " for " + id);
    }

    /** Whether an offered operation reads or writes, which a grant may be limited by. */
    private static String access(String id, Map<String, Object> operation) {
        if (operation.get("x-mcp-access") instanceof String access
                && (access.equals("read") || access.equals("write"))) {
            return access;
        }
        throw new IllegalArgumentException("Invalid x-mcp-access for " + id);
    }

    /** The one tag of an offered operation, in the planner's own word; MCP has no group. */
    private static String group(String id, Map<String, Object> operation) {
        if (operation.get("tags") instanceof List<?> tags
                && tags.size() == 1
                && tags.getFirst() instanceof String tag
                && tag.equals(tag.strip())
                && tag.lines().count() == 1) {
            return tag;
        }
        throw new IllegalArgumentException("Not exactly one group in the tags of " + id);
    }

    private void parameters(
            @Nullable Object value, Map<List<String>, Map<String, Object>> parameters) {
        if (value == null) {
            return;
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("OpenAPI parameters must be an array");
        }
        final Set<List<String>> seen = new HashSet<>();
        for (final Object each : list) {
            final Map<String, Object> parameter = dereference(each);
            final List<String> key =
                    List.of(
                            text(parameter.get("in"), "parameter in"),
                            text(parameter.get("name"), "parameter name"));
            if (!seen.add(key)) {
                throw new IllegalArgumentException("Duplicate parameter: " + key);
            }
            parameters.put(key, parameter);
        }
    }

    /** Refuses a serialization other than the one a call sends: path simple, query form. */
    private static void styled(Map<String, Object> parameter, String in, String name) {
        final String style = in.equals("path") ? "simple" : "form";
        final boolean explode = !in.equals("path");
        if ((parameter.containsKey("style") && !style.equals(parameter.get("style")))
                || (parameter.containsKey("explode")
                        && !Boolean.valueOf(explode).equals(parameter.get("explode")))
                || Boolean.TRUE.equals(parameter.get("allowReserved"))
                || parameter.containsKey("content")) {
            throw new IllegalArgumentException("Unsupported serialization of parameter " + name);
        }
    }

    private Map<String, Object> output(Map<String, Object> operation, Schema written) {
        final Map<String, Object> responses = object(operation.get("responses"), "responses");
        final @Nullable String first = success(operation);
        if (first != null) {
            final @Nullable Object listed = jsonSchema(dereference(responses.get(first)));
            if (listed != null) {
                final Object schema = written.daemon ? opened(listed) : listed;
                final Map<String, Object> resolved = written.root(schema);
                if (isObject(schema, new HashSet<>())) {
                    final Map<String, Object> result = new LinkedHashMap<>(resolved);
                    result.put("type", "object");
                    return Collections.unmodifiableMap(result);
                }
                if (excludesObject(schema, new HashSet<>())) {
                    return wrapped(resolved);
                }
            }
        }
        return Map.of("type", "object");
    }

    /**
     * A reply that is no object reaches the agent as {@code {result: <reply>}}; its definitions
     * move to the root, where the references in it point.
     */
    private static Map<String, Object> wrapped(Map<String, Object> resolved) {
        final Map<String, Object> result = new LinkedHashMap<>(resolved);
        final @Nullable Object defs = result.remove("$defs");
        final Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "object");
        output.put("properties", Map.of("result", Collections.unmodifiableMap(result)));
        output.put("required", List.of("result"));
        if (defs != null) {
            output.put("$defs", defs);
        }
        return Collections.unmodifiableMap(output);
    }

    private boolean isObject(Object schema, Set<String> visited) {
        Object current = schema;
        while (current instanceof Map<?, ?> fields) {
            if (fields.containsKey("type")) {
                // A type beside a reference narrows it; only a plain object is one.
                return "object".equals(fields.get("type"));
            }
            if (!(fields.get("$ref") instanceof String ref) || !visited.add(ref)) {
                return false;
            }
            if (visited.size() > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "Cyclic or excessive OpenAPI reference depth: " + ref);
            }
            current = reference(ref);
        }
        return false;
    }

    /**
     * Whether no object can match: only then is a reply known to come wrapped in {@code result}; a
     * schema that may match an object leaves the listed output open.
     */
    private boolean excludesObject(Object schema, Set<String> visited) {
        Object current = schema;
        while (current instanceof Map<?, ?> fields) {
            final @Nullable Object type = fields.get("type");
            if (type instanceof String one) {
                return !"object".equals(one);
            }
            if (type instanceof List<?> several) {
                return !several.contains("object");
            }
            if (!(fields.get("$ref") instanceof String ref) || !visited.add(ref)) {
                return false;
            }
            if (visited.size() > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "Cyclic or excessive OpenAPI reference depth: " + ref);
            }
            current = reference(ref);
        }
        return Boolean.FALSE.equals(current);
    }

    /** Whether an operation's successful answer is a file. */
    private boolean answersFile(Map<String, Object> operation) {
        final @Nullable String first = success(operation);
        return first != null
                && isFile(dereference(object(operation.get("responses"), "responses").get(first)));
    }

    /**
     * Whether a body or an answer is a file: by its schema's format, never by its media type. One
     * that is offered as JSON too is taken as JSON.
     */
    private boolean isFile(Map<String, Object> holder) {
        return holder.get("content") instanceof Map<?, ?> content
                && !content.containsKey(APPLICATION_JSON)
                && content.values().stream()
                        .anyMatch(
                                each ->
                                        each instanceof Map<?, ?> media
                                                && "binary"
                                                        .equals(
                                                                members(media.get("schema"))
                                                                        .get("format")));
    }

    private static @Nullable Object jsonSchema(Map<String, Object> holder) {
        if (!holder.containsKey("content")) {
            return null;
        }
        final Map<String, Object> content = object(holder.get("content"), "content");
        if (!content.containsKey(APPLICATION_JSON)) {
            return null;
        }
        return schema(
                object(content.get(APPLICATION_JSON), APPLICATION_JSON)
                        .getOrDefault("schema", Map.of()));
    }

    private Map<String, Object> dereference(@Nullable Object value) {
        Map<String, Object> fields = object(value, "OpenAPI object");
        final Map<String, Object> siblings = new LinkedHashMap<>();
        final Set<String> visited = new HashSet<>();
        while (fields.containsKey("$ref")) {
            final String ref = text(fields.get("$ref"), "$ref");
            if (!visited.add(ref) || visited.size() > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "Cyclic or excessive OpenAPI reference depth: " + ref);
            }
            fields.forEach(
                    (key, item) -> {
                        if (!key.equals("$ref")) {
                            siblings.putIfAbsent(key, item);
                        }
                    });
            fields = object(reference(ref), ref);
        }
        final Map<String, Object> result = new LinkedHashMap<>(fields);
        result.putAll(siblings);
        return result;
    }

    private Object reference(String ref) {
        if (!ref.startsWith("#/components/")) {
            throw new IllegalArgumentException("Non-local OpenAPI $ref: " + ref);
        }
        final String fragment = fragment(ref);
        Object value = document;
        for (final String encoded : fragment.substring(1).split("/", -1)) {
            if (encoded.matches(".*~(?:[^01]|$).*")) {
                throw new IllegalArgumentException("Invalid OpenAPI $ref: " + ref);
            }
            final String key = encoded.replace("~1", "/").replace("~0", "~");
            final @Nullable Object next;
            if (value instanceof Map<?, ?> fields) {
                next = fields.get(key);
            } else if (value instanceof List<?> list && key.matches("0|[1-9][0-9]*")) {
                try {
                    final int index = Integer.parseInt(key);
                    next = index < list.size() ? list.get(index) : null;
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Missing OpenAPI $ref: " + ref, ex);
                }
            } else {
                next = null;
            }
            if (next == null) {
                throw new IllegalArgumentException("Missing OpenAPI $ref: " + ref);
            }
            value = next;
        }
        return value;
    }

    /** A reference's fragment, percent-decoded: the JSON pointer it names. */
    private static String fragment(String ref) {
        final @Nullable String fragment;
        try {
            fragment = URI.create(ref).getFragment();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid OpenAPI $ref: " + ref, ex);
        }
        if (fragment == null) {
            throw new IllegalArgumentException("Invalid OpenAPI $ref: " + ref);
        }
        return fragment;
    }

    /**
     * A JSON pointer written as a URI fragment: {@code /}, {@code ~} and the other characters a
     * fragment holds as they are stay; every other one, {@code %} among them, is percent-encoded as
     * UTF-8.
     */
    static String escaped(String pointer) {
        final StringBuilder written = new StringBuilder();
        for (final byte each : pointer.getBytes(StandardCharsets.UTF_8)) {
            final char ch = (char) (each & 0xff);
            if (ch < 0x80
                    && (Character.isLetterOrDigit(ch) || "-._~!$&'()*+,;=:@/?".indexOf(ch) >= 0)) {
                written.append(ch);
            } else {
                written.append('%').append(String.format(Locale.ROOT, "%02X", each & 0xff));
            }
        }
        return written.toString();
    }

    private static void validatePath(String path, List<String> arguments) {
        if (!path.startsWith("/")
                || path.startsWith("//")
                || path.contains("?")
                || path.contains("#")
                || !path.chars().allMatch(ch -> ch > ' ' && ch < 0x7f)) {
            throw new IllegalArgumentException(
                    "OpenAPI path must be an absolute request path: " + path);
        }
        String literal = path;
        for (final String name : arguments) {
            if (!literal.contains("{" + name + "}")) {
                throw new IllegalArgumentException("Path parameter has no placeholder: " + name);
            }
            literal = literal.replace("{" + name + "}", "segment");
        }
        if (literal.contains("{") || literal.contains("}")) {
            throw new IllegalArgumentException("OpenAPI path has an undeclared parameter: " + path);
        }
        URI.create(literal);
    }

    private static Object schema(@Nullable Object value) {
        if (value instanceof Map<?, ?> || value instanceof Boolean) {
            return value;
        }
        throw new IllegalArgumentException("OpenAPI schema must be an object or boolean");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(@Nullable Object value, String name) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(name + " must be an object");
        }
        return (Map<String, Object>) value;
    }

    private static String text(@Nullable Object value, String name) {
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        throw new IllegalArgumentException("Missing or blank " + name);
    }

    private static void bound(String json) {
        if (json.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "OpenAPI description exceeds the maximum length " + MAX_LENGTH);
        }
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int at = 0; at < json.length(); at++) {
            final char ch = json.charAt(at);
            if (quoted) {
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (ch == '"') {
                    quoted = false;
                }
            } else if (ch == '"') {
                quoted = true;
            } else if ((ch == '{' || ch == '[') && ++depth > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "OpenAPI description exceeds the maximum depth " + MAX_DEPTH);
            } else if (ch == '}' || ch == ']') {
                depth--;
            }
        }
    }

    /** Each root owns only the definitions reached from that schema. */
    private final class Schema {
        private final boolean daemon;
        private final Map<String, String> names = new LinkedHashMap<>();
        private final List<String> pending = new ArrayList<>();
        private int nodes;

        /**
         * Copies for one root.
         *
         * @param daemon Whether the document is the daemon's: a definition then has its type's name
         *     alone.
         */
        Schema(boolean daemon) {
            this.daemon = daemon;
        }

        Map<String, Object> root(Object value) {
            final Map<String, Object> root =
                    value instanceof Boolean
                            ? new LinkedHashMap<>(Map.of("allOf", List.of(value)))
                            : new LinkedHashMap<>(object(copy(value, 0), "schema"));
            final Map<String, Object> defs =
                    root.containsKey("$defs")
                            ? new LinkedHashMap<>(object(root.get("$defs"), "$defs"))
                            : new LinkedHashMap<>();
            final Set<String> own = Set.copyOf(defs.keySet());
            for (int done = 0; done < pending.size(); done++) {
                final String ref = pending.get(done);
                final String name = Objects.requireNonNull(names.get(ref));
                if (own.contains(name)) {
                    throw new IllegalArgumentException(
                            "The schema's own $defs holds "
                                    + name
                                    + ", a reached component's name");
                }
                defs.put(name, copy(schema(reference(ref)), 0));
            }
            if (!defs.isEmpty()) {
                root.put("$defs", Collections.unmodifiableMap(defs));
            }
            if (Json.write(root).length() > MAX_LENGTH) {
                throw new IllegalArgumentException(
                        "OpenAPI schema exceeds the maximum length " + MAX_LENGTH);
            }
            return Collections.unmodifiableMap(root);
        }

        private Object copy(Object value, int depth) {
            if (depth > MAX_DEPTH || ++nodes > MAX_LENGTH) {
                throw new IllegalArgumentException("OpenAPI schema exceeds depth or size bounds");
            }
            if (value instanceof Boolean) {
                return value;
            }
            final Map<String, Object> fields = object(value, "schema");
            final Map<String, Object> copied = new LinkedHashMap<>();
            for (final var field : fields.entrySet()) {
                final String key = field.getKey();
                final Object item = field.getValue();
                if (key.equals(WORDS)) {
                    // Known, not all there may be: a client must take one it does not know.
                    copied.put("examples", item);
                } else if (key.startsWith("x-")) {
                    // The contract's own marks stay out of what an agent reads.
                    continue;
                } else if (key.equals("$ref")) {
                    final String ref = text(item, "$ref");
                    if (!names.containsKey(ref)) {
                        schema(reference(ref));
                        // The decoded pointer names its component once, however it was escaped.
                        final String pointer = fragment(ref).substring(1);
                        final String name =
                                daemon && ref.startsWith(SCHEMAS_OF_DOCUMENT)
                                        ? pointer.substring(SCHEMAS_OF_DOCUMENT.length() - 2)
                                        : pointer;
                        if (!new String(
                                        name.getBytes(StandardCharsets.UTF_8),
                                        StandardCharsets.UTF_8)
                                .equals(name)) {
                            // A name UTF-8 cannot carry would be written as another one.
                            throw new IllegalArgumentException("Invalid OpenAPI $ref: " + ref);
                        }
                        names.put(ref, name);
                        pending.add(ref);
                    }
                    copied.put(
                            key,
                            "#/$defs/"
                                    + escaped(
                                            Objects.requireNonNull(names.get(ref))
                                                    .replace("~", "~0")
                                                    .replace("/", "~1")));
                } else if (SCHEMA_MAPS.contains(key)) {
                    final Map<String, Object> children = new LinkedHashMap<>();
                    object(item, key)
                            .forEach(
                                    (name, child) ->
                                            children.put(name, copy(schema(child), depth + 1)));
                    copied.put(key, Collections.unmodifiableMap(children));
                } else if (SCHEMA_ARRAYS.contains(key)) {
                    if (!(item instanceof List<?> children)) {
                        throw new IllegalArgumentException("Schema " + key + " must be an array");
                    }
                    copied.put(
                            key,
                            children.stream()
                                    .map(child -> copy(schema(child), depth + 1))
                                    .toList());
                } else if (SCHEMAS.contains(key)) {
                    copied.put(key, copy(schema(item), depth + 1));
                } else if (key.equals("$id") || key.equals("$dynamicRef")) {
                    throw new IllegalArgumentException(
                            "Unsupported schema rebasing keyword: " + key);
                } else {
                    copied.put(key, item);
                }
            }
            return Collections.unmodifiableMap(copied);
        }
    }
}
