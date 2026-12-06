package org.fuin.porelo.mcp;

import org.jspecify.annotations.Nullable;

/**
 * The person's running planner, as far as the tools reach it: its description and one signed REST
 * call. Proving the listener, signing the request and checking the answer's signature happen behind
 * it; what comes out is the planner's own answer.
 */
public interface Planner {

    /**
     * The planner's OpenAPI description, as {@code GET /openapi} answers it.
     *
     * @return The answer's body, a JSON text.
     * @throws Unavailable When the planner cannot be reached, proved or believed, or answers the
     *     description with a status other than 200.
     */
    String openApi();

    /**
     * Sends one request and returns the planner's answer, whatever its status.
     *
     * @param request The request.
     * @return The planner's answer, its signature checked.
     * @throws Unavailable When the planner cannot be reached, proved or believed.
     */
    Answer call(Request request);

    /**
     * One request to the planner.
     *
     * @param method The HTTP method, upper case.
     * @param target The raw request target as sent and signed: the path with every parameter filled
     *     in and percent-encoded, then {@code ?} and the raw query when there is one.
     * @param body The JSON body, or {@code null} for none.
     */
    record Request(String method, String target, @Nullable String body) {}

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

    /** Why a call reached no answer of the planner's that can be believed. */
    enum Reason {
        /** No address file, or no planner listening where it names. */
        NOT_RUNNING,
        /** The address file, or a directory above it, could have been placed by another account. */
        ADDRESS_REFUSED,
        /** The listener did not prove that it holds the token. */
        PROOF_REFUSED,
        /** The planner answered 401 even after the address file was read again. */
        NOT_ACCEPTED,
        /** An answer's {@code Porelo-Answer} did not hold. */
        ANSWER_FORGED,
        /** No connection was made: the request was not sent. */
        UNREACHABLE,
        /** Another look is reading the planner's description right now. */
        READING,
        /**
         * The request may have reached the planner, but no answer came within its limit, the
         * connection broke before one, or the answer was larger than a planner sends: the planner
         * may still carry it out.
         */
        NO_ANSWER,
        /** The planner answered its description with a status other than 200. */
        NO_DESCRIPTION,
        /** The daemon did not sign a task's request, or its signature or principal is refused. */
        NOT_SIGNED,
        /**
         * The planner answered 503 without its proof and with a Retry-After, as it does to a task's
         * call while it verifies as many as it may: the call may be sent again after the wait.
         */
        BUSY
    }

    /** A call that reached no answer of the planner's that can be believed. */
    final class Unavailable extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Why. */
        private final Reason reason;

        /** The seconds to wait before asking again, or {@code null} when none was given. */
        private final @Nullable Integer retryAfter;

        /**
         * Says why.
         *
         * @param reason Why, in one word.
         * @param message Why, in words a person reads, never holding the token.
         * @param cause What failed underneath, or {@code null}.
         */
        public Unavailable(Reason reason, String message, @Nullable Throwable cause) {
            this(reason, message, cause, null);
        }

        /**
         * Says why, with the seconds to wait before asking again.
         *
         * @param reason Why, in one word.
         * @param message Why, in words a person reads, never holding the token.
         * @param cause What failed underneath, or {@code null}.
         * @param retryAfter The seconds to wait, or {@code null}.
         */
        public Unavailable(
                Reason reason,
                String message,
                @Nullable Throwable cause,
                @Nullable Integer retryAfter) {
            super(message, cause);
            this.reason = reason;
            this.retryAfter = retryAfter;
        }

        /**
         * The seconds to wait before asking again.
         *
         * @return The seconds, or {@code null} when none was given.
         */
        public @Nullable Integer retryAfter() {
            return retryAfter;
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
