package org.fuin.porelo.mcp;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.JsonException;
import org.jspecify.annotations.Nullable;

/**
 * Answers MCP's JSON-RPC messages with the daemon's tools, one message at a time, whatever carries
 * them.
 *
 * <p>Every number is read exactly, so a request's {@code id} goes back and an {@code int} argument
 * goes on to the daemon as it came.
 */
public final class McpSession {

    /** The MCP versions answered, newest first; a client offering another gets the newest. */
    static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26");

    /**
     * The MCP versions of the second era, which has no handshake: each request names its version
     * and the client's capabilities in {@code _meta}.
     */
    /** A reply's field holding what the run answered, and the two that say what it is. */
    private static final String RESULT = "result";

    private static final String RESULT_KIND = "resultKind";

    private static final String RESULT_CUT = "resultCut";

    static final List<String> MODERN_VERSIONS = List.of("2026-07-28");

    /** MCP's code for a request naming a version this server does not speak. */
    static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

    /** The {@code _meta} key naming a modern request's version. */
    static final String PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    /** The {@code _meta} key holding a modern request's client capabilities. */
    static final String CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";

    /** How long a client may keep the discovery and the tool list while the tools never change. */
    private static final long TTL_MS = 3_600_000;

    /** JSON-RPC's code for a message that is not JSON. */
    static final int PARSE_ERROR = -32700;

    /** JSON-RPC's code for a message that is no request. */
    static final int INVALID_REQUEST = -32600;

    /** JSON-RPC's code for a method this server does not have. */
    static final int METHOD_NOT_FOUND = -32601;

    /** JSON-RPC's code for parameters a method cannot take, such as a name that is no tool. */
    static final int INVALID_PARAMS = -32602;

    /** JSON-RPC's code for a fault on this side: here, a daemon that could not be reached. */
    static final int INTERNAL_ERROR = -32603;

    private final Toolbox toolbox;
    private final String version;
    private final Tracing tracing;

    /**
     * Serves the daemon's tools, a run's {@code result} shown as the daemon's contract says.
     *
     * @param tools The tools offered, by their order.
     * @param daemon Where a call goes.
     * @param version This program's version, as {@code initialize} names it.
     */
    public McpSession(List<Tool> tools, Daemon daemon, String version) {
        this(tools, daemon, version, true);
    }

    /**
     * Serves the given tools.
     *
     * @param tools The tools offered, by their order.
     * @param daemon Where a call goes.
     * @param version This program's version, as {@code initialize} names it.
     * @param runResults Whether a reply's {@code result} is the daemon's run result, shown first;
     *     another backend's reply is shown whole, as it came.
     */
    public McpSession(List<Tool> tools, Daemon daemon, String version, boolean runResults) {
        this(Toolbox.of(tools, daemon, runResults), version);
    }

    /**
     * Serves the tools of a toolbox, which may change while it runs.
     *
     * @param toolbox The tools and where each call goes.
     * @param version This program's version, as {@code initialize} names it.
     */
    McpSession(Toolbox toolbox, String version) {
        this(toolbox, version, Tracing.NONE);
    }

    /**
     * Serves the tools of a toolbox, each call recorded.
     *
     * @param toolbox The tools and where each call goes.
     * @param version This program's version, as {@code initialize} names it.
     * @param tracing Records the tool calls.
     */
    McpSession(Toolbox toolbox, String version, Tracing tracing) {
        this.toolbox = toolbox;
        this.version = version;
        this.tracing = tracing;
    }

    /** How long a client may keep the discovery and the tool list. */
    private long ttl() {
        return toolbox.changes() ? 0 : TTL_MS;
    }

    /**
     * Answers one message, every call at once and in one answer.
     *
     * @param message One JSON-RPC message.
     * @return The answer, or {@code null} for a notification or a response, which get none.
     */
    public @Nullable String handle(String message) {
        return handle(message, null);
    }

    /**
     * Answers one message; a call with a progress token runs as a stream of {@code streams}, which
     * sends its progress and its answer itself.
     *
     * @param message One JSON-RPC message.
     * @param streams Where streamed calls run, or {@code null} to answer every call at once.
     * @return The answer, or {@code null} for a notification, a response, or a call that streams.
     */
    @Nullable String handle(String message, @Nullable Streams streams) {
        return handle(message, streams, Tracing.Caller.NONE);
    }

