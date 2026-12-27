package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * MCP streamable HTTP on a Unix socket, for one task: one request per connection, each connection
 * on its own thread with a deadline, the peer's user and the bearer token checked before anything
 * else.
 */
public final class McpHttpServer implements AutoCloseable {

    /**
     * The most connections served at once; the next one waits in the kernel's backlog. Twice the
     * calls, so the ping by which the gateway asks after a silent call has a place beside each.
     */
    static final int MAX_CONNECTIONS = 2 * Streams.MAX_STREAMS;

    private final Path socket;
    private final McpEndpoint endpoint;
    private final Predicate<SocketChannel> peer;
    private final Duration deadline;
    private final Duration patience;
    private final String task;
    private final Lines err;
    private final ServerSocketChannel channel;
    private final Selector selector;
    private final java.util.concurrent.ScheduledThreadPoolExecutor closer;
    private final java.util.concurrent.Semaphore places =
            new java.util.concurrent.Semaphore(MAX_CONNECTIONS);
    private volatile boolean closed;

    /**
     * The streams of every connection, so the id rule and the bound hold for the socket, and a
     * cancel on one connection finds a stream on another.
     */
    private final Streams.Registry streaming = new Streams.Registry();

    /**
     * Binds the socket with mode {@code 0600}.
     *
     * @param socket Where; its place was checked before.
     * @param token What a request must carry.
     * @param session What answers the messages.
     * @param peer Whether a connected peer is the person's own user.
     * @param deadline How long one connection may take, head and body.
     * @param patience How long {@link #serve()} waits, once closed, for answers under way.
     * @param task The task's name, for the lines on standard error.
     * @param err Where a connection that failed by a fault of porelo-mcp's own is named.
     * @throws IOException When the socket cannot be bound or its mode set; nothing is left bound.
     */
    public McpHttpServer(
            Path socket,
            BearerToken token,
            McpSession session,
            Predicate<SocketChannel> peer,
            Duration deadline,
            Duration patience,
            String task,
            Lines err)
            throws IOException {
        this.socket = socket;
        this.endpoint = new McpEndpoint(token::accepts, session, streaming);
        this.peer = peer;
        this.deadline = deadline;
        this.patience = patience;
        this.task = task;
        this.err = err;
        this.closer =
                new java.util.concurrent.ScheduledThreadPoolExecutor(
                        1,
                        work -> Thread.ofPlatform().daemon().name("mcp-deadline").unstarted(work));
        // A finished connection's deadline leaves the queue at once, not when it would have run.
        closer.setRemoveOnCancelPolicy(true);
        this.selector = Selector.open();
        this.channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.configureBlocking(false);
            channel.register(selector, SelectionKey.OP_ACCEPT);
            channel.bind(UnixDomainSocketAddress.of(socket));
        } catch (IOException ex) {
            // The path was not bound, so it is not this server's to remove.
            channel.close();
            selector.close();
            closer.shutdownNow();
            throw ex;
        }
        try {
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException ex) {
            close();
            throw ex;
        }
    }

    /**
     * Whether a peer is the user who owns the socket's directory, by the kernel's credentials.
     *
     * @param owner The directory's owner, checked to be this process's own user.
     * @return The check.
     */
    public static Predicate<SocketChannel> sameUserAs(UserPrincipal owner) {
        return client -> {
            try {
                return client.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED)
                        .user()
                        .equals(owner);
            } catch (IOException | RuntimeException ex) {
                return false;
            }
        };
    }

    /**
     * Accepts connections until closed, each served on a thread of its own, then waits a bounded
     * time for the answers under way, which end with the process.
     *
     * @throws IOException When accepting fails while not closed.
     */
    public void serve() throws IOException {
        try {
            accepting();
            // Every place free: no connection is being served any more.
            places.tryAcquire(MAX_CONNECTIONS, patience.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            // Only now: an answer under way still sets its deadline.
            closer.shutdownNow();
        }
    }

    private void accepting() throws IOException {
        while (!closed) {
            try {
                // Waits for a free place, looking up now and then to see whether it was closed.
                if (!places.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                    continue;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            final SocketChannel client;
            try {
                client = next();
            } catch (IOException ex) {
                places.release();
                if (closed) {
                    return;
                }
                throw ex;
            }
            if (client == null) {
                places.release();
                return;
            }
            // A platform thread, since SIGQUIT's dump leaves out a virtual one that waits.
            Thread.ofPlatform().daemon().name("mcp-connection").start(() -> handle(client));
        }
    }

    /**
     * Waits for the next connection by the selector, whose wake-up is kept when it comes first. A
     * blocked accept can miss the close that should end it, and the process then never exits.
     *
     * @return The connection; {@code null} once closed or interrupted.
     */
    private @Nullable SocketChannel next() throws IOException {
        try {
            while (!closed) {
                selector.select();
                if (closed || Thread.currentThread().isInterrupted()) {
                    // An interrupted thread's select no longer waits, so it would only spin.
                    return null;
                }
                selector.selectedKeys().clear();
                final SocketChannel client = channel.accept();
                if (client != null) {
                    return client;
                }
            }
        } catch (ClosedSelectorException ex) {
            // Closed between the look at it and the wait.
        }
        return null;
    }

    private void handle(SocketChannel client) {
        // The call's span has ended when a fault of its connection is named.
        final AtomicReference<@Nullable String> trace = new AtomicReference<>();
        try (client) {
            serveOne(client, trace::set);
        } catch (IOException ex) {
            // The client closed, broke the connection or ran out of time: its doing, not a fault.
        } catch (UncheckedIOException ex) {
            // A client that closes while its call's watch is set up arrives wrapped: its doing too.
            if (!(ex.getCause() instanceof ClosedChannelException)) {
                failed(ex, trace.get());
            }
        } catch (RuntimeException | Error ex) {
            // An Error too, or the thread's default handler prints its message and causes.
            failed(ex, trace.get());
        } finally {
            places.release();
        }
    }

    /**
     * Names a connection ended by a fault of porelo-mcp's own in one line, by the exception's class
     * and its first frame in porelo-mcp's code, else its top frame, else none. Never its message,
     * which may quote what the client sent.
     */
    private void failed(Throwable ex, @Nullable String trace) {
        final String line =
                "porelo-mcp: "
                        + task
                        + ": connection failed: "
                        + ex.getClass().getName()
                        + where(ex);
        err.under(trace).say(line, line);
    }

    /** The first frame in porelo-mcp's own code, else the top one, else nothing. */
    private static String where(Throwable ex) {
        final StackTraceElement[] frames = ex.getStackTrace();
        for (final StackTraceElement frame : frames) {
            if (frame.getClassName().startsWith(McpHttpServer.class.getPackageName() + ".")) {
                return at(frame);
            }
        }
        return frames.length == 0 ? "" : at(frames[0]);
    }

    /**
     * A frame without its class loader's or module's name, which the JVM and an image differ in.
     */
    private static String at(StackTraceElement frame) {
        return " at "
                + frame.getClassName()
                + "."
                + frame.getMethodName()
                + "("
                + (frame.getFileName() == null ? "Unknown Source" : frame.getFileName())
                + (frame.getLineNumber() > 0 ? ":" + frame.getLineNumber() : "")
                + ")";
    }

    private void serveOne(SocketChannel client, Consumer<@Nullable String> began)
            throws IOException {
        if (!peer.test(client)) {
            // Another user's process gets no answer at all, not even a refusal to learn from.
            return;
        }
        final Deadline timeout = new Deadline(() -> ClientWatch.closeQuietly(client));
        try {
            final boolean streamed =
                    endpoint.answer(
                            Channels.newInputStream(client),
                            Channels.newOutputStream(client),
                            timeout::end,
                            timeout::arm,
                            () -> ClientWatch.closeQuietly(client),
                            cancellation -> ClientWatch.watching(client, cancellation),
                            began);
            client.shutdownOutput();
            if (!streamed) {
                ClientWatch.discardArrived(client);
            }
        } finally {
            timeout.end();
        }
    }

    /**
     * A connection's deadline, armed while the client sends or takes, never while the daemon works.
     */
    private final class Deadline {

        private final Runnable expired;

        private ScheduledFuture<?> pending;

        Deadline(Runnable expired) {
            this.expired = expired;
            this.pending = closer.schedule(expired, deadline.toMillis(), TimeUnit.MILLISECONDS);
        }

        synchronized void end() {
            pending.cancel(false);
        }

        synchronized void arm() {
            pending.cancel(false);
            pending = closer.schedule(expired, deadline.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    /** How many connections could be served now, of {@link #MAX_CONNECTIONS}. */
    int freePlaces() {
        return places.availablePermits();
    }

    /** How many deadlines are queued, for connections not yet done. */
    int pendingDeadlines() {
        return closer.getQueue().size();
    }

    /** Stops accepting and removes the socket's path, which this server bound itself. */
    @Override
    public synchronized void close() {
        if (closed) {
            // Once only: a second removal could take a path another process has bound since.
            return;
        }
        closed = true;
        streaming.shut();
        // The path goes before serve() is woken. One that returns sooner, having seen the mark,
        // closes too before the process exits, and waits here until the path is gone.
        try {
            Files.deleteIfExists(socket);
        } catch (IOException ex) {
            // The path is left; the daemon removes a stale socket before the next start.
        }
        try {
            channel.close();
        } catch (IOException ex) {
            // Closing is all that is left to do.
        }
        try {
            // Wakes serve(), and lets go of the channel's descriptor.
            selector.close();
        } catch (IOException ex) {
            // Closing is all that is left to do.
        }
    }
}
