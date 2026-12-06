package org.fuin.porelo.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.fuin.porelo.planner.client.PlannerAddress;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.fuin.porelo.wire.Json;
import org.fuin.porelo.wire.JsonException;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * The person's running planner, called exactly as the window calls it: the address file read, the
 * listener on its port made to prove the token, every request signed in {@code Porelo-Signature}
 * and no answer taken whose {@code Porelo-Answer} does not hold. The token is held only in the
 * address read for a call and never sent.
 *
 * <p>The listener proves the token before every request: a planner that ended leaves its port to
 * whoever binds it next, and nothing else would say so. Each exchange, its answer's body included,
 * ends within its limit, so a listener that stops sending holds no call.
 */
final class PlannerClient implements Planner {

    /** The longest wait a planner's {@code Retry-After} is believed to ask for, in seconds. */
    static final int MOST_RETRY_AFTER = 3600;

    /** How long one reading request may take, before the services factor. */
    static final Duration READ = Duration.ofSeconds(30);

    /**
     * How long one writing request may take, before the services factor: a board change over a
     * large board takes the planner minutes, and a write cut off has an unknown outcome.
     */
    static final Duration WRITE = Duration.ofMinutes(10);

    /** How long a proof may take, before the services factor: a planner still starting is slow. */
    static final Duration PROOF = Duration.ofSeconds(60);

    /** The most an answer may hold, as the window takes. */
    static final int MOST = 16 * 1024 * 1024;

    private static final int PROOF_MOST = 1024;

    /** The most of a refused description's body its words show. */
    private static final int SHOWN = 512;

    private static final String HOST = "127.0.0.1";

    private static final String JSON = "application/json";

    private final Supplier<PlannerAddress> addresses;

    private final LimitFactors limits;

    private final Clock clock;

    private final SecureRandom random = new SecureRandom();

    private final HttpClient http;

    private final Signer signer;

    /**
     * Signs a request: the headers that carry its signature.
     *
     * <p>The listener's proof and the check of the answer stay under the address's token, whoever
     * signs the request.
     */
    @FunctionalInterface
    interface Signer {

        /**
         * The headers that sign one request.
         *
         * @param address The planner's address, its token included.
         * @param request What is signed.
         * @return The headers, by name.
         * @throws Planner.Unavailable When the request cannot be signed.
         */
        Map<String, String> sign(PlannerAddress address, PlannerSignature.Request request);

        /** Signs as the window does, with the planner's token in {@code Porelo-Signature}. */
        Signer WINDOW =
                (address, request) ->
                        Map.of(
                                PlannerSignature.HEADER,
                                PlannerSignature.requestHeader(address.token(), request));
    }

    /**
     * Calls the planner the address file names, read anew for every call, signing as the window.
     *
     * @param addresses Reads the address, throwing {@link Planner.Unavailable} when it cannot.
     * @param limits The factors the limits follow.
     * @param clock The clock requests are signed by.
     */
    PlannerClient(Supplier<PlannerAddress> addresses, LimitFactors limits, Clock clock) {
        this(addresses, limits, clock, Signer.WINDOW);
    }

    /**
     * Calls the planner the address file names, read anew for every call.
     *
     * @param addresses Reads the address, throwing {@link Planner.Unavailable} when it cannot.
     * @param limits The factors the limits follow.
     * @param clock The clock requests are signed by.
     * @param signer Signs each request.
     */
    PlannerClient(
            Supplier<PlannerAddress> addresses, LimitFactors limits, Clock clock, Signer signer) {
        this.signer = signer;
        this.addresses = addresses;
        this.limits = limits;
        this.clock = clock;
        this.http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        // Straight to the loopback address, never through a proxy.
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(limits.services(PROOF))
                        .build();
    }

    /**
     * Calls the planner of this account.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @return The client.
     */
    static PlannerClient of(Map<String, String> environment, LimitFactors limits) {
        return of(environment, limits, Signer.WINDOW);
    }

    /**
     * Calls the planner of this account, each request signed by the given signer.
     *
     * @param environment The process's environment, for {@code XDG_RUNTIME_DIR}.
     * @param limits The factors the limits follow.
     * @param signer Signs each request.
     * @return The client.
     */
    static PlannerClient of(Map<String, String> environment, LimitFactors limits, Signer signer) {
        return new PlannerClient(
                () -> PlannerAddresses.read(environment), limits, Clock.systemUTC(), signer);
    }

    @Override
    public String openApi() {
        final Answer answer = call(new Request("GET", "/openapi", null));
        if (answer.status() != 200) {
            final String body = answer.body();
            throw new Unavailable(
                    Reason.NO_DESCRIPTION,
                    "the planner answered its description with "
                            + answer.status()
                            + ": "
                            + (body.length() > SHOWN ? body.substring(0, SHOWN) + "..." : body),
                    null);
        }
        return answer.body();
    }

