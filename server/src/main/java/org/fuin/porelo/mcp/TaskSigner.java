package org.fuin.porelo.mcp;

import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.jspecify.annotations.Nullable;

/**
 * Signs a task's planner requests by its own key, which only the daemon holds: each request's bytes
 * go to {@code SignFor} for the service {@value #SERVICE} on the task's daemon socket, bound to the
 * planner's run by their eighth field, and its armored SSHSIG comes back in {@code
 * Porelo-Task-Signature}. The principal the daemon answers names the task's project, which fills
 * every tool's {@code project}; it must be the one Porelo started this process for, so it never
 * changes.
 */
final class TaskSigner implements PlannerClient.Signer {

    /**
     * The variable Porelo names the served task's principal in, since a container's name may hold a
     * short name of the project or the task.
     */
    static final String TASK_PRINCIPAL = "PORELO_TASK_PRINCIPAL";

    /** The daemon's call that signs for a service the task's project lists. */
    static final String NAME = "SignFor";

    /**
     * The service the planner is signed for, as a project lists it under its top-level {@code
     * signed}.
     */
    static final String SERVICE = "planner";

    /**
     * A task's principal, its project and task in Porelo's own name forms, which hold no {@code _}:
     * so without short names each container names one principal alone.
     */
    private static final Pattern PRINCIPAL =
            Pattern.compile("task:([a-z0-9][a-z0-9-]{0,62}):([a-z0-9](?:[a-z0-9-]*[a-z0-9])?)");

    /** Begins a task's container: then the project, {@code _} and the task. */
    private static final String CONTAINER_PREFIX = "porelo-";

    /** The project whose name and Porelo's are one word, said once in its tasks' containers. */
    private static final String OWN_PROJECT = "porelo";

    private final Daemon daemon;

    private final String container;

    private final @Nullable String expected;

    private volatile @Nullable String principal;

    /**
     * Signs through the given daemon socket.
     *
     * @param daemon The task's own daemon socket.
     * @param container The container of the task this process serves, as {@code --task} names it.
     * @param expected The task's principal as {@link #expected} reads it, or {@code null} to hold
     *     the signed one against the container's name.
     */
    TaskSigner(Daemon daemon, String container, @Nullable String expected) {
        this.daemon = daemon;
        this.container = container;
        this.expected = expected;
    }

    /**
     * The served task's principal, as Porelo names it at the start.
     *
     * @param environment The process's environment.
     * @return The principal, or {@code null} from a Porelo that names none.
     * @throws StartRefused When the value is no task's principal.
     */
    static @Nullable String expected(Map<String, String> environment) throws StartRefused {
        final String given = environment.get(TASK_PRINCIPAL);
        if (given != null && !PRINCIPAL.matcher(given).matches()) {
            throw new StartRefused(TASK_PRINCIPAL + " names no task: " + Json.write(given));
        }
        return given;
    }

    @Override
    public Map<String, String> sign(
            PlannerSignature.Request request, byte[] run, Cancellation cancellation) {
        final byte[] bytes = PlannerSignature.taskRequestBytes(request, run);
        final Map<String, Object> reply;
        try {
            reply =
                    daemon.call(
                            NAME,
                            Map.of(
                                    "service",
                                    SERVICE,
                                    "bytes",
                                    Base64.getEncoder().encodeToString(bytes)),
                            cancellation);
        } catch (CallFailed ex) {
            final String refusal = ex.refusal();
            throw new Planner.Unavailable(
                    Planner.Reason.NOT_SIGNED,
                    refusal == null
                            ? "the daemon was not reached to sign: " + ex.getMessage()
                            : "the daemon refused to sign: "
                                    + refusal
                                    + (ex.parameters() == null || ex.parameters().isEmpty()
                                            ? ""
                                            : " " + Json.write(ex.parameters())),
                    ex);
        }
        if (!(reply.get("signature") instanceof String armored)
                || !(reply.get("principal") instanceof String named)) {
            throw notSigned(NAME + " answered no signature and principal");
        }
        principal(named);
        final String header;
        try {
            header = PlannerSignature.taskHeader(request.time(), request.nonce(), armored);
        } catch (IllegalArgumentException ex) {
            throw notSigned(NAME + " answered " + ex.getMessage());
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
            throw notSigned(NAME + " named the principal " + Json.write(named));
        }
        if (expected != null
                ? !named.equals(expected)
                : !isContainerOf(matched.group(1), matched.group(2))) {
            throw notSigned(
                    NAME
                            + " signed as "
                            + named
                            + ", not as the task "
                            + (expected != null ? expected : container));
        }
        principal = named;
    }

    /** Whether the task served is the one named, by Porelo's own form of a container's name. */
    private boolean isContainerOf(String project, String task) {
        if (project.equals(OWN_PROJECT)) {
            // A task made before the shorter form keeps its name, porelo-<task>.
            return container.equals(OWN_PROJECT + "_" + task)
                    || container.equals(CONTAINER_PREFIX + task);
        }
        return container.equals(CONTAINER_PREFIX + project + "_" + task);
    }

    private static Planner.Unavailable notSigned(String why) {
        return new Planner.Unavailable(Planner.Reason.NOT_SIGNED, why, null);
    }
}
