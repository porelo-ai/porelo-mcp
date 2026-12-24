package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Carries files between the planner and where the agent has them, at most {@value #AT_ONCE} at a
 * time in one process. What goes out comes from the working folder alone; what comes in is shown as
 * a picture when it is a small one and goes to its destination otherwise.
 */
final class Transfers {

    /** How many files are under way at once. */
    static final int AT_ONCE = 2;

    private static final long LOOK_MILLIS = 200;

    private final WorkingFolder folder;

    private final Destination destination;

    private final Duration wait;

    private final Semaphore free = new Semaphore(AT_ONCE, true);

    /**
     * Carries files.
     *
     * @param folder Where a file to attach is read.
     * @param destination Where a fetched file goes.
     * @param wait How long a transfer waits for two others.
     */
    Transfers(WorkingFolder folder, Destination destination, Duration wait) {
        this.folder = folder;
        this.destination = destination;
        this.wait = wait;
    }

    /** The files of a person's own folder, taken from it and put into it. */
    static Transfers of(WorkingFolder folder, Duration wait) {
        return new Transfers(folder, folder, wait);
    }

    /** The files of a task, which has no folder here to take one from. */
    static Transfers of(TaskFiles files, Duration wait) {
        return new Transfers(
                WorkingFolder.none("a task has no working folder porelo-mcp could read"),
                files,
                wait);
    }

    /** Sends a file of the working folder. */
    Planner.Answer attach(
            Planner planner, Planner.Request request, String file, Cancellation cancellation) {
        return alone(
                cancellation,
                () -> {
                    try (WorkingFolder.Opened opened = folder.open(file)) {
                        return planner.attach(
                                request, opened.length(), opened.content(), cancellation);
                    }
                });
    }

    /**
     * What a fetch came to.
     *
     * @param answer The planner's answer, its body empty when the file came.
     * @param reply What the agent is told of the file, empty when none came.
     */
    record Fetched(Planner.Answer answer, Map<String, Object> reply) {}

    /** Fetches a file, shown or put in its place once it is whole. */
    Fetched fetch(Planner planner, Planner.Request request, Cancellation cancellation) {
        return alone(
                cancellation,
                () -> {
                    destination.usable();
                    try (Receiving receiving = new Receiving(cancellation)) {
                        final Planner.Answer answer =
                                planner.fetch(request, WorkingFolder.MOST, receiving, cancellation);
                        return new Fetched(answer, receiving.reply());
                    }
                });
    }

    /** Where one fetched file's bytes go, chosen once its headers are there. */
    private final class Receiving implements Planner.Sink, AutoCloseable {

        private final Cancellation cancellation;

        private String name = "";

        private String type = "";

        private String from = "";

        private @Nullable ByteArrayOutputStream shown;

        private Destination.@Nullable Landing landing;

        Receiving(Cancellation cancellation) {
            this.cancellation = cancellation;
        }

        @Override
        public OutputStream into(Planner.Given given) {
            type = FetchedName.type(given.contentType());
            name = FetchedName.of(ContentDisposition.name(given.disposition()), type);
            from = given.from();
            final @Nullable Long length = given.length();
            if (Image.TYPES.contains(type) && length != null && length <= Image.MOST) {
                final ByteArrayOutputStream buffer = new ByteArrayOutputStream(length.intValue());
                shown = buffer;
                return buffer;
            }
            final Destination.Landing begun = destination.begin(name, from, cancellation);
            landing = begun;
            return begun;
        }

        Map<String, Object> reply() throws IOException {
            final Map<String, Object> reply = new LinkedHashMap<>();
            ByteArrayOutputStream picture = shown;
            if (picture != null && !Image.begins(type, picture.toByteArray())) {
                final Destination.Landing begun = destination.begin(name, from, cancellation);
                landing = begun;
                picture.writeTo(begun);
                picture = null;
            }
            final Destination.Landing file = landing;
            if (picture != null) {
                reply.put("name", name);
                reply.put("contentType", type);
                reply.put("size", (long) picture.size());
                reply.put(Image.KEY, new Image(type, picture.toByteArray()));
            } else if (file != null) {
                if (cancellation.cancelled()) {
                    throw new CallFailed("the call was cancelled, and the file is not kept");
                }
                reply.put("path", file.keep());
                reply.put("contentType", type);
                reply.put("size", file.written());
            }
            final String url = address(from);
            if (!url.isEmpty()) {
                reply.put("url", url);
            }
            return reply;
        }

        @Override
        public void close() throws IOException {
            final Destination.Landing file = landing;
            if (file != null) {
                file.close();
            }
        }
    }

    /** An address without its query, which can carry a signature of the tracker, and fragment. */
    private static String address(String from) {
        return from.split("[?#]", 2)[0];
    }

    /** One transfer, which may fail while a file is opened or closed. */
    @FunctionalInterface
    private interface Transfer<T> {
        T run() throws IOException;
    }

    private <T> T alone(Cancellation cancellation, Transfer<T> transfer) {
        reserve(cancellation);
        try {
            return transfer.run();
        } catch (IOException | UncheckedIOException ex) {
            // An exception's text may name a path of the machine.
            throw new CallFailed("a file of this call could not be read, written or closed", ex);
        } finally {
            free.release();
        }
    }

    private void reserve(Cancellation cancellation) {
        final long end = System.nanoTime() + wait.toNanos();
        try {
            while (!free.tryAcquire(LOOK_MILLIS, TimeUnit.MILLISECONDS)) {
                if (cancellation.cancelled()) {
                    throw new CallFailed("the call was cancelled before it was sent");
                }
                if (System.nanoTime() - end >= 0) {
                    throw new CallFailed(
                            AT_ONCE + " other files were under way all the time; nothing was sent");
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CallFailed("the call was interrupted before it was sent", ex);
        }
        if (cancellation.cancelled()) {
            free.release();
            throw new CallFailed("the call was cancelled before it was sent");
        }
    }
}
