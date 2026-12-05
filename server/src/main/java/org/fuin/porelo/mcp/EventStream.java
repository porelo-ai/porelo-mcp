package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * An answer as server-sent events in chunks, which porelo's gateway needs to frame it: its head
 * written with the first event, each message one {@code data:} line and an empty line in a chunk of
 * its own, and the last chunk its end.
 */
final class EventStream {

    private static final byte[] CRLF = {'\r', '\n'};

    private final OutputStream out;
    private boolean headWritten;

    EventStream(OutputStream out) {
        this.out = out;
    }

    /** Writes the head, once; a stream cancelled before its first reply still answers 200. */
    synchronized void head() {
        if (headWritten) {
            return;
        }
        headWritten = true;
        try {
            out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                    + "Transfer-Encoding: chunked\r\n"
                                    + "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ex) {
            // The client is gone; the first event's write says so to the stream.
        }
    }

    /** Writes one message as an event in a chunk; {@code false} when the client is gone. */
    synchronized boolean send(String json) {
        head();
        try {
            // Json.write escapes every line break inside a string, so one message is one line.
            final byte[] event = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
            out.write(
                    (Integer.toHexString(event.length) + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            out.write(event);
            out.write(CRLF);
            out.flush();
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    /** Writes the last chunk, so the stream ends framed; a client already gone is let go. */
    synchronized void end() {
        head();
        try {
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ex) {
            // The client is gone; there is nobody to end it for.
        }
    }
}
