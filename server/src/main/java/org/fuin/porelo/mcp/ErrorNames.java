package org.fuin.porelo.mcp;

import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.http.CallFailedException;

/**
 * The names a failed call is recorded by. Each comes from a closed set, since a backend's answer
 * could carry any text in the place of a name.
 */
final class ErrorNames {

    /** What stands for a name nobody described. */
    static final String OTHER = "_OTHER";

    /** A call its client cancelled. */
    static final String CANCELLED = "cancelled";

    /** The refusals porelo-mcp makes itself. */
    private static final Set<String> OWN =
            Set.of(
                    "InvalidArgument",
                    "OperationNotGranted",
                    "MethodNotFound",
                    TaskTools.NOT_FOR_AGENTS,
                    WorkingFolder.FILE_REFUSED,
                    WorkingFolder.FILE_EXISTS);

    /** How a planner's refusal without a name is named. */
    private static final Pattern STATUS = Pattern.compile("HttpStatus[1-9][0-9]{2}");

    private ErrorNames() {}

    /**
     * The name of a tool call's failure.
     *
     * @param ex The failure.
     * @param described The refusals the backends' descriptions name.
     * @return The refusal's name, the reason the planner was not reached, or JSON-RPC's code.
     */
    static String of(CallFailed ex, Set<String> described) {
        if (ex.refusal() != null) {
            return refusal(ex.refusal(), described);
        }
        return ex.getCause() instanceof Planner.Unavailable unavailable
                ? unavailable.reason().name()
                : String.valueOf(McpSession.INTERNAL_ERROR);
    }

    /**
     * The name of the failure of one call to the daemon.
     *
     * @param ex The failure.
     * @param described The refusals the daemon's description names.
     * @return The refusal's name, or why there is no whole answer.
     */
    static String ofDaemon(CallFailed ex, Set<String> described) {
        if (ex.refusal() != null) {
            return refusal(ex.refusal(), described);
        }
        return ex.getCause() instanceof CallFailedException broken
                ? broken.why().name()
                : CallFailedException.Why.UNREADABLE.name();
    }

    private static String refusal(String name, Set<String> described) {
        return OWN.contains(name) || described.contains(name) || STATUS.matcher(name).matches()
                ? name
                : OTHER;
    }
}
