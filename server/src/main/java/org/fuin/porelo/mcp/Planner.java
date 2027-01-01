package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.jspecify.annotations.Nullable;

/**
 * The planner of this account on this machine, as far as the tools reach it: its description and
 * one REST call over its socket. Finding the socket and, for a task, signing the request happen
 * behind it; what comes out is the planner's own answer.
 */
interface Planner {

    /**
     * The planner's OpenAPI description, as {@code GET /openapi} answers it.
     *
     * @param cancellation Ends the signing of a task's request when cancelled.
     * @return The answer's body, a JSON text.
     * @throws Unavailable When the planner cannot be reached or answers the description with a
     *     status other than 200.
     * @throws CallFailed When it was cancelled before the request was sent.
     */
    String openApi(Cancellation cancellation);

    /**
     * Sends one request and returns the planner's answer, whatever its status.
     *
     * @param request The request.
     * @param cancellation Ends the signing of a task's request when cancelled, and nothing is sent
     *     then; a request already sent runs on.
     * @return The planner's answer.
     * @throws Unavailable When the planner cannot be reached or gives no answer.
     * @throws CallFailed When it was cancelled before the request was sent.
     */
    Answer call(Request request, Cancellation cancellation);

    /**
     * Sends a file as a request's body, read as it is sent, and returns the planner's answer,
     * whatever its status.
     *
     * @param request The request, without a body of its own.
     * @param length The file's bytes, exactly as many as are sent.
     * @param content The file.
     * @param cancellation Ends the transfer when cancelled.
     * @return The planner's answer.
     * @throws Unavailable When the planner cannot be reached or gives no answer.
     */
    Answer attach(Request request, long length, InputStream content, Cancellation cancellation);

    /**
     * Sends one request whose successful answer is a file.
     *
     * @param request The request.
     * @param most The most bytes of the file.
     * @param sink Says where the file goes; asked only once a successful answer's head is there.
     * @param cancellation Ends the transfer when cancelled.
     * @return The planner's answer, whatever its status; its body is empty when the file came.
     * @throws Unavailable When the planner cannot be reached or gives no whole answer.
     */
    Answer fetch(Request request, long most, Sink sink, Cancellation cancellation);

    /** Where a fetched file's bytes go. */
    @FunctionalInterface
    interface Sink {

        /**
         * Chooses where they go.
         *
         * @param given What the answer's head says of the file.
         * @return Where they go; its closing is the caller's.
         * @throws IOException When it cannot be opened.
         */
        OutputStream into(Given given) throws IOException;
    }

    /**
     * What an answer's head says of a file, none of it believed.
     *
     * @param contentType The {@code Content-Type}, empty when absent.
     * @param length The {@code Content-Length}, or {@code null} when absent or no number.
     * @param disposition The {@code Content-Disposition}, or {@code null} when absent.
     * @param from The {@code Content-Location}, empty when absent.
     */
    record Given(
            String contentType, @Nullable Long length, @Nullable String disposition, String from) {}

    /**
     * One request to the planner.
     *
     * @param method The HTTP method, upper case.
     * @param target The raw request target as sent and signed: the path with every parameter filled
     *     in and percent-encoded, then {@code ?} and the raw query when there is one.
     * @param body The JSON body, or {@code null} for none.
     * @param template The path as the description has it, its parameters not filled in; {@code
     *     null} for a request of porelo-mcp's own.
     */
    record Request(String method, String target, @Nullable String body, @Nullable String template) {

        /**
         * A request of porelo-mcp's own.
         *
         * @param method The HTTP method, upper case.
         * @param target The raw request target.
         * @param body The JSON body, or {@code null} for none.
         */
        Request(String method, String target, @Nullable String body) {
            this(method, target, body, null);
        }
    }

    /**
     * The planner's answer to a request.
     *
     * @param status The HTTP status.
     * @param contentType The {@code Content-Type} header, empty when absent.
     * @param body The body as UTF-8 text, empty when absent.
     * @param retryAfter The seconds its {@code Retry-After} header asks to wait, or {@code null}
     *     when it has none that can be believed.
     */
    record Answer(int status, String contentType, String body, @Nullable Integer retryAfter) {}

    /** Why a call reached no answer of the planner's. */
    enum Reason {
        /** No socket, or no planner taking calls on it: nothing was sent. */
        NOT_RUNNING,
        /**
         * The socket, or a directory above it, could have been placed by another account, or its
         * path is too long for a socket.
         */
        SOCKET_REFUSED,
        /** The planner answered 401, for a task even after its run was read again. */
        NOT_ACCEPTED,
        /** Another look is reading the planner's description right now. */
        READING,
        /**
         * The request may have reached the planner, but no answer came within its limit, the
         * connection broke before one, or the answer was larger or other than a planner sends: the
         * planner may still carry it out.
         */
        NO_ANSWER,
        /** The planner answered its description with a status other than 200. */
        NO_DESCRIPTION,
        /** The daemon did not sign a task's request, or its signature or principal is refused. */
        NOT_SIGNED,
        /** The daemon does not say what the task's grant allows, or it allows nothing. */
        NOT_GRANTED
    }

    /** A call that reached no answer of the planner's. */
    final class Unavailable extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Why. */
        private final Reason reason;

        /**
         * Says why.
         *
         * @param reason Why, in one word.
         * @param message Why, in words a person reads, never holding a secret.
         * @param cause What failed underneath, or {@code null}.
         */
        public Unavailable(Reason reason, String message, @Nullable Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        /**
         * Why, in one word.
         *
         * @return The reason.
         */
        public Reason reason() {
            return reason;
        }
    }
}
