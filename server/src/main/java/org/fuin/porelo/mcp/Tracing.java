package org.fuin.porelo.mcp;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.http.HttpClient.Header;
import org.fuin.porelo.telemetry.Span;
import org.fuin.porelo.telemetry.SpanStart;
import org.fuin.porelo.telemetry.Telemetry;
import org.jspecify.annotations.Nullable;

/**
 * What is recorded of the tool calls: a span and a duration for each, a span for each request it
 * makes, and which trace they belong to. It is given names alone, never an argument, a result, a
 * request's id or a name a client made up.
 */
final class Tracing {

    /** Records nothing. */
    static final Tracing NONE = new Tracing(Telemetry.off(), Mode.TASKS, null, null);

    /** The header, and the member of a request's {@code _meta}, that name a trace. */
    static final String TRACEPARENT = "traceparent";

    /** The variable that names the trace this process was started in. */
    static final String STARTED_IN = "TRACEPARENT";

    /** The histogram of the tool calls. */
    static final String DURATION = "mcp.server.operation.duration";

    private static final String METHOD = "tools/call";

    private static final String TOOL = "gen_ai.tool.name";

    private static final String MODE = "porelo.mcp.mode";

    private static final String ERROR = "error.type";

    /** What stands for a tool nobody offers. */
    private static final String UNKNOWN = "unknown";

    private final Telemetry telemetry;

    /**
     * The trace of the call this thread runs. A cancel ends the call's span, which is then no
     * longer the library's current one, while the thread may still send a request of the call.
     */
    private final ThreadLocal<@Nullable String> running = new ThreadLocal<>();

    private final Mode mode;

    private final @Nullable String task;

    private final @Nullable String startedIn;

    /** Whom this process serves. */
    enum Mode {
        /** A person's own client, over standard input and output. */
        TASKS("pipe"),
        /** The same, with the planner's tools. */
        PLANNER("pipe"),
        /** One task, over its Unix socket behind Porelo's gateway. */
        SERVE("unix");

        private final String transport;

        Mode(String transport) {
            this.transport = transport;
        }
    }

    /**
     * Who sent a message, as far as its trace goes.
     *
     * @param trace The {@code traceparent} the transport carried beside it, or {@code null}.
     * @param began Told the trace of the call's span, for what is said of the call after it.
     */
    record Caller(@Nullable String trace, Consumer<@Nullable String> began) {

        /** A transport that carries nothing beside the message. */
        static final Caller NONE = new Caller(null, trace -> {});
    }

    /**
     * Records the calls of one process.
     *
     * @param telemetry Where to.
     * @param mode Whom the process serves.
     * @param task The task it serves, or {@code null} for a person's client.
     * @param startedIn The trace the process was started in, or {@code null}.
     */
    Tracing(Telemetry telemetry, Mode mode, @Nullable String task, @Nullable String startedIn) {
        this.telemetry = telemetry;
        this.mode = mode;
        this.task = task;
        this.startedIn = startedIn;
    }

    /**
     * Takes a tool call in. Its duration runs from here, the finding of its tool included, and its
     * span from {@link Arrived#begin}, since a span is named as it starts.
     *
     * @param caller Who sent it.
     * @param meta The request's {@code _meta}, or {@code null}.
     * @return The call, not yet begun.
     */
    Arrived arrived(Caller caller, @Nullable Object meta) {
        final String named =
                meta instanceof Map<?, ?> fields && fields.get(TRACEPARENT) instanceof String text
                        ? text
                        : null;
        // A task chooses what it writes into its message, so that trace is only linked; the header
        // is the gateway's own.
        return mode == Mode.SERVE
                ? new Arrived(caller, caller.trace(), named)
                : new Arrived(caller, named, null);
    }

    /** A tool call that has come in. */
    final class Arrived {

        private final long nanos = System.nanoTime();

        private final Caller caller;

        private final @Nullable String parent;

        private final @Nullable String linked;

        private Arrived(Caller caller, @Nullable String parent, @Nullable String linked) {
            this.caller = caller;
            this.parent = parent;
            this.linked = linked;
        }

