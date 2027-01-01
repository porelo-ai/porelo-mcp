package org.fuin.porelo.mcp;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.JsonException;
import org.jspecify.annotations.Nullable;

/** Forwards tools described by the planner to their REST operations. */
final class PlannerDaemon implements Daemon {

    private static final String HEX = "0123456789ABCDEF";
    private final Planner planner;
    private final Map<String, OpenApiTools.Operation> operations = new LinkedHashMap<>();

    /** The path argument a task's process fills from its principal. */
    static final String PROJECT = "project";

    private final @Nullable Supplier<@Nullable String> project;

    private final Transfers transfers;

    /**
     * Forwards the operations of a description, the project of each call named by the agent.
     *
     * @param planner The planner.
     * @param description Its operations.
     * @param transfers Carries the files.
     */
    PlannerDaemon(Planner planner, OpenApiTools.Description description, Transfers transfers) {
        this(planner, description, transfers, null);
    }

    /**
     * Forwards the operations of a description, each call's {@value #PROJECT} filled by the caller
     * and never taken from the agent.
     *
     * @param planner The planner.
     * @param description Its operations.
     * @param transfers Carries the files.
     * @param project The project every call names, or {@code null} to take it from the agent; it
     *     gives {@code null} while the project is not known.
     */
    PlannerDaemon(
            Planner planner,
            OpenApiTools.Description description,
            Transfers transfers,
            @Nullable Supplier<@Nullable String> project) {
        this.planner = planner;
        this.transfers = transfers;
        this.project = project;
        for (final OpenApiTools.Operation operation : description.operations()) {
            if (operations.put(operation.id(), operation) != null) {
                throw new IllegalArgumentException("Duplicate operationId: " + operation.id());
            }
        }
    }

    /**
     * Calls the operation under its operationId, preserving the planner's answer or refusal.
     *
     * @param method The operationId.
     * @param parameters The MCP arguments.
     * @return An object reply, wrapping non-object bodies under {@code result}; a small picture
     *     stands in it as an {@link Image}.
     */
    @Override
    public Map<String, Object> call(String method, Map<String, Object> parameters) {
        return call(method, parameters, new Cancellation());
    }

