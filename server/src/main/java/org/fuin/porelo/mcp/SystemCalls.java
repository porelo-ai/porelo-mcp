package org.fuin.porelo.mcp;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;

/**
 * The Linux calls the working folder's guard rests on, which Java's own file API does not offer:
 * opening and making beneath a folder's descriptor without following a link, and moving without
 * replacing. Numbers and layouts are those of Linux on x86-64 and on arm64, the platforms
 * porelo-mcp is built for; {@link #DIRECTORY} alone differs between them. A new shape of a call
 * needs its entry in the native image's metadata.
 */
final class SystemCalls {

    static final int WRITE_ONLY = 1;
    static final int CREATE = 0100;
    static final int EXCLUSIVE = 0200;
    static final int NOT_BLOCKING = 04000;
    static final int DIRECTORY = directory(System.getProperty("os.arch"));
    static final int PATH_ONLY = 010000000;
    private static final int CLOSE_ON_EXEC = 02000000;

    static final int ENOENT = 2;
    static final int EEXIST = 17;
    static final int EXDEV = 18;
    static final int ENOTDIR = 20;
    static final int ENOSYS = 38;
    static final int ELOOP = 40;
    private static final int EINTR = 4;

    /** Beneath the folder alone, over no mount and through no link, a magic one neither. */
    private static final long RESOLVE = 0x01 | 0x02 | 0x04 | 0x08;

    /** No link and no magic link; for the folder itself, whose path is absolute. */
    private static final long RESOLVE_NO_LINKS = 0x02 | 0x04;

    private static final long OPENAT2 = 437;
    private static final int AT_FDCWD = -100;
    private static final int AT_EMPTY_PATH = 0x1000;
    private static final int RENAME_NOREPLACE = 1;
    private static final int STATX_TYPE_LINKS_SIZE = 0x1 | 0x4 | 0x200;
    private static final int STATX_BYTES = 256;
    private static final int TYPE = 0170000;
    private static final int REGULAR = 0100000;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MemoryLayout STATE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO =
            STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;

    /** glibc has no function for openat2, so it goes through {@code syscall}. */
    private static final MethodHandle SYSCALL =
            LINKER.downcallHandle(
                    symbol("syscall"),
                    FunctionDescriptor.of(
                            LONG, LONG, LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS, LONG),
                    Linker.Option.captureCallState("errno"),
                    Linker.Option.firstVariadicArg(1));

    private static final MethodHandle STATX =
            handle(
                    "statx",
                    FunctionDescriptor.of(
                            INT, INT, ValueLayout.ADDRESS, INT, INT, ValueLayout.ADDRESS));
    private static final MethodHandle RENAMEAT2 =
            handle(
                    "renameat2",
                    FunctionDescriptor.of(
                            INT, INT, ValueLayout.ADDRESS, INT, ValueLayout.ADDRESS, INT));
    private static final MethodHandle UNLINKAT =
            handle("unlinkat", FunctionDescriptor.of(INT, INT, ValueLayout.ADDRESS, INT));
    private static final MethodHandle MKDIRAT =
            handle("mkdirat", FunctionDescriptor.of(INT, INT, ValueLayout.ADDRESS, INT));
    private static final MethodHandle READ =
            handle("read", FunctionDescriptor.of(LONG, INT, ValueLayout.ADDRESS, LONG));
    private static final MethodHandle WRITE =
            handle("write", FunctionDescriptor.of(LONG, INT, ValueLayout.ADDRESS, LONG));
    private static final MethodHandle CLOSE = handle("close", FunctionDescriptor.of(INT, INT));

    private SystemCalls() {}

    /**
     * The kernel's {@code O_DIRECTORY}; x86-64's number means {@code O_DIRECT} on arm64.
     *
     * @param architecture The architecture as Java names it.
     * @return The number.
     */
    static int directory(String architecture) {
        return switch (architecture) {
            case "amd64" -> 0200000;
            case "aarch64" -> 0200000;
            default ->
                    throw new IllegalStateException(
                            "porelo-mcp knows no system calls for " + architecture);
        };
    }

    /** A call the kernel refused; its message names the call and the number alone. */
    static final class Refused extends IOException {

        private static final long serialVersionUID = 1L;

        private final int errno;

        Refused(String call, int errno) {
            super(call + " failed with errno " + errno);
            this.errno = errno;
        }

        int errno() {
            return errno;
        }
    }

    /**
     * What an open descriptor leads to.
     *
     * @param regular Whether it is a regular file.
     * @param links How many names it has.
     * @param size Its bytes.
     */
    record Status(boolean regular, long links, long size) {}

    @FunctionalInterface
    private interface Call {
        long in(Arena arena, MemorySegment state) throws Throwable;
    }

    /** Opens a folder by its absolute path, no part of which may be a link. */
    static int folder(String path) throws IOException {
        return open(AT_FDCWD, path, PATH_ONLY | DIRECTORY, 0, RESOLVE_NO_LINKS);
    }