        /**
         * Begins the call's span on the thread that runs the call.
         *
         * @param tool The tool, or {@code null} when nobody offers one of the name asked.
         * @return The call's span.
         */
        Answering begin(@Nullable Tool tool) {
            final String name = tool == null ? UNKNOWN : tool.name();
            // Root first: without a caller's trace it stands under none, not under this process's.
            final SpanStart start =
                    telemetry.span(METHOD + " " + name).server().root().parent(parent);
            Stream.of(linked, startedIn).forEach(start::link);
            final Span span = start.start();
            span.put("mcp.method.name", METHOD)
                    .put(TOOL, name)
                    .put("network.transport", mode.transport)
                    .put(MODE, modeName());
            if (task != null) {
                span.put("porelo.task", task);
            }
            running.set(span.trace());
            caller.began().accept(span.trace());
            return new Answering(span, name, nanos);
        }

        /**
         * Records a call that is refused before it runs.
         *
         * @param tool The tool, or {@code null} when nobody offers one of the name asked.
         * @param error The refusal's name.
         */
        void refused(@Nullable Tool tool, String error) {
            try (Answering refused = begin(tool)) {
                refused.failed(error);
            }
        }
    }

    /** The span of a running tool call. It ends once, with the answer or with the cancel. */
    final class Answering implements AutoCloseable {

        private final Span span;

        private final String tool;

        private final long nanos;

        private final AtomicBoolean ended = new AtomicBoolean();

        private volatile @Nullable String error;

        private Answering(Span span, String tool, long nanos) {
            this.span = span;
            this.tool = tool;
            this.nanos = nanos;
        }

        /**
         * Says that the call fails; it ends with {@link #close}.
         *
         * @param name The failure's name.
         */
        void failed(String name) {
            error = name;
        }

        /**
         * Ends the call as cancelled, at once and on any thread: a backend may ignore the cancel.
         */
        void cancelled() {
            end(ErrorNames.CANCELLED);
        }

        @Override
        public void close() {
            running.remove();
            end(error);
        }

        private void end(@Nullable String failure) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            final Map<String, String> by = new HashMap<>(Map.of(TOOL, tool, MODE, modeName()));
            if (failure != null) {
                span.failed(failure);
                by.put(ERROR, failure);
            }
            span.close();
            telemetry.duration(DURATION).record(Duration.ofNanos(System.nanoTime() - nanos), by);
        }
    }

    /**
     * Begins the span of one call to the daemon.
     *
     * @param path The call's route, {@code /<contract>/<Method>}.
     * @return The request's span.
     */
    Outgoing toDaemon(String path) {
        final int slash = path.lastIndexOf('/');
        final Span span = telemetry.span(path.substring(1)).client().parent(running.get()).start();
        span.put("rpc.system", "porelo")
                .put("rpc.service", path.substring(1, Math.max(1, slash)))
                .put("rpc.method", path.substring(slash + 1));
        return new Outgoing(span);
    }

    /**
     * Begins the span of one request to the planner.
     *
     * @param request The request; one without a template is porelo-mcp's own and gets no span.
     * @return The request's span.
     */
    Outgoing toPlanner(Planner.Request request) {
        final String template = request.template();
        if (template == null) {
            return none();
        }
        final Span span =
                telemetry
                        .span(request.method() + " " + template)
                        .client()
                        .parent(running.get())
                        .start();
        span.put("http.request.method", request.method()).put("url.template", template);
        return new Outgoing(span);
    }

    /**
     * A request that is not recorded and carries no trace.
     *
     * @return The request's span.
     */
    static Outgoing none() {
        return new Outgoing(Telemetry.off().current());
    }

    /** The span of one request a tool call makes. */
    static final class Outgoing implements AutoCloseable {

        private final Span span;

        private Outgoing(Span span) {
            this.span = span;
        }

        /**
         * What the request carries.
         *
         * @return The header naming the span, or none.
         */
        List<Header> headers() {
            final String trace = span.trace();
            return trace == null ? List.of() : List.of(new Header(TRACEPARENT, trace));
        }

        /**
         * Says how an HTTP request was answered.
         *
         * @param status The status.
         */
        void answered(int status) {
            span.put("http.response.status_code", status);
            if (status >= 400) {
                span.failed(String.valueOf(status));
            }
        }

        /**
         * Says that the request failed.
         *
         * @param name The failure's name.
         */
        void failed(String name) {
            span.failed(name);
        }

        @Override
        public void close() {
            span.close();
        }
    }

    private String modeName() {
        return mode.name().toLowerCase(Locale.ROOT);
    }
}
