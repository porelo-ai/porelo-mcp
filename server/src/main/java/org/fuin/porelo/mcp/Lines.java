package org.fuin.porelo.mcp;

import java.io.PrintStream;
import org.fuin.porelo.telemetry.Log;
import org.jspecify.annotations.Nullable;

/**
 * Where porelo-mcp says what went wrong: each line is printed whole, and only the words given for
 * it are exported, since the whole line may name a path or repeat what a client or a backend sent.
 */
@FunctionalInterface
public interface Lines {

    /**
     * Says one line.
     *
     * @param printed What is printed.
     * @param exported What may leave the machine: fixed words and names of porelo-mcp's own.
     */
    void say(String printed, String exported);

    /**
     * The same lines, exported under a trace.
     *
     * @param trace The text of a {@code traceparent}, or {@code null} for none.
     * @return The lines.
     */
    default Lines under(@Nullable String trace) {
        return this;
    }

    /**
     * Lines that are printed and never exported.
     *
     * @param err Where they are printed.
     * @return The lines.
     */
    static Lines printed(PrintStream err) {
        return (printed, exported) -> {
            err.println(printed);
            err.flush();
        };
    }

    /**
     * Lines printed and exported by a logger.
     *
     * @param log The logger.
     * @return The lines.
     */
    static Lines of(Log log) {
        return new Lines() {
            @Override
            public void say(String printed, String exported) {
                log.line(printed, exported);
            }

            @Override
            public Lines under(@Nullable String trace) {
                return of(log.under(trace));
            }
        };
    }
}