    /**
     * Answers one message, as {@link #handle(String, Streams)} does, of a known caller.
     *
     * @param message One JSON-RPC message.
     * @param streams Where streamed calls run, or {@code null} to answer every call at once.
     * @param caller The trace that came with it.
     * @return As above.
     */
    @Nullable String handle(String message, @Nullable Streams streams, Tracing.Caller caller) {
        final Object parsed;
        try {
            parsed = Json.parseDecimals(message);
        } catch (JsonException ex) {
            return error(null, PARSE_ERROR, "Not JSON: " + ex.getMessage());
        }
        if (!(parsed instanceof Map<?, ?> request)) {
            return error(null, INVALID_REQUEST, "A message must be one JSON object");
        }
        // Only a string or a number is an id to answer with; anything else is answered with null.
        final Object given = request.get("id");
        final @Nullable Object id =
                given instanceof String || given instanceof Number ? given : null;
        if (!(request.get("method") instanceof String method)) {
            // A response to something this server asked; it asks nothing, so it is dropped.
            return request.containsKey("result") || request.containsKey("error")
                    ? null
                    : error(id, INVALID_REQUEST, "The message names no method");
        }
        if (!"2.0".equals(request.get("jsonrpc"))) {
            return request.containsKey("id")
                    ? error(id, INVALID_REQUEST, "jsonrpc must be \"2.0\"")
                    : null;
        }
        if (!request.containsKey("id")) {
            if (request.get("params") instanceof Map<?, ?> notified
                    && notified.get("_meta") instanceof Map<?, ?> meta
                    && meta.containsKey(PROTOCOL_VERSION)
                    && !MODERN_VERSIONS.contains(meta.get(PROTOCOL_VERSION))) {
                // A notification of a version not spoken is not understood, so it changes nothing.
                return null;
            }
            if (streams != null
                    && "notifications/cancelled".equals(method)
                    && request.get("params") instanceof Map<?, ?> cancelled
                    && cancelled.get("requestId") instanceof Object requestId
                    && (requestId instanceof String || requestId instanceof Number)) {
                streams.cancel(requestId);
            }
            return null;
        }
        if (id == null) {
            return error(null, INVALID_REQUEST, "The id must be a string or a number");
        }
        final Object params = request.get("params");
        if (params != null && !(params instanceof Map<?, ?>)) {
            return error(id, INVALID_PARAMS, "params must be an object");
        }
        @SuppressWarnings("unchecked")
        final Map<String, Object> parameters =
                params == null ? Map.of() : (Map<String, Object>) params;
        if (isModern(parameters)) {
            return modern(
                    id,
                    method,
                    parameters,
                    parameters.get("_meta") instanceof Map<?, ?> meta ? meta : Map.of(),
                    streams,
                    caller);
        }
        return switch (method) {
            case "initialize" -> result(id, initialize(parameters));
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", listed()));
            case "tools/call" -> call(id, parameters, streams, false, caller);
            default -> error(id, METHOD_NOT_FOUND, "No method '" + method + "'");
        };
    }

    /**
     * A request of the second era: its version and the client's capabilities checked first, then
     * only the methods that era has.
     */
    private @Nullable String modern(
            Object id,
            String method,
            Map<String, Object> parameters,
            Map<?, ?> meta,
            @Nullable Streams streams,
            Tracing.Caller caller) {
        final Object asked = meta.get(PROTOCOL_VERSION);
        if (!(asked instanceof String requested)) {
            return error(id, INVALID_PARAMS, PROTOCOL_VERSION + " must be a string");
        }
        if (!MODERN_VERSIONS.contains(requested)) {
            return unsupported(id, requested);
        }
        if (!(meta.get(CLIENT_CAPABILITIES) instanceof Map<?, ?>)) {
            return error(id, INVALID_PARAMS, CLIENT_CAPABILITIES + " must be an object");
        }
        return switch (method) {
            case "server/discover" -> result(id, complete(discover()));
            case "tools/list" -> {
                final Map<String, Object> listed = new LinkedHashMap<>();
                listed.put("tools", listed());
                listed.put("ttlMs", ttl());
                listed.put("cacheScope", "private");
                yield result(id, complete(listed));
            }
            case "tools/call" -> call(id, parameters, streams, true, caller);
            default ->
                    error(id, METHOD_NOT_FOUND, "No method '" + method + "' in MCP " + requested);
        };
    }

