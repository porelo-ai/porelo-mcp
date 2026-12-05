package org.fuin.porelo.mcp;

import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.wire.Json;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.jspecify.annotations.Nullable;

/**
 * Signs a task's planner requests by its own key, which only the daemon holds: each request's bytes
 * go to {@code SignForPlanner} on the task's daemon socket, and its armored SSHSIG comes back in
 * {@code Porelo-Task-Signature}. The principal the daemon answers names the task's project, which
 * fills every tool's {@code project}; it must name the task whose container {@code --task} gives,
 * so it never changes.
 */
final class TaskSigner implements PlannerClient.Signer {

    /** The daemon's method that signs for the planner. */
    static final String METHOD = Commands.INTERFACE + ".SignForPlanner";

    /** The method's name in the interface's description. */
    static final String NAME = "SignForPlanner";

    /**
     * A task's principal, its project and task in Porelo's own name forms, which hold no {@code _}:
     * so each container names one principal alone.
     */
    private static final Pattern PRINCIPAL =
            Pattern.compile("task:([a-z0-9][a-z0-9-]{0,62}):([a-z0-9](?:[a-z0-9-]*[a-z0-9])?)");

    /** How the daemon names a task's container: this prefix, the project, {@code _}, the task. */
    private static final String CONTAINER_PREFIX = "porelo-";

    private final Daemon daemon;

    private final String container;

    private volatile @Nullable String principal;

    /**
     * Signs through the given daemon socket.
     *
     * @param daemon The task's own daemon socket.
     * @param container The container of the task this process serves, as {@code --task} names it.
     */
    TaskSigner(Daemon daemon, String container) {
        this.daemon = daemon;
        this.container = container;
    }

    @Override
    public Map<String, String> sign(PlannerAddress address, PlannerClient.Signed request) {
        final byte[] bytes =
                PlannerSignature.taskRequest(
                        request.method(),
                        request.target(),
                        request.host(),
                        request.contentType(),
                        request.body(),
                        request.time(),
                        request.nonce(),
                        address.token());
        final Map<String, Object> reply;
        try {
            reply = daemon.call(METHOD, Map.of("bytes", Base64.getEncoder().encodeToString(bytes)));
        } catch (VarlinkException ex) {
            final String refusal = ex.getErrorName();
            throw new Planner.Unavailable(
                    Planner.Reason.NOT_SIGNED,
                    refusal == null
                            ? "the daemon was not reached to sign: " + ex.getMessage()
                            : "the daemon refused to sign: "
                                    + refusal
                                    + (ex.getParameters() == null || ex.getParameters().isEmpty()
                                            ? ""
                                            : " " + Json.write(ex.getParameters())),
                    ex);
        }
        if (!(reply.get("signature") instanceof String armored)
                || !(reply.get("principal") instanceof String named)) {
            throw notSigned("SignForPlanner answered no signature and principal");
        }
        principal(named);
        final String header;
        try {
            header = PlannerSignature.taskHeader(request.time(), request.nonce(), armored);
        } catch (IllegalArgumentException ex) {
            throw notSigned("SignForPlanner answered " + ex.getMessage());
        }
        return Map.of(PlannerSignature.TASK_HEADER, header);
    }

    /**
     * The project the task's principal names, once a request was signed.
     *
     * @return The project, or {@code null} before the first signature.
     */
    @Nullable String project() {
        final String known = principal;
        if (known == null) {
            return null;
        }
        final Matcher matched = PRINCIPAL.matcher(known);
        return matched.matches() ? matched.group(1) : null;
    }

    private void principal(String named) {
        final Matcher matched = PRINCIPAL.matcher(named);
        if (!matched.matches()) {
            throw notSigned("SignForPlanner named the principal " + Json.write(named));
        }
        if (!(CONTAINER_PREFIX + matched.group(1) + "_" + matched.group(2)).equals(container)) {
            throw notSigned("SignForPlanner signed as " + named + ", not as the task " + container);
        }
        principal = named;
    }

    private static Planner.Unavailable notSigned(String why) {
        return new Planner.Unavailable(Planner.Reason.NOT_SIGNED, why, null);
    }
}
