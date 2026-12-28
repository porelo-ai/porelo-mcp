package org.fuin.porelo.mcp;

import dev.failsafe.CircuitBreaker;
import dev.failsafe.Execution;
import dev.failsafe.RetryPolicy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.CallFailedException.Why;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * Stands between the calls and a daemon that is not there: a call that never left is tried again
 * for a while, and once several calls in a row had no answer the next ones are refused at once,
 * until one that is let through is answered.
 */
final class DaemonGuard {

    /** How long a call that never left is tried again, before the services factor. */
    static final Duration TRYING = Duration.ofSeconds(10);

    /** The first pause between two tries, before the retries factor. */
    private static final Duration FIRST_PAUSE = Duration.ofMillis(200);

    /** The longest pause between two tries, before the retries factor. */
    private static final Duration LONGEST_PAUSE = Duration.ofSeconds(2);

    /** How much a pause varies, so that calls that failed together do not come back together. */
    private static final double JITTER = 0.2;

    /** After how many calls in a row without an answer the next ones are refused. */
    static final int FAILURES = 5;

    /** How long they are refused before one is let through, before the retries factor. */
    static final Duration REFUSING = Duration.ofSeconds(10);

    private final String daemon;

    private final @Nullable RetryPolicy<Object> retry;

    private final Lines lines;

    /** Used only under this object's lock, so that what it was before a change is known. */
    private final CircuitBreaker<Object> breaker;

    /** The one call let through to a daemon taken to be down; only it speaks for that trial. */
    private @Nullable Admission trial;

    /** The breaker's changes not said yet, in their order. */
    private final Queue<String> changes = new ConcurrentLinkedQueue<>();

    private int failed;

    private String lastFailure = "";

    private DaemonGuard(
            String daemon, LimitFactors limits, @Nullable RetryPolicy<Object> retry, Lines lines) {
        this.daemon = daemon;
        this.retry = retry;
        this.lines = lines;
        this.breaker =
                CircuitBreaker.builder()
                        .withFailureThreshold(FAILURES)
                        .withSuccessThreshold(1)
                        .withDelay(limits.retryPause(REFUSING))
                        .build();
    }

