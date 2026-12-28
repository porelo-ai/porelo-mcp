package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Hands a fetched file to the task through its own daemon socket, where it appears read only under
 * {@value #FOLDER}. It is held in memory until it is whole, since its first part already names the
 * whole file's SHA-256.
 */
final class TaskFiles implements Destination {

    /** The daemon's call, porelo-mcp's own and never a tool. */
    static final String NAME = "HandInFetched";

    /** Where a task sees the files handed to it. */
    static final String FOLDER = "/porelo/files/";

    /** The most bytes of one part. */
    static final int PART = 2 * 1024 * 1024;

    private static final String OUT_OF_ORDER = "PartOutOfOrder";

    private static final long LOOK_MILLIS = 200;

    private final Asking daemon;

    /** The daemon takes one fetched file at a time from a task and refuses another meanwhile. */
    private final Semaphore turn = new Semaphore(1, true);

    /** Asks the daemon one question, in its ordinary limit. */
    @FunctionalInterface
    interface Asking {

        /**
         * One question and its reply.
         *
         * @param method The call's name.
         * @param parameters The parameters.
         * @param cancellation Ends the question when cancelled.
         * @return The reply.
         * @throws CallFailed When it is refused or none comes.
         */
        Map<String, Object> ask(
                String method, Map<String, Object> parameters, Cancellation cancellation);
    }

    /**
     * Hands in through the given socket.
     *
     * @param daemon The task's own daemon socket.
     */
    TaskFiles(Asking daemon) {
        this.daemon = daemon;
    }

    @Override
    public Landing begin(String name, String from, Cancellation cancellation) {
        return new Held(name, from, cancellation);
    }

    private final class Held extends Landing {

        private final String name;

        private final String from;

        private final Cancellation cancellation;

        private final ByteArrayOutputStream held = new ByteArrayOutputStream();

        Held(String name, String from, Cancellation cancellation) {
            this.name = name;
            this.from = from;
            this.cancellation = cancellation;
        }

        @Override
        public void write(byte[] bytes, int offset, int count) {
            Objects.checkFromIndexSize(offset, count, bytes.length);
            if (count > WorkingFolder.MOST - held.size()) {
                throw WorkingFolder.tooLarge(name);
            }
            held.write(bytes, offset, count);
        }

        @Override
        long written() {
            return held.size();
        }

        @Override
        String keep() {
            try {
                while (!turn.tryAcquire(LOOK_MILLIS, TimeUnit.MILLISECONDS)) {
                    alive();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CallFailed("the call was interrupted before the file was handed in", ex);
            }
            try {
                return handIn();
            } finally {
                turn.release();
            }
        }

        private void alive() {
            if (cancellation.cancelled()) {
                throw new CallFailed("the call was cancelled before the file was handed in");
            }
        }

        private String handIn() {
            final byte[] whole = held.toByteArray();
            final String digest = sha256(whole);
            int offset = 0;
            boolean resumed = false;
            while (true) {
                alive();
                final int end = Math.min(whole.length, offset + PART);
                final Map<String, Object> part = new LinkedHashMap<>();
                part.put("name", name);
                part.put("bytes", whole.length);
                part.put("sha256", digest);
                part.put("offset", offset);
                part.put(
                        "part",
                        Base64.getEncoder().encodeToString(Arrays.copyOfRange(whole, offset, end)));
                part.put("from", from);
                final Map<String, Object> reply;
                try {
                    reply = daemon.ask(NAME, part, cancellation);
                } catch (CallFailed ex) {
                    // The same file broke off before: the daemon says where it goes on, once.
                    final @Nullable Integer received = resumed ? null : received(ex, whole.length);
                    if (received == null) {
                        throw ex.refusal() == null ? notHandedIn(ex) : ex;
                    }
                    resumed = true;
                    offset = received;
                    continue;
                }
                if (reply.get("file") instanceof Map<?, ?> file
                        && file.get("name") instanceof String placed) {
                    return FOLDER + placed;
                }
                if (end == whole.length) {
                    throw new CallFailed(NAME + " took every part and named no file");
                }
                offset = end;
            }
        }

        @Override
        public void close() {
            // Held in memory alone.
        }
    }

    /** A broken call's own message names the daemon's socket, a path of the machine. */
    private static CallFailed notHandedIn(CallFailed ex) {
        return new CallFailed(
                "porelod gave no whole answer to "
                        + NAME
                        + ", so the file may not have reached the task",
                ex);
    }

    /** Where the daemon asks to go on, or {@code null} when it refused otherwise. */
    private static @Nullable Integer received(CallFailed ex, int length) {
        final Map<String, Object> parameters = ex.parameters();
        if (!OUT_OF_ORDER.equals(ex.refusal())
                || parameters == null
                || !(parameters.get("received") instanceof Number number)) {
            return null;
        }
        final BigDecimal at = new BigDecimal(number.toString());
        return at.signum() >= 0 && at.compareTo(BigDecimal.valueOf(length)) < 0
                ? at.intValue()
                : null;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }
}
