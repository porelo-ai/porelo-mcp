package org.fuin.porelo.mcp;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.client.PlannerAddress;

/**
 * Reads this account's planner address through the planner's own client, which holds the file's
 * form and the checks the window holds it to; this side only names the runtime directory and the
 * account.
 */
final class PlannerAddresses {

    private PlannerAddresses() {}

    /**
     * Reads the address file of this account's planner.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @return The address.
     * @throws Planner.Unavailable {@code NOT_RUNNING} when there is no file, {@code
     *     ADDRESS_REFUSED} when it, or a directory above it, could have been placed by another
     *     account or is not as the planner writes it.
     */
    static PlannerAddress read(Map<String, String> environment) {
        final long own;
        try {
            own = SocketPlace.ownUid();
        } catch (IOException | RuntimeException ex) {
            throw refused("this account's uid is unknown: " + ex.getMessage(), ex);
        }
        final String given = environment.getOrDefault("XDG_RUNTIME_DIR", "");
        final Path runtime;
        try {
            runtime = Path.of(given.isEmpty() ? "/run/user/" + own : given);
        } catch (InvalidPathException ex) {
            throw refused("XDG_RUNTIME_DIR is no usable path: " + ex.getReason(), ex);
        }
        return read(runtime, own);
    }

    /**
     * Reads the address file under a runtime directory, checked against an account.
     *
     * @param runtime The runtime directory.
     * @param own The account's uid.
     * @return The address.
     * @throws Planner.Unavailable As {@link #read(Map)}.
     */
    static PlannerAddress read(Path runtime, long own) {
        try {
            return PlannerAddress.read(runtime, own);
        } catch (PlannerAddress.Unreadable ex) {
            throw new Planner.Unavailable(
                    switch (ex.reason()) {
                        case NOT_RUNNING -> Planner.Reason.NOT_RUNNING;
                        case REFUSED -> Planner.Reason.ADDRESS_REFUSED;
                    },
                    Objects.requireNonNullElse(
                            ex.getMessage(), "the planner's address cannot be read"),
                    ex);
        }
    }

    private static Planner.Unavailable refused(String why, Throwable cause) {
        return new Planner.Unavailable(
                Planner.Reason.ADDRESS_REFUSED, "the planner's address is refused: " + why, cause);
    }
}