    /**
     * A guard that tries again.
     *
     * @param daemon The daemon's socket, for the words of a refusal.
     * @param limits The factors the pauses and limits follow.
     * @param lines Where failed tries and the breaker's changes are said.
     */
    static DaemonGuard trying(String daemon, LimitFactors limits, Lines lines) {
        final Duration trying = limits.services(TRYING);
        // The two factors are independent, and Failsafe refuses a pause as long as all the tries.
        final Duration longest = shorter(limits.retryPause(LONGEST_PAUSE), trying.dividedBy(2));
        final Duration first = shorter(limits.retryPause(FIRST_PAUSE), longest.dividedBy(2));
        return new DaemonGuard(
                daemon,
                limits,
                RetryPolicy.builder()
                        .withMaxRetries(-1)
                        .withMaxDuration(trying)
                        .withBackoff(first, longest)
                        .withJitter(JITTER)
                        .build(),
                lines);
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    /** A guard that tries once and says nothing, for a question whether the daemon is there. */
    static DaemonGuard once(String daemon, LimitFactors limits) {
        return new DaemonGuard(daemon, limits, null, (printed, exported) -> {});
    }

    /** One try of a call, given how long it may still take. */
    @FunctionalInterface
    interface Try<T> {
        T within(Duration left) throws CallFailedException;
    }

    /**
     * Lets a call through, or refuses it while the daemon is taken to be down.
     *
     * @return The admission, closed when the call ends.
     * @throws CallFailed When it is refused; nothing was sent.
     */
    synchronized Admission admit() {
        if (breaker.tryAcquirePermit()) {
            final Admission admission = new Admission();
            if (breaker.isHalfOpen()) {
                trial = admission;
            }
            return admission;
        }
        throw new CallFailed(
                "The daemon at "
                        + daemon
                        + " gave no answer to "
                        + failed
                        + " calls in a row and is asked again "
                        + (breaker.isOpen()
                                ? "in " + seconds(breaker.getRemainingDelay()) + " seconds"
                                : "by another call just now")
                        + "; the last failure: "
                        + lastFailure
                        + "; the call was not sent");
    }

    /** One call let through, which tells the guard once whether the daemon answered it. */
    final class Admission implements AutoCloseable {

        private boolean told;

        /** The daemon answered, whatever it said; what happens to the call later says nothing. */
        void answered() {
            synchronized (DaemonGuard.this) {
                if (told) {
                    return;
                }
                told = true;
                failed = 0;
                if (!breaker.isClosed()) {
                    breaker.close();
                    trial = null;
                    changes.add("porelod answers again");
                } else {
                    breaker.recordSuccess();
                }
            }
            sayChanges();
        }

        private void unanswered(String why) {
            synchronized (DaemonGuard.this) {
                // One sent before the daemon was taken to be down says nothing new about it.
                if (told || trial != this && !breaker.isClosed()) {
                    return;
                }
                told = true;
                failed++;
                lastFailure = why;
                breaker.recordFailure();
                if (breaker.isOpen()) {
                    trial = null;
                    changes.add("porelod gives no answer, calls are refused for now");
                }
            }
            sayChanges();
        }

        /** Gives a trial that ended without a word about the daemon, by a cancel, to the next. */
        @Override
        public void close() {
            synchronized (DaemonGuard.this) {
                if (!told && trial == this) {
                    // Failsafe hands no permit back; a new half-open state has a new one.
                    breaker.open();
                    breaker.halfOpen();
                    trial = null;
                }
                told = true;
            }
        }

        /**
         * Runs a call, again while it never left, until its limit, the time for tries or a cancel
         * ends that.
         *
         * @param name The call's name.
         * @param limit How long all tries and the pauses between them may take.
         * @param cancellation Ends a pause at once.
         * @param call One try.
         * @return What the call gave.
         * @throws CallFailedException The last try's failure.
         */
        <T> T tried(String name, Duration limit, Cancellation cancellation, Try<T> call)
                throws CallFailedException {
            final long begun = System.nanoTime();
            final @Nullable Execution<Object> execution =
                    retry == null ? null : Execution.of(retry);
            for (int number = 1; ; number++) {
                final long at = System.nanoTime();
                try {
                    return call.within(limit.minusNanos(at - begun));
                } catch (CallFailedException ex) {
                    if (cancellation.cancelled() || ex.why() == Why.CLOSED) {
                        throw ex;
                    }
                    final long now = System.nanoTime();
                    final @Nullable Duration pause =
                            execution == null
                                    ? null
                                    : pause(ex, execution, limit.minusNanos(now - begun));
                    said(name, number, Duration.ofNanos(now - at), ex, pause);
                    if (pause == null) {
                        if (ex.why() == Why.UNREADABLE || ex.why() == Why.TOO_LARGE) {
                            answered();
                        } else {
                            unanswered(words(ex));
                        }
                        throw ex;
                    }
                    // A thread woken late has no time left, and sends nothing any more.
                    if (!cancellation.pause(pause)
                            || limit.minusNanos(System.nanoTime() - begun).toMillis() < 1) {
                        throw ex;
                    }
                }
            }
        }
    }

    /** How long to wait before the next try, or {@code null} when there is none. */
    private static @Nullable Duration pause(
            CallFailedException ex, Execution<Object> execution, Duration left) {
        if (ex.written() || ex.why() != Why.NOT_CONNECTED) {
            return null;
        }
        execution.recordException(ex);
        if (execution.isComplete() || execution.getDelay().compareTo(left) >= 0) {
            return null;
        }
        return execution.getDelay();
    }

    private void said(
            String name,
            int number,
            Duration took,
            CallFailedException ex,
            @Nullable Duration pause) {
        lines.say(
                name
                        + ": try "
                        + number
                        + " failed after "
                        + took.toMillis()
                        + " ms: "
                        + words(ex)
                        + (pause == null
                                ? ""
                                : "; the next one follows in " + pause.toMillis() + " ms"),
                name + ": a try failed: " + ex.why());
    }

    /** Says the changes in their order, and never under the lock a call needs to be let through. */
    private void sayChanges() {
        synchronized (changes) {
            for (String change = changes.poll(); change != null; change = changes.poll()) {
                lines.say(change, change);
            }
        }
    }

    /** What went wrong, in words that quote nothing a daemon answered. */
    private static String words(CallFailedException ex) {
        if (ex.why() != Why.NOT_CONNECTED) {
            return ex.why().toString();
        }
        Throwable last = ex;
        while (last.getCause() != null) {
            last = last.getCause();
        }
        return last == ex || last.getMessage() == null
                ? ex.why().toString()
                : ex.why() + " (" + last.getMessage() + ")";
    }

    /** A duration in seconds, as a person reads it. */
    static String seconds(Duration duration) {
        return BigDecimal.valueOf(duration.toMillis(), 3).stripTrailingZeros().toPlainString();
    }
}