    /**
     * As {@link #call(String, Map)}; a cancel ends the signing of a task's request and a file's
     * transfer.
     */
    @Override
    public Map<String, Object> call(
            String method, Map<String, Object> parameters, Cancellation cancellation) {
        final OpenApiTools.Operation operation = operations.get(method);
        if (operation == null) {
            throw invalid("method", "Unknown operationId: " + method);
        }
        final Planner.Request request = request(operation, filled(parameters));
        final Planner.Answer answer;
        try {
            if (operation.body() == OpenApiTools.Body.FILE) {
                if (!(parameters.get(OpenApiTools.FILE) instanceof String file)) {
                    throw invalid(OpenApiTools.FILE, "Expected a string");
                }
                answer = transfers.attach(planner, request, file, cancellation);
            } else if (operation.answersFile()) {
                final Transfers.Fetched fetched = transfers.fetch(planner, request, cancellation);
                if (!fetched.reply().isEmpty()) {
                    return fetched.reply();
                }
                answer = fetched.answer();
            } else {
                answer = planner.call(request, cancellation);
            }
        } catch (Planner.Unavailable ex) {
            throw new CallFailed(ex.reason() + ": " + ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw invalid("path", String.valueOf(ex.getMessage()));
        }
        final @Nullable Object body = parsed(answer.body());
        if (answer.status() < 200 || answer.status() >= 300) {
            final String name =
                    body instanceof Map<?, ?> problem
                                    && problem.get("title") instanceof String title
                                    && !title.isBlank()
                            ? title
                            : "HttpStatus" + answer.status();
            final Map<String, Object> refused = new LinkedHashMap<>();
            refused.put("status", answer.status());
            refused.put("body", body);
            final @Nullable Integer wait = answer.retryAfter();
            if (wait != null) {
                refused.put("retryAfter", wait);
            }
            throw new CallFailed(name, refused);
        }
        if (answer.body().isEmpty()) {
            return Map.of();
        }
        if (body instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            final Map<String, Object> fields = (Map<String, Object>) body;
            return fields;
        }
        final Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("result", body);
        return wrapped;
    }

    @Override
    public Map<String, Object> stream(
            String method,
            Map<String, Object> parameters,
            Consumer<Map<String, Object>> each,
            Cancellation cancellation) {
        final Map<String, Object> reply = call(method, parameters, cancellation);
        each.accept(reply);
        return reply;
    }

    /** The agent's arguments, with the project filled in when the caller fixes it. */
    private Map<String, Object> filled(Map<String, Object> parameters) {
        if (project == null) {
            return parameters;
        }
        if (parameters.containsKey(PROJECT)) {
            throw invalid(PROJECT, "Unknown argument");
        }
        final @Nullable String named = project.get();
        if (named == null) {
            final String why = "the task's project is not known yet";
            throw new CallFailed(
                    Planner.Reason.NOT_SIGNED + ": " + why,
                    new Planner.Unavailable(Planner.Reason.NOT_SIGNED, why, null));
        }
        final Map<String, Object> filled = new LinkedHashMap<>(parameters);
        filled.put(PROJECT, named);
        return filled;
    }

    private static Planner.Request request(
            OpenApiTools.Operation operation, Map<String, Object> arguments) {
        for (final String name : arguments.keySet()) {
            if (!operation.pathArguments().contains(name)
                    && !operation.queryArguments().contains(name)
                    && !(operation.body() == OpenApiTools.Body.JSON && name.equals("body"))
                    && !(operation.body() == OpenApiTools.Body.FILE
                            && name.equals(OpenApiTools.FILE))) {
                throw invalid(name, "Unknown argument");
            }
        }
        for (final String name : operation.requiredArguments()) {
            if (!arguments.containsKey(name)) {
                throw invalid(name, "Missing required argument");
            }
        }
        String path = operation.path();
        for (final String name : operation.pathArguments()) {
            final String segment = scalar(name, arguments.get(name));
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                // Such a segment would send the call to another path than the operation's.
                throw invalid(name, "A path argument is empty, '.' or '..'");
            }
            path = path.replace("{" + name + "}", encode(segment));
        }
        final StringJoiner query = new StringJoiner("&");
        for (final String name : operation.queryArguments()) {
            if (!arguments.containsKey(name)) {
                continue;
            }
            final Object value = arguments.get(name);
            if (value instanceof List<?> values) {
                for (final Object each : values) {
                    query.add(encode(name) + "=" + encode(scalar(name, each)));
                }
            } else {
                query.add(encode(name) + "=" + encode(scalar(name, value)));
            }
        }
        final String target = path + (query.length() == 0 ? "" : "?" + query);
        return new Planner.Request(
                operation.method(),
                target,
                operation.body() == OpenApiTools.Body.JSON && arguments.containsKey("body")
                        ? Json.write(arguments.get("body"))
                        : null,
                operation.path());
    }

    private static String scalar(String name, @Nullable Object value) {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Boolean || value instanceof Number) {
            try {
                return Json.write(value);
            } catch (IllegalArgumentException ex) {
                throw invalid(name, "Value cannot be encoded as JSON: " + ex.getMessage());
            }
        }
        throw invalid(name, "Expected a string, boolean or number");
    }

    private static String encode(String value) {
        final StringBuilder encoded = new StringBuilder();
        for (final byte octet : value.getBytes(StandardCharsets.UTF_8)) {
            final int ch = Byte.toUnsignedInt(octet);
            if ((ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '-'
                    || ch == '.'
                    || ch == '_'
                    || ch == '~') {
                encoded.append((char) ch);
            } else {
                encoded.append('%').append(HEX.charAt(ch >>> 4)).append(HEX.charAt(ch & 15));
            }
        }
        return encoded.toString();
    }

    private static @Nullable Object parsed(String body) {
        try {
            return Json.parseDecimals(body);
        } catch (JsonException ex) {
            return body;
        }
    }

    private static CallFailed invalid(String argument, String why) {
        return new CallFailed("InvalidArgument", Map.of("argument", argument, "why", why));
    }
}
