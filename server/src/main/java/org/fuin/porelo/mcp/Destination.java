package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.OutputStream;

/** Where a fetched file goes: into the working folder, or to the daemon for the task's files. */
@FunctionalInterface
interface Destination {

    /**
     * Refuses when no file can go here at all, before one is asked for.
     *
     * @throws CallFailed When none can.
     */
    default void usable() {}

    /**
     * Starts a file; nothing is seen of it before it is kept.
     *
     * @param name Its name, made harmless by {@link FetchedName}.
     * @param from The address the planner says it was fetched from, empty when it says none.
     * @param cancellation Ends what is under way when cancelled.
     * @return The file, closed in any case.
     * @throws CallFailed When it is refused.
     */
    Landing begin(String name, String from, Cancellation cancellation);

    /** A file on its way; closed before it is kept, it leaves nothing. */
    abstract class Landing extends OutputStream {

        /**
         * Puts the whole file in its place.
         *
         * @return Its path, as the agent reaches it.
         * @throws CallFailed When it is refused.
         */
        abstract String keep();

        /** How many bytes it has. */
        abstract long written();

        @Override
        public void write(int one) throws IOException {
            write(new byte[] {(byte) one}, 0, 1);
        }

        @Override
        public abstract void write(byte[] from, int offset, int count) throws IOException;
    }
}
