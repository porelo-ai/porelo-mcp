package org.fuin.porelo.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The one folder an agent outside a task may take a file from and put one into: the folder
 * porelo-mcp was started in, held by a descriptor from then on. A file is opened beneath that
 * descriptor without following any link and is checked and read by its own descriptor, so nothing
 * that changes meanwhile leads elsewhere. A refusal names the agent's own path and fixed words,
 * never a path of the machine.
 */
final class WorkingFolder implements Destination {

    /** The most bytes of a file taken or put. */
    static final long MOST = 25_000_000;

    /** The refusal of a file, or of the folder as a whole. */
    static final String FILE_REFUSED = "FileRefused";

    /** The refusal of a name that is there already. */
    static final String FILE_EXISTS = "FileExists";

    /**
     * The one subfolder a fetched file is put into: a stranger names it, and a name such as {@code
     * Makefile} or {@code AGENTS.md} in the folder itself would be run or obeyed.
     */
    static final String ATTACHMENTS = "attachments";

    private static final String NO_FILE_OF_THE_FOLDER =
            "it is no file of the working folder that can be read without following a link";

    private final int folder;

    private final @Nullable String refused;

    private final SecureRandom random = new SecureRandom();

    private WorkingFolder(int folder, @Nullable String refused) {
        this.folder = folder;
        this.refused = refused;
    }

    /**
     * Takes hold of a folder. One that may not be used refuses each file and nothing else.
     *
     * @param start The folder porelo-mcp was started in.
     * @param homes The person's home folder, as each source names it; one that is not there refuses
     *     the folder, since nobody can tell then whether it lies within.
     * @return The folder.
     */
    static WorkingFolder of(Path start, List<Path> homes) {
        try {
            final Path real = start.toRealPath();
            if (real.getParent() == null) {
                return none("porelo-mcp was started in /, which is no working folder");
            }
            for (final Path home : homes) {
                if (!Files.isDirectory(home)) {
                    return none(
                            "the person's home folder is not known, so nobody can tell whether"
                                    + " porelo-mcp was started in it");
                }
                if (holds(real, home.toRealPath())) {
                    return none(
                            "porelo-mcp was started in the home folder or above it, which is no"
                                    + " working folder");
                }
            }
            return new WorkingFolder(SystemCalls.folder(real.toString()), null);
        } catch (SystemCalls.Refused ex) {
            return none(
                    ex.errno() == SystemCalls.ENOSYS
                            ? "this machine's kernel lacks openat2, which keeps a file within the"
                                    + " working folder"
                            : "the working folder cannot be opened");
        } catch (IOException ex) {
            return none("the working folder cannot be read");
        }
    }

    /** Whether a folder is another one or above it, by the folders themselves and not by name. */
    private static boolean holds(Path folder, Path other) throws IOException {
        for (Path each = other; each != null; each = each.getParent()) {
            if (Files.isSameFile(folder, each)) {
                return true;
            }
        }
        return false;
    }

    /** No folder at all, each file refused with the reason. */
    static WorkingFolder none(String why) {
        return new WorkingFolder(-1, why);
    }

    /** A file open for reading; its length is the one it had when it was checked. */
    static final class Opened implements AutoCloseable {

        private final String path;

        private final int descriptor;

        private final long length;

        private boolean closed;

        private Opened(String path, int descriptor, long length) {
            this.path = path;
            this.descriptor = descriptor;
            this.length = length;
        }

        /** Its bytes. */
        long length() {
            return length;
        }

