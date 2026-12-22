package org.fuin.porelo.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A call to the daemon or the planner that gave no reply: refused, with the refusal's name and
 * parameters as they came, or broken, with neither.
 */
public final class CallFailed extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient @Nullable String refusal;

    private final transient @Nullable Map<String, Object> parameters;

    /**
     * A broken call.
     *
     * @param message What went wrong.
     */
    public CallFailed(String message) {
        super(message);
        this.refusal = null;
        this.parameters = null;
    }

    /**
     * A broken call with what broke it.
     *
     * @param message What went wrong.
     * @param cause What broke it.
     */
    public CallFailed(String message, Throwable cause) {
        super(message, cause);
        this.refusal = null;
        this.parameters = null;
    }

    /**
     * A refused call.
     *
     * @param refusal The refusal's name.
     * @param parameters Its parameters.
     */
    public CallFailed(String refusal, Map<String, Object> parameters) {
        super(refusal + " " + parameters);
        this.refusal = refusal;
        this.parameters = Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }

    /**
     * The refusal's name.
     *
     * @return The name, or {@code null} when the call broke.
     */
    public @Nullable String refusal() {
        return refusal;
    }

    /**
     * The refusal's parameters.
     *
     * @return The parameters, or {@code null} when the call broke.
     */
    public @Nullable Map<String, Object> parameters() {
        return parameters;
    }
}
