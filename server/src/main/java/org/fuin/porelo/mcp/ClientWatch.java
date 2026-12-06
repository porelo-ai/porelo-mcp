package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicBoolean;

/** What a connection's client sent beyond its request: read away, and watched for its close. */
final class ClientWatch {

    /** The most bytes read away after an answer, of what had already arrived. */
    static final int DISCARDED = 64 * 1024;

    private ClientWatch() {}

    /**
     * Watches a client while the daemon works on its call answered once: a client that closes its
     * end cancels the call. Bytes beyond the request are read away, up to a bound, as after an
     * answer. While watched, the channel does not block; the watch's end makes it block again.
     */
    static Streams.Watching watching(SocketChannel client, Cancellation cancellation) {
        final Selector selector;
        try {
            selector = Selector.open();
        } catch (IOException ex) {
            throw new UncheckedIOException("The client's connection cannot be watched", ex);
        }
        final SelectionKey key;
        try {
            client.configureBlocking(false);
            key = client.register(selector, SelectionKey.OP_READ);
        } catch (IOException ex) {
            try {
                selector.close();
            } catch (IOException closing) {
                ex.addSuppressed(closing);
            }
            throw new UncheckedIOException("The client's connection cannot be watched", ex);
        }
        final AtomicBoolean ended = new AtomicBoolean();
        final Thread watcher =
                Thread.ofVirtual()
                        .name("mcp-call-watch")
                        .start(() -> watch(client, selector, ended, cancellation));
        return () -> {
            ended.set(true);
            selector.wakeup();
            try {
                watcher.join();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            key.cancel();
            try {
                selector.close();
                if (client.isOpen()) {
                    client.configureBlocking(true);
                }
            } catch (IOException ex) {
                // A connection that broke meanwhile is closed by its own thread.
                closeQuietly(client);
            }
        };
    }

    private static void watch(
            SocketChannel client,
            Selector selector,
            AtomicBoolean ended,
            Cancellation cancellation) {
        final java.nio.ByteBuffer discard = java.nio.ByteBuffer.allocate(8192);
        int left = DISCARDED;
        try {
            while (!ended.get() && left > 0) {
                selector.select();
                selector.selectedKeys().clear();
                if (ended.get()) {
                    return;
                }
                discard.clear().limit(Math.min(discard.capacity(), left));
                final int read = client.read(discard);
                if (read < 0) {
                    cancellation.cancel();
                    return;
                }
                left -= read;
            }
        } catch (IOException ex) {
            // A connection that broke is a client gone.
            cancellation.cancel();
        }
    }

    /**
     * Reads away, without waiting, what the peer sent beyond the request: closing with unread bytes
     * resets the connection and can drop the answer just sent. At most {@link #DISCARDED} bytes,
     * never read for, and never from a peer that is still sending.
     */
    static void discardArrived(SocketChannel client) throws IOException {
        client.configureBlocking(false);
        final java.nio.ByteBuffer discard = java.nio.ByteBuffer.allocate(8192);
        int left = DISCARDED;
        while (left > 0) {
            discard.clear().limit(Math.min(discard.capacity(), left));
            final int read = client.read(discard);
            if (read <= 0) {
                return;
            }
            left -= read;
        }
    }

    /** Closes a client's connection, which may already be gone. */
    static void closeQuietly(SocketChannel client) {
        try {
            client.close();
        } catch (IOException ex) {
            // Already gone.
        }
    }
}