        /**
         * Its content, read by the descriptor that was checked; one that ends before its length was
         * cut meanwhile and is refused.
         */
        InputStream content() {
            return new InputStream() {

                private long given;

                @Override
                public int read() throws IOException {
                    final byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] into, int offset, int count) throws IOException {
                    Objects.checkFromIndexSize(offset, count, into.length);
                    if (count == 0) {
                        return 0;
                    }
                    final int read = SystemCalls.read(descriptor, into, offset, count);
                    if (read == 0 && given < length) {
                        throw refusal(path, "it became shorter while it was sent");
                    }
                    given += read;
                    return read == 0 ? -1 : read;
                }
            };
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                SystemCalls.close(descriptor);
            }
        }
    }

    /**
     * Opens a file of the folder.
     *
     * @param path The path as the agent names it, relative to the folder.
     * @return The file.
     * @throws CallFailed When it is refused, by {@value #FILE_REFUSED}.
     */
    Opened open(String path) {
        usable(path);
        relative(path);
        int descriptor = -1;
        try {
            descriptor = SystemCalls.beneath(folder, path, SystemCalls.NOT_BLOCKING, 0);
            final SystemCalls.Status status = SystemCalls.status(descriptor);
            if (!status.regular()) {
                throw refusal(path, "it is no regular file");
            }
            if (status.links() != 1) {
                throw refusal(path, "it has another name too, which may lie elsewhere");
            }
            if (status.size() > MOST) {
                throw tooLarge(path);
            }
            final Opened opened = new Opened(path, descriptor, status.size());
            descriptor = -1;
            return opened;
        } catch (IOException ex) {
            throw refusal(path, NO_FILE_OF_THE_FOLDER);
        } finally {
            closeQuietly(descriptor);
        }
    }

    /** A file being put into the folder: under a temporary name until it is kept. */
    final class Put extends Landing {

        private final String name;

        private final String temporary;

        /** The subfolder it lies in. */
        private final int into;

        private final int descriptor;

        private long written;

        private boolean closed;

        private boolean kept;

        private Put(String name, String temporary, int into, int descriptor) {
            this.name = name;
            this.temporary = temporary;
            this.into = into;
            this.descriptor = descriptor;
        }

        @Override
        public void write(byte[] from, int offset, int count) throws IOException {
            Objects.checkFromIndexSize(offset, count, from.length);
            if (count > MOST - written) {
                throw tooLarge(path(name));
            }
            SystemCalls.write(descriptor, from, offset, count);
            written += count;
        }

        @Override
        long written() {
            return written;
        }

        /**
         * Gives the whole file its name.
         *
         * @return Its path in the working folder.
         * @throws CallFailed By {@value #FILE_EXISTS} when the name is there already.
         */
        @Override
        String keep() {
            try {
                SystemCalls.move(into, temporary, name);
                kept = true;
                return path(name);
            } catch (SystemCalls.Refused ex) {
                if (ex.errno() == SystemCalls.EEXIST) {
                    throw new CallFailed(FILE_EXISTS, Map.of("file", path(name)));
                }
                throw refusal(path(name), "it cannot be given its name in the working folder");
            } catch (IOException ex) {
                throw refusal(path(name), "it cannot be given its name in the working folder");
            }
        }

        /** Ends the writing; a file not kept leaves nothing behind. */
        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                SystemCalls.close(descriptor);
            } finally {
                try {
                    if (!kept) {
                        SystemCalls.remove(into, temporary);
                    }
                } finally {
                    SystemCalls.close(into);
                }
            }
        }
    }

    /**
     * Starts a new file in the subfolder {@value #ATTACHMENTS}.
     *
     * @param name Its name, one part made harmless by {@link FetchedName}.
     * @return The file, to be kept once it is whole and closed in any case.
     * @throws CallFailed When it is refused, by {@value #FILE_REFUSED}.
     */
    Put put(String name) {
        usable(path(name));
        relative(name);
        if (name.indexOf('/') >= 0) {
            throw refusal(name, "a new file lies in " + ATTACHMENTS + " itself");
        }
        final byte[] fresh = new byte[12];
        random.nextBytes(fresh);
        final String temporary = ".porelo-mcp-" + HexFormat.of().formatHex(fresh);
        int into = -1;
        try {
            into = attachments();
            final Put put =
                    new Put(
                            name,
                            temporary,
                            into,
                            SystemCalls.beneath(
                                    into,
                                    temporary,
                                    SystemCalls.WRITE_ONLY
                                            | SystemCalls.CREATE
                                            | SystemCalls.EXCLUSIVE,
                                    0666));
            into = -1;
            return put;
        } catch (IOException ex) {
            final boolean noFolder =
                    ex instanceof SystemCalls.Refused refusal
                            && List.of(SystemCalls.ELOOP, SystemCalls.ENOTDIR, SystemCalls.EXDEV)
                                    .contains(refusal.errno());
            throw refusal(
                    path(name),
                    noFolder
                            ? ATTACHMENTS
                                    + " in the working folder is a link, a mount or a file and no"
                                    + " folder of its own"
                            : "no file can be made in " + ATTACHMENTS + " of the working folder");
        } finally {
            closeQuietly(into);
        }
    }

    /** Opens the subfolder of fetched files as any file is opened, and makes it when missing. */
    private int attachments() throws IOException {
        final int how = SystemCalls.PATH_ONLY | SystemCalls.DIRECTORY;
        try {
            return SystemCalls.beneath(folder, ATTACHMENTS, how, 0);
        } catch (SystemCalls.Refused ex) {
            if (ex.errno() != SystemCalls.ENOENT) {
                throw ex;
            }
        }
        try {
            SystemCalls.make(folder, ATTACHMENTS, 0777);
        } catch (SystemCalls.Refused ex) {
            if (ex.errno() != SystemCalls.EEXIST) {
                throw ex;
            }
            // Another transfer made it meanwhile; what lies there now is checked by the opening.
        }
        return SystemCalls.beneath(folder, ATTACHMENTS, how, 0);
    }

    private static String path(String name) {
        return ATTACHMENTS + "/" + name;
    }

    @Override
    public void usable() {
        usable(ATTACHMENTS);
    }

    /**
     * A leading {@code _} keeps build tools and agents from taking the file for the project's own.
     */
    @Override
    public Landing begin(String name, String from, Cancellation cancellation) {
        return put("_" + name);
    }

    private void usable(String path) {
        if (refused != null) {
            throw refusal(path, refused);
        }
    }

    /** Refuses, before the kernel is asked, what is no plain relative path. */
    private static void relative(String path) {
        if (path.isEmpty() || path.startsWith("/")) {
            throw refusal(path, "a path is relative to the working folder");
        }
        if (path.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw refusal(path, "a path holds no control character");
        }
        for (final String part : path.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".")) {
                throw refusal(path, "no part of a path is empty or starts with a dot");
            }
        }
    }

    /** The refusal of a file over the bound. */
    static CallFailed tooLarge(String path) {
        return refusal(path, "it has more than " + MOST + " bytes");
    }

    private static CallFailed refusal(String path, String why) {
        return new CallFailed(FILE_REFUSED, Map.of("file", path, "why", why));
    }

    private static void closeQuietly(int descriptor) {
        if (descriptor >= 0) {
            try {
                SystemCalls.close(descriptor);
            } catch (IOException ex) {
                // The refusal that brought us here is the one worth reporting.
            }
        }
    }
}
