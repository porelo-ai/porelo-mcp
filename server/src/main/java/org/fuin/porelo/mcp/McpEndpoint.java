package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.fuin.porelo.contracts.base.Json;
import org.jspecify.annotations.Nullable;

/**
 * The MCP endpoint of one request: its head and body read, the bearer token checked by the server's
 * own test, the message handed to the session and its answer written as JSON or as an event stream.
 */
final class McpEndpoint {

    /** The one path MCP is served on. */
    static final String PATH = "/mcp";

    private final Predicate<@Nullable String> authorized;
    private final McpSession session;
    private final Streams.Registry streaming;

    /**
     * The endpoint of one server.
     *
     * @param authorized Whether an {@code Authorization} header, or none, carries the token.
     * @param session What answers the messages.
     * @param streaming The streams of every connection of the server.
     */
    McpEndpoint(
            Predicate<@Nullable String> authorized,
            McpSession session,
            Streams.Registry streaming) {
        this.authorized = authorized;
        this.session = session;
        this.streaming = streaming;
    }

    /**
     * Answers one request.
     *
     * @param began Told the trace of the tool call the request makes.
     * @return {@code true} when it was answered as a stream, whose watcher still reads the input.
     */
    boolean answer(
            InputStream in,
            OutputStream out,
            Runnable endDeadline,
            Runnable armDeadline,
            Runnable closeClient,
            Streams.Watch watch,
            Consumer<@Nullable String> began)
            throws IOException {
        final HttpRequestHead head;
        try {
            head = HttpRequestHead.read(in);
        } catch (HttpRequestHead.Refused refused) {
            respond(out, refused.status(), null);
            return false;
        }
        if (!authorized.test(head.header("authorization"))) {
            respond(out, 401, null);
            return false;
        }
        if (!head.target().equals(PATH)) {
            respond(out, 404, null);
            return false;
        }
        if (!head.method().equals("POST")) {
            respond(out, 405, null);
            return false;
        }
        final byte[] body;
        try {
            body = head.body(in);
        } catch (HttpRequestHead.Refused refused) {
            respond(out, refused.status(), null);
            return false;
        }
        final String message = new String(body, StandardCharsets.UTF_8);
        final Era era = Era.of(head, message);
        if (era.refusal() != null) {
            respond(out, 400, era.refusal());
            return false;
        }
        final EventStream events = new EventStream(out);
        final Streams streams =
                new Streams(
                        events::send,
                        streaming,
                        takesEvents(head.header("accept")),
                        // The head goes out as the stream starts, before its first reply.
                        events::head,
                        // A cancel also lets go of a write the client no longer reads.
                        closeClient,
                        watch);
        // The deadline bounds the client: its request, and below its taking of the answer. How long
        // the daemon works on a call is the daemon's to bound.
        endDeadline.run();
        final String answered =
                session.handle(
                        message,
                        streams,
                        new Tracing.Caller(head.header(Tracing.TRACEPARENT), began));
        if (streams.started()) {
            // A stream runs until it ends or is cancelled.
            // A client that closes its end - or half-closes it, which MCP clients do not - has
            // stopped the stream. Bytes beyond the request are read away, up to a bound.
            Thread.ofVirtual()
                    .name("mcp-stream-watch")
                    .start(
                            () -> {
                                try {
                                    final byte[] buffer = new byte[8192];
                                    int left = ClientWatch.DISCARDED;
                                    int read;
                                    while (left > 0 && (read = in.read(buffer)) != -1) {
                                        left -= read;
                                    }
                                } catch (IOException ex) {
                                    // Closed: the same.
                                }
                                streams.cancelAll();
                            });
            try {
                streams.awaitAll();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                streams.cancelAll();
                return true;
            }
            // The last chunk goes to a client that takes it, within the deadline; a cancelled
            // stream gets none, though its cancel may still be closing the connection.
            armDeadline.run();
            if (!streams.cancelledAny()) {
                events.end();
            }
            return true;
        }
        armDeadline.run();
        if (answered == null) {
            respond(out, 202, null);
        } else {
            respond(out, era.modern() && Era.refusesTheRequest(answered) ? 400 : 200, answered);
        }
        return false;
    }

    /**
     * Whether an {@code Accept} header takes {@code text/event-stream}: one of its media ranges is
     * that type, in any case, without {@code q=0}.
     *
     * @param accept The header, or {@code null}.
     * @return Whether a stream may be answered.
     */
    static boolean takesEvents(@Nullable String accept) {
        if (accept == null) {
            return false;
        }
        for (final String range : accept.split(",")) {
            final String[] parts = range.split(";");
            if (!parts[0].strip().equalsIgnoreCase("text/event-stream")) {
                continue;
            }
            boolean refused = false;
            for (int i = 1; i < parts.length; i++) {
                final String parameter = parts[i].strip().toLowerCase(java.util.Locale.ROOT);
                if (parameter.startsWith("q=")
                        && parameter.substring(2).strip().matches("0(\\.0{0,3})?")) {
                    refused = true;
                }
            }
            if (!refused) {
                return true;
            }
        }
        return false;
    }

    /** A JSON-RPC error answer to the message with the given id. */
    static String jsonRpcError(@Nullable Object id, int code, String message) {
        final Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("jsonrpc", "2.0");
        error.put("id", id);
        error.put("error", Map.of("code", code, "message", message));
        return Json.write(error);
    }

    private static void respond(OutputStream out, int status, @Nullable String json)
            throws IOException {
        final byte[] body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        final StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        if (json != null) {
            head.append("Content-Type: application/json\r\n");
        }
        if (status == 405) {
            head.append("Allow: POST\r\n");
        }
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 202 -> "Accepted";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 413 -> "Content Too Large";
            case 431 -> "Request Header Fields Too Large";
            default -> "Status";
        };
    }
}