    /**
     * Opens a relative path beneath a folder's descriptor.
     *
     * @param folder The folder's descriptor.
     * @param path The path.
     * @param flags How; it is always closed on exec.
     * @param mode The new file's mode, 0 when none is made.
     * @return The descriptor.
     * @throws Refused When the kernel refuses it, {@link #ENOSYS} from one that lacks the call.
     */
    static int beneath(int folder, String path, int flags, int mode) throws IOException {
        return open(folder, path, flags, mode, RESOLVE);
    }

    private static int open(int folder, String path, int flags, int mode, long resolve)
            throws IOException {
        return (int)
                call(
                        "openat2",
                        (arena, state) -> {
                            final MemorySegment how = arena.allocate(LONG, 3);
                            how.setAtIndex(LONG, 0, flags | CLOSE_ON_EXEC);
                            how.setAtIndex(LONG, 1, mode);
                            how.setAtIndex(LONG, 2, resolve);
                            return (long)
                                    SYSCALL.invokeExact(
                                            state,
                                            OPENAT2,
                                            (long) folder,
                                            arena.allocateFrom(path),
                                            how,
                                            how.byteSize());
                        });
    }

    /** What a descriptor leads to, asked of the descriptor and never of a path. */
    static Status status(int descriptor) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment status = arena.allocate(STATX_BYTES, Long.BYTES);
            call(
                    "statx",
                    (inner, state) ->
                            (int)
                                    STATX.invokeExact(
                                            state,
                                            descriptor,
                                            inner.allocateFrom(""),
                                            AT_EMPTY_PATH,
                                            STATX_TYPE_LINKS_SIZE,
                                            status));
            return new Status(
                    (status.get(ValueLayout.JAVA_SHORT, 28) & TYPE) == REGULAR,
                    Integer.toUnsignedLong(status.get(INT, 16)),
                    status.get(LONG, 40));
        }
    }

    /** Moves a name within a folder; {@link #EEXIST} when the new name is there in any form. */
    static void move(int folder, String from, String to) throws IOException {
        call(
                "renameat2",
                (arena, state) ->
                        (int)
                                RENAMEAT2.invokeExact(
                                        state,
                                        folder,
                                        arena.allocateFrom(from),
                                        folder,
                                        arena.allocateFrom(to),
                                        RENAME_NOREPLACE));
    }

    /** Makes a folder of one name in a folder; {@link #EEXIST} when the name is there. */
    static void make(int folder, String name, int mode) throws IOException {
        call(
                "mkdirat",
                (arena, state) ->
                        (int) MKDIRAT.invokeExact(state, folder, arena.allocateFrom(name), mode));
    }

    /** Removes a file's name from a folder. */
    static void remove(int folder, String name) throws IOException {
        call(
                "unlinkat",
                (arena, state) ->
                        (int) UNLINKAT.invokeExact(state, folder, arena.allocateFrom(name), 0));
    }

    /** Reads up to {@code length} bytes; 0 at the end. */
    static int read(int descriptor, byte[] into, int offset, int length) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment buffer = arena.allocate(length);
            final int read =
                    (int)
                            call(
                                    "read",
                                    (inner, state) ->
                                            (long)
                                                    READ.invokeExact(
                                                            state,
                                                            descriptor,
                                                            buffer,
                                                            (long) length));
            MemorySegment.copy(buffer, ValueLayout.JAVA_BYTE, 0, into, offset, read);
            return read;
        }
    }

    /** Writes every byte. */
    static void write(int descriptor, byte[] from, int offset, int length) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment buffer = arena.allocate(length);
            MemorySegment.copy(from, offset, buffer, ValueLayout.JAVA_BYTE, 0, length);
            long done = 0;
            while (done < length) {
                final MemorySegment left = buffer.asSlice(done);
                done +=
                        call(
                                "write",
                                (inner, state) ->
                                        (long)
                                                WRITE.invokeExact(
                                                        state, descriptor, left, left.byteSize()));
            }
        }
    }

    /** Closes a descriptor, once; Linux frees it whatever the call answers. */
    static void close(int descriptor) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment state = arena.allocate(STATE);
            if ((int) CLOSE.invokeExact(state, descriptor) < 0) {
                final int errno = (int) ERRNO.get(state, 0L);
                if (errno != EINTR) {
                    throw new Refused("close", errno);
                }
            }
        } catch (IOException | RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IOException("close cannot be called", ex);
        }
    }

    /** Makes a call, again when a signal broke it off. */
    private static long call(String name, Call call) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment state = arena.allocate(STATE);
            while (true) {
                final long answer = call.in(arena, state);
                if (answer >= 0) {
                    return answer;
                }
                final int errno = (int) ERRNO.get(state, 0L);
                if (errno != EINTR) {
                    throw new Refused(name, errno);
                }
            }
        } catch (IOException | RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IOException(name + " cannot be called", ex);
        }
    }

    private static MethodHandle handle(String name, FunctionDescriptor shape) {
        return LINKER.downcallHandle(symbol(name), shape, Linker.Option.captureCallState("errno"));
    }

    private static MemorySegment symbol(String name) {
        return LINKER.defaultLookup()
                .find(name)
                .orElseThrow(() -> new IllegalStateException("libc has no " + name));
    }
}