    /**
     * Tells whether a request is of the second era: it names a version or the client's capabilities
     * in {@code _meta}. A bare {@code server/discover} stays the first era's unknown method, which
     * a client of both eras falls back on.
     *
     * @param params Its parameters, or {@code null} when there are none or they are no object.
     * @return {@code true} for a request of {@code 2026-07-28} or another of that era.
     */
    static boolean isModern(@Nullable Map<?, ?> params) {
        return params != null
                && params.get("_meta") instanceof Map<?, ?> meta
                && (meta.containsKey(PROTOCOL_VERSION) || meta.containsKey(CLIENT_CAPABILITIES));
    }

    /**
     * Every version spoken, both eras, newest first.
     *
     * @return The versions.
     */
    static List<String> supportedVersions() {
        final List<String> supported = new java.util.ArrayList<>(MODERN_VERSIONS);
        supported.addAll(VERSIONS);
        return List.copyOf(supported);
    }

    /**
     * The refusal of a version not spoken, naming every version that is, so a client of both eras
     * finds the first one there too.
     *
     * @param id The request's id, or {@code null} for a notification.
     * @param requested The version asked.
     * @return The error.
     */
    static String unsupported(@Nullable Object id, String requested) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("supported", supportedVersions());
        data.put("requested", requested);
        return error(
                id,
                UNSUPPORTED_PROTOCOL_VERSION,
                "This server speaks MCP " + String.join(", ", supportedVersions()),
                data);
    }

    private Map<String, Object> discover() {
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("supportedVersions", supportedVersions());
        result.put("capabilities", Map.of("tools", Map.of()));
        result.put("ttlMs", ttl());
        result.put("cacheScope", "private");
        return result;
    }

    /** A modern result: complete, and naming who answered. */
    private Map<String, Object> complete(Map<String, Object> result) {
        final Map<String, Object> completed = new LinkedHashMap<>();
        completed.put("resultType", "complete");
        completed.putAll(result);
        completed.put(
                "_meta",
                Map.of(
                        "io.modelcontextprotocol/serverInfo",
                        Map.of("name", "porelo-mcp", "version", version)));
        return completed;
    }

    private Map<String, Object> initialize(Map<String, Object> parameters) {
        final Object asked = parameters.get("protocolVersion");
        final String answered =
                asked instanceof String wanted && VERSIONS.contains(wanted)
                        ? wanted
                        : VERSIONS.getFirst();
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", answered);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", "porelo-mcp", "version", version));
        return result;
    }

    private List<Map<String, Object>> listed() {
        return toolbox.tools().stream().map(Tool::listed).toList();
    }

    private @Nullable String call(
            Object id,
            Map<String, Object> parameters,
            @Nullable Streams streams,
            boolean modern,
            Tracing.Caller caller) {
        final Tracing.Arrived arrived = tracing.arrived(caller, parameters.get("_meta"));
        if (!(parameters.get("name") instanceof String name)) {
            arrived.refused(null, String.valueOf(INVALID_PARAMS));
            return error(id, INVALID_PARAMS, "tools/call names no tool");
        }
        final @Nullable Tool tool;
        // A cancel that comes when the tool is found already still ends the call.
        final Cancellation finding;
        try {
            if (streams != null && toolbox.reads(name)) {
                final Found found =
                        streams.within(
                                id,
                                cancellation -> found(name, cancellation),
                                () -> new Found(null, new Cancellation(), true));
                if (found.busy()) {
                    return busy(id, arrived, null);
                }
                tool = found.tool();
                finding = found.cancellation();
            } else {
                finding = new Cancellation();
                tool = toolbox.tool(name, finding);
            }
        } catch (CallFailed ex) {
            arrived.refused(null, ErrorNames.of(ex, toolbox.refusals()));
            return error(id, INTERNAL_ERROR, String.valueOf(ex.getMessage()));
        }
        if (tool == null) {
            arrived.refused(null, String.valueOf(INVALID_PARAMS));
            return error(id, INVALID_PARAMS, "No tool '" + name + "'");
        }
        final Object arguments = parameters.get("arguments");
        if (arguments != null && !(arguments instanceof Map<?, ?>)) {
            arrived.refused(tool, String.valueOf(INVALID_PARAMS));
            return error(id, INVALID_PARAMS, "arguments must be an object");
        }
        @SuppressWarnings("unchecked")
        final Map<String, Object> given =
                arguments == null ? Map.of() : (Map<String, Object>) arguments;
        final Object token =
                parameters.get("_meta") instanceof Map<?, ?> meta
                        ? meta.get("progressToken")
                        : null;
        if (streams != null
                && streams.carries()
                && (token instanceof String || token instanceof Number)) {
            final boolean started =
                    streams.start(
                            id,
                            cancellation -> {
                                finding.onCancel(cancellation::cancel);
                                final String answer =
                                        recorded(
                                                arrived,
                                                tool,
                                                cancellation,
                                                span ->
                                                        stream(
                                                                id,
                                                                tool,
                                                                given,
                                                                token,
                                                                streams,
                                                                cancellation,
                                                                modern,
                                                                span));
                                // A cancelled request gets no answer, as MCP says.
                                streams.send(cancellation, answer);
                            });
            return started ? null : busy(id, arrived, tool);
        }
        if (streams != null) {
            return streams.once(
                    id,
                    cancellation -> {
                        finding.onCancel(cancellation::cancel);
                        return answered(id, tool, given, cancellation, modern, arrived);
                    },
                    () -> busy(id, arrived, tool));
        }
        return answered(id, tool, given, new Cancellation(), modern, arrived);
    }

    /**
     * What was found under a name.
     *
     * @param tool Its tool, if any.
     * @param cancellation What a cancel during the finding cancels.
     * @param busy Whether nothing was looked for, since as many calls run already as may.
     */
    private record Found(@Nullable Tool tool, Cancellation cancellation, boolean busy) {}

    private Found found(String name, Cancellation cancellation) {
        final @Nullable Tool tool = toolbox.tool(name, cancellation);
        if (cancellation.cancelled()) {
            throw new CallFailed(PlannerClient.CANCELLED);
        }
        return new Found(tool, cancellation, false);
    }

    /** Runs a call inside its span, which ends with the call or with its cancel. */
    private static String recorded(
            Tracing.Arrived arrived,
            Tool tool,
            Cancellation cancellation,
            Function<Tracing.Answering, String> call) {
        try (Tracing.Answering span = arrived.begin(tool)) {
            cancellation.onCancel(span::cancelled);
            try {
                return call.apply(span);
            } catch (RuntimeException | Error ex) {
                span.failed(ex.getClass().getSimpleName());
                throw ex;
            }
        }
    }

    /** A call answered once: the daemon's reply, or its refusal. */
    private String answered(
            Object id,
            Tool tool,
            Map<String, Object> given,
            Cancellation cancellation,
            boolean modern,
            Tracing.Arrived arrived) {
        return recorded(
                arrived,
                tool,
                cancellation,
                span -> answered(id, tool, given, cancellation, modern, span));
    }

    private String answered(
            Object id,
            Tool tool,
            Map<String, Object> given,
            Cancellation cancellation,
            boolean modern,
            Tracing.Answering span) {
        final Map<String, Object> reply;
        try {
            reply = toolbox.daemon(tool).call(tool.method(), given, cancellation);
        } catch (CallFailed ex) {
            return failed(id, ex, modern, span);
        }
        return result(id, toolResult(reply, false, modern, toolbox.runResults(tool)));
    }

    private static String busy(Object id, Tracing.Arrived arrived, @Nullable Tool tool) {
        arrived.refused(tool, String.valueOf(INVALID_REQUEST));
        return error(
                id,
                INVALID_REQUEST,
                "At most " + Streams.MAX_STREAMS + " calls run at once, one per request id");
    }

    /** A streamed call: each reply as progress, the last one also the answer. */
    private String stream(
            Object id,
            Tool tool,
            Map<String, Object> given,
            Object token,
            Streams streams,
            Cancellation cancellation,
            boolean modern,
            Tracing.Answering span) {
        final long[] count = {0};
        final Map<String, Object> last;
        try {
            last =
                    toolbox.daemon(tool).stream(
                            tool.method(),
                            given,
                            reply -> streams.send(cancellation, progress(token, ++count[0], reply)),
                            cancellation);
        } catch (CallFailed ex) {
            return failed(id, ex, modern, span);
        }
        return result(id, toolResult(last, false, modern, toolbox.runResults(tool)));
    }

    /** A daemon's refusal as the tool's error, or a broken connection as a protocol error. */
    private String failed(Object id, CallFailed ex, boolean modern, Tracing.Answering span) {
        span.failed(ErrorNames.of(ex, toolbox.refusals()));
        final String refusal = ex.refusal();
        if (refusal == null) {
            return error(id, INTERNAL_ERROR, String.valueOf(ex.getMessage()));
        }
        final Map<String, Object> refused = new LinkedHashMap<>();
        refused.put("error", refusal);
        final Map<String, Object> refusedWith = ex.parameters();
        refused.put("parameters", refusedWith == null ? Map.of() : refusedWith);
        return result(id, toolResult(refused, true, modern, false));
    }

    private static String progress(Object token, long count, Map<String, Object> all) {
        final Map<String, Object> reply = withoutImage(all);
        final Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("progressToken", token);
        parameters.put("progress", count);
        parameters.put("message", Json.write(reply));
        final Map<String, Object> notification = new LinkedHashMap<>();
        notification.put("jsonrpc", "2.0");
        notification.put("method", "notifications/progress");
        notification.put("params", parameters);
        return Json.write(notification);
    }

    /** A reply without the picture in it, which JSON cannot hold. */
    private static Map<String, Object> withoutImage(Map<String, Object> reply) {
        if (!(reply.get(Image.KEY) instanceof Image)) {
            return reply;
        }
        final Map<String, Object> rest = new LinkedHashMap<>(reply);
        rest.remove(Image.KEY);
        return rest;
    }

    private Map<String, Object> toolResult(
            Map<String, Object> reply, boolean isError, boolean modern, boolean runResults) {
        final Map<String, Object> content = withoutImage(reply);
        final Map<String, Object> result = new LinkedHashMap<>();
        final List<Map<String, Object>> shown =
                new java.util.ArrayList<>(
                        isError || !runResults
                                ? List.of(text(Json.write(content)))
                                : texts(content));
        if (reply.get(Image.KEY) instanceof Image image) {
            shown.add(
                    Map.of(
                            "type",
                            "image",
                            "data",
                            Base64.getEncoder().encodeToString(image.bytes()),
                            "mimeType",
                            image.contentType()));
        }
        result.put("content", shown);
        result.put("structuredContent", content);
        result.put("isError", isError);
        return modern ? complete(result) : result;
    }

    /**
     * The texts of a reply: one of the whole reply, or, when it carries the run's {@code result},
     * that result first, said for what it is, and the rest of the reply after it. By the field and
     * not by the method: the daemon's contract says what {@code result} is, wherever it stands.
     */
    private static List<Map<String, Object>> texts(Map<String, Object> reply) {
        if (!(reply.get(RESULT) instanceof String said)) {
            return List.of(text(Json.write(reply)));
        }
        final StringBuilder shown = new StringBuilder();
        final Object kind = reply.get(RESULT_KIND);
        if ("LAST_LINES".equals(kind)) {
            shown.append("The run gave no answer; these are its last lines:\n");
        } else if (kind != null && !"ANSWER".equals(kind)) {
            shown.append("The result is of the kind ").append(kind).append(":\n");
        }
        shown.append(said);
        if (Boolean.TRUE.equals(reply.get(RESULT_CUT))) {
            shown.append("\n[cut: the result was longer than 16 KiB]");
        }
        final Map<String, Object> rest = new LinkedHashMap<>(reply);
        rest.keySet().removeAll(List.of(RESULT, RESULT_KIND, RESULT_CUT));
        return List.of(text(shown.toString()), text(Json.write(rest)));
    }

    private static Map<String, Object> text(String text) {
        return Map.of("type", "text", "text", text);
    }

    private static String result(Object id, Map<String, Object> result) {
        final Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("result", result);
        return Json.write(response);
    }

    private static String error(@Nullable Object id, int code, String message) {
        final Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", Map.of("code", code, "message", message));
        return Json.write(response);
    }

    private static String error(
            @Nullable Object id, int code, String message, Map<String, Object> data) {
        final Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("data", data);
        final Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", error);
        return Json.write(response);
    }
}
