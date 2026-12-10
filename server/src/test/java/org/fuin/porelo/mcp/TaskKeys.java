package org.fuin.porelo.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.wire.varlink.VarlinkException;
import org.fuin.porelo.wire.varlink.VarlinkServer;

/**
 * A certifier and a task key it certified, made by the real {@code ssh-keygen}, which signs as the
 * daemon signs for a task and verifies as the planner does.
 */
final class TaskKeys {

    /** The one service the stand-in's project lists under {@code signed}. */
    static final String SERVICE = "planner";

    /**
     * The namespace porelod signs a task's request to the service in, built from the service's name
     * as porelod builds it, never taken from the planner's client.
     */
    static final String NAMESPACE = "porelo-service-" + SERVICE;

    /** The label porelod requires the signed bytes to begin with, followed by a zero byte. */
    static final String LABEL = "porelo-service-" + SERVICE + "-task-request-1";

    /** The most bytes porelod signs, decoded. */
    static final int MOST_BYTES = 4096;

    private final Path directory;

    private final String principal;

    /**
     * Makes a certifier and a task key, certified for an hour with the one principal.
     *
     * @param directory An owner-only directory for the keys.
     * @param principal The certificate's principal, {@code task:<project>:<task>}.
     */
    TaskKeys(Path directory, String principal) throws IOException, InterruptedException {
        this.directory = directory;
        this.principal = principal;
        run(null, "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "ca", "-f", "ca");
        run(null, "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "task", "-f", "task");
        run(
                null,
                "ssh-keygen",
                "-q",
                "-s",
                "ca",
                "-I",
                "t",
                "-n",
                principal,
                "-V",
                "-1m:+1h",
                "task.pub");
        Files.writeString(
                directory.resolve("allowed"),
                "* cert-authority " + Files.readString(directory.resolve("ca.pub")));
    }

    String principal() {
        return principal;
    }

    /** The allowed-signers file naming the certifier. */
    Path allowed() {
        return directory.resolve("allowed");
    }

    /** Signs bytes as {@code ssh-keygen -Y sign} does with the certificate: the armored SSHSIG. */
    synchronized String sign(byte[] bytes) throws IOException, InterruptedException {
        final Path message = directory.resolve("message");
        Files.write(message, bytes);
        Files.deleteIfExists(directory.resolve("message.sig"));
        run(null, "ssh-keygen", "-Y", "sign", "-f", "task-cert.pub", "-n", NAMESPACE, "message");
        return Files.readString(directory.resolve("message.sig"));
    }

    /** {@code SignFor} as the daemon serves it for a project listing the planner alone. */
    VarlinkServer.Method signFor() {
        return signFor(() -> principal);
    }

    /**
     * {@code SignFor} signing with this key for a project listing the planner alone, answering the
     * principal given at each call.
     */
    VarlinkServer.Method signFor(java.util.function.Supplier<String> principal) {
        return (caller, parameters, replies) -> {
            if (!SERVICE.equals(parameters.get("service"))) {
                throw new VarlinkException(
                        "org.fuin.porelo.Tasks1.ServiceNotSigned",
                        Map.of("service", String.valueOf(parameters.get("service"))));
            }
            final byte[] bytes =
                    java.util.Base64.getDecoder().decode((String) parameters.get("bytes"));
            if (!labelled(bytes)) {
                throw new VarlinkException(
                        "org.varlink.service.InvalidParameter", Map.of("parameter", "bytes"));
            }
            try {
                replies.last(Map.of("signature", sign(bytes), "principal", principal.get()));
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        };
    }

    /** Whether bytes are what porelod signs: the label and a zero byte first, within its bound. */
    private static boolean labelled(byte[] bytes) {
        final byte[] label = (LABEL + "\0").getBytes(StandardCharsets.US_ASCII);
        return bytes.length <= MOST_BYTES
                && bytes.length >= label.length
                && java.util.Arrays.equals(bytes, 0, label.length, label, 0, label.length);
    }

    /**
     * The principal {@code ssh-keygen -Y verify} accepts a signature for over the bytes, in the
     * planner's namespace, or {@code null} when it accepts none.
     */
    static String verified(Path allowed, Path scratch, byte[] bytes, String armored)
            throws IOException, InterruptedException {
        final Path message = Files.write(Files.createTempFile(scratch, "m", ""), bytes);
        final Path signature = Files.writeString(Files.createTempFile(scratch, "s", ""), armored);
        final String found =
                run(
                        null,
                        scratch,
                        "ssh-keygen",
                        "-Y",
                        "find-principals",
                        "-f",
                        allowed.toString(),
                        "-s",
                        signature.toString());
        if (found == null) {
            return null;
        }
        final String named = found.strip();
        return run(
                                bytes,
                                scratch,
                                "ssh-keygen",
                                "-Y",
                                "verify",
                                "-f",
                                allowed.toString(),
                                "-I",
                                named,
                                "-n",
                                NAMESPACE,
                                "-s",
                                signature.toString())
                        == null
                ? null
                : named;
    }

    private void run(byte[] input, String... command) throws IOException, InterruptedException {
        if (run(input, directory, command) == null) {
            throw new IllegalStateException("failed: " + String.join(" ", command));
        }
    }

    /** Runs a command; its standard output, or {@code null} when it exits nonzero. */
    private static String run(byte[] input, Path in, String... command)
            throws IOException, InterruptedException {
        final ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(List.of(command)));
        builder.directory(in.toFile());
        builder.redirectErrorStream(true);
        builder.environment().remove("SSH_AUTH_SOCK");
        builder.environment().remove("DISPLAY");
        builder.environment().remove("WAYLAND_DISPLAY");
        final Process process = builder.start();
        try (var stdin = process.getOutputStream()) {
            if (input != null) {
                stdin.write(input);
            }
        }
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("timed out: " + String.join(" ", command));
        }
        return process.exitValue() == 0 ? out : null;
    }
}