    @Override
    public Answer call(Request request) {
        target(request.target());
        final PlannerAddress address = proven(addresses.get());
        final Received received = send(address, request);
        if (received.status() != 401) {
            return received.answer();
        }
        // Only a planner started anew under another port or token is asked once more.
        final PlannerAddress again = addresses.get();
        if (again.port() == address.port() && again.token().equals(address.token())) {
            throw refusedSigned(address);
        }
        final @Nullable Unavailable unproven = prove(again);
        if (unproven != null) {
            throw unproven;
        }
        final Received retried = send(again, request);
        if (retried.status() == 401) {
            throw refusedSigned(again);
        }
        return retried.answer();
    }

    /**
     * The address whose listener proved the token: on a failed proof the file is read again once,
     * since the planner may have started anew.
     */
    private PlannerAddress proven(PlannerAddress address) {
        final @Nullable Unavailable first = prove(address);
        if (first == null) {
            return address;
        }
        final PlannerAddress again = addresses.get();
        if (again.port() == address.port() && again.token().equals(address.token())) {
            throw first;
        }
        final @Nullable Unavailable second = prove(again);
        if (second != null) {
            throw second;
        }
        return again;
    }

    /** Asks the listener for its proof; {@code null} when it gave the one proof. */
    private @Nullable Unavailable prove(PlannerAddress address) {
        final byte[] challenge = new byte[PlannerSignature.CHALLENGE];
        random.nextBytes(challenge);
        final String body = Json.write(Map.of("challenge", PlannerSignature.base64(challenge)));
        final Duration limit = limits.services(PROOF);
        final HttpRequest request =
                HttpRequest.newBuilder(uri(address, "/proof"))
                        .timeout(limit)
                        .header("Content-Type", JSON)
                        .header("Accept", JSON)
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
        final HttpResponse<byte[]> response;
        try {
            response = exchange(request, limit, PROOF_MOST);
        } catch (ConnectException ex) {
            return new Unavailable(
                    Reason.NOT_RUNNING,
                    "no planner listens on port " + address.port() + ": " + ex.getMessage(),
                    ex);
        } catch (IOException | TimeoutException ex) {
            return notProven(address, "its answer failed: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unreachable(address, "the call was interrupted", ex);
        }
        if (response.statusCode() != 200) {
            return notProven(address, "it answered " + response.statusCode(), null);
        }
        final Object json;
        try {
            json = Json.parse(new String(response.body(), StandardCharsets.UTF_8));
        } catch (JsonException ex) {
            // The listener's words are left out: they are a stranger's.
            return notProven(address, "its answer is not JSON", null);
        }
        if (json instanceof Map<?, ?> fields
                && fields.size() == 1
                && fields.get("proof") instanceof String proof
                && PlannerSignature.proofValid(address.token(), address.port(), challenge, proof)) {
            return null;
        }
        return notProven(address, "its answer is not the proof", null);
    }

    /** One signed request and its answer, its proof checked. */
    private Received send(PlannerAddress address, Request request) {
        final byte[] body =
                request.body() == null
                        ? new byte[0]
                        : request.body().getBytes(StandardCharsets.UTF_8);
        final String type = request.body() == null ? "" : JSON;
        final byte[] nonce = new byte[PlannerSignature.NONCE];
        random.nextBytes(nonce);
        final Map<String, String> signed =
                signer.sign(
                        address,
                        new PlannerSignature.Request(
                                request.method(),
                                request.target(),
                                host(address.port()),
                                type,
                                body,
                                clock.instant().getEpochSecond(),
                                nonce));
        final Duration limit = limits.services(request.method().equals("GET") ? READ : WRITE);
        final HttpRequest.Builder builder =
                HttpRequest.newBuilder(uri(address, request.target()))
                        .timeout(limit)
                        .header("Accept", JSON)
                        .method(
                                request.method(),
                                request.body() == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofByteArray(body));
        signed.forEach(builder::header);
        if (request.body() != null) {
            builder.header("Content-Type", type);
        }
        final HttpResponse<byte[]> response;
        try {
            response = exchange(builder.build(), limit, MOST);
        } catch (ConnectException | HttpConnectTimeoutException ex) {
            // No connection, so nothing was sent.
            throw unreachable(address, ex.getMessage(), ex);
        } catch (TimeoutException | IOException ex) {
            // Sent, or being sent, to the listener that just proved the token, or answered too
            // largely to read: it may have carried it out.
            throw noAnswer(address, request, limit, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unreachable(address, "the call was interrupted", ex);
        }
        if (response.statusCode() == 401) {
            // The planner signs no 401; a forged one only leads to a fresh proof.
            return new Received(401, new Answer(401, "", "", null));
        }
        final List<String> proofs = response.headers().allValues(PlannerSignature.ANSWER_HEADER);
        final @Nullable Integer wait =
                retryAfter(response.headers().firstValue("Retry-After").orElse(null));
        if (response.statusCode() == 503 && proofs.isEmpty() && wait != null) {
            // The planner sheds a task's call before judging it, so unproved; believed only as a
            // bounded wait, nothing of its body.
            throw new Unavailable(
                    Reason.BUSY,
                    "the planner on port "
                            + address.port()
                            + " is busy; ask again after "
                            + wait
                            + " seconds",
                    null,
                    wait);
        }
        if (!PlannerSignature.answerValid(
                address.token(), nonce, response.statusCode(), response.body(), proofs)) {
            throw new Unavailable(
                    Reason.ANSWER_FORGED,
                    "the answer of the planner on port "
                            + address.port()
                            + " to "
                            + request.method()
                            + " "
                            + request.target()
                            + " carries no proof of its token",
                    null);
        }
        return new Received(
                response.statusCode(),
                new Answer(
                        response.statusCode(),
                        response.headers().firstValue("Content-Type").orElse(""),
                        new String(response.body(), StandardCharsets.UTF_8),
                        retryAfter(response.headers().firstValue("Retry-After").orElse(null))));
    }

    /**
     * The seconds a {@code Retry-After} asks to wait, believed only as plain seconds up to an hour:
     * the planner's proof does not cover its headers, and it never sends a date.
     */
    static @Nullable Integer retryAfter(@Nullable String header) {
        if (header == null
                || header.isEmpty()
                || header.length() > 4
                || !header.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return null;
        }
        final int seconds = Integer.parseInt(header);
        return seconds <= MOST_RETRY_AFTER ? seconds : null;
    }

    /**
     * One exchange, its body bounded, ended within its limit whatever the listener does: the
     * client's own timeout ends with the answer's head.
     */
    private HttpResponse<byte[]> exchange(HttpRequest request, Duration limit, int most)
            throws IOException, InterruptedException, TimeoutException {
        final CompletableFuture<HttpResponse<byte[]>> pending =
                http.sendAsync(request, info -> new Bounded(most));
        try {
            return pending.get(limit.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            pending.cancel(true);
            throw ex;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw new IOException(String.valueOf(ex.getCause()), ex.getCause());
        }
    }

    /** Refuses a target that is not one path and query on the planner's own address. */
    private static void target(String target) {
        if (!target.startsWith("/") || target.startsWith("//") || target.contains("#")) {
            throw new IllegalArgumentException("'" + target + "' is no request target");
        }
        final URI uri = uri(new PlannerAddress(1, "x"), target);
        if (!HOST.equals(uri.getHost()) || uri.getPort() != 1 || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("'" + target + "' leads away from the planner");
        }
    }

    /** The {@code Host} header the client sends, which leaves out HTTP's own port. */
    private static String host(int port) {
        return port == 80 ? HOST : HOST + ":" + port;
    }

    private static Unavailable notProven(
            PlannerAddress address, String why, @Nullable Exception cause) {
        return new Unavailable(
                Reason.PROOF_REFUSED,
                "the listener on port "
                        + address.port()
                        + " did not prove the planner's token: "
                        + why,
                cause);
    }

    private static Unavailable refusedSigned(PlannerAddress address) {
        return new Unavailable(
                Reason.NOT_ACCEPTED,
                "the planner on port " + address.port() + " refused a signed request",
                null);
    }

    private static Unavailable unreachable(
            PlannerAddress address, @Nullable String why, @Nullable Exception cause) {
        return new Unavailable(
                Reason.UNREACHABLE,
                "the planner on port " + address.port() + " " + (why == null ? "failed" : why),
                cause);
    }

    private static Unavailable noAnswer(
            PlannerAddress address, Request request, Duration limit, Exception cause) {
        return new Unavailable(
                Reason.NO_ANSWER,
                "the planner on port "
                        + address.port()
                        + " got "
                        + request.method()
                        + " "
                        + request.target()
                        + " but gave no answer it can read within "
                        + limit.toSeconds()
                        + " s ("
                        + (cause instanceof TimeoutException
                                ? "timed out"
                                : cause.getMessage() == null
                                        ? cause.getClass().getSimpleName()
                                        : cause.getMessage())
                        + "); it may still carry it out: read what it holds before sending it again",
                cause);
    }

    private static URI uri(PlannerAddress address, String target) {
        return URI.create("http://" + HOST + ":" + address.port() + target);
    }

    private record Received(int status, Answer answer) {}

    /** An answer's body larger than a planner sends. */
    static final class TooLarge extends IOException {

        private static final long serialVersionUID = 1L;

        TooLarge(int most) {
            super("answered more than " + most + " bytes");
        }
    }

    /** Collects a body up to a bound, and cancels the exchange the moment it passes it. */
    private static final class Bounded implements HttpResponse.BodySubscriber<byte[]> {

        private final int most;

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        private final CompletableFuture<byte[]> done = new CompletableFuture<>();

        private Flow.@Nullable Subscription subscription;

        Bounded(int most) {
            this.most = most;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return done;
        }

        @Override
        public void onSubscribe(Flow.Subscription given) {
            subscription = given;
            given.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (final ByteBuffer item : items) {
                if (bytes.size() + item.remaining() > most) {
                    final Flow.Subscription held = subscription;
                    if (held != null) {
                        held.cancel();
                    }
                    done.completeExceptionally(new TooLarge(most));
                    return;
                }
                final byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            done.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            done.complete(bytes.toByteArray());
        }
    }
}
