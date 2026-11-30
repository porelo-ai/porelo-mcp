package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * porelo-mcp signs as the planner checks: held to the test vector the planner's own test holds its
 * CallSignature to (porelo-planner, handed over in s360-for-mcp.md at 2994ec3c).
 */
class PlannerSignatureTest {

    private static final String TOKEN = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";

    // Harm: a request the planner refuses, or an answer from a stranger taken for the planner's.
    @Test
    void theRequestAnswerAndProofEqualThePlannersTestVector() {
        final byte[] nonce = bytes(100, 16);

        assertThat(
                        PlannerSignature.request(
                                TOKEN,
                                "POST",
                                "/projects/p/moves?x=1",
                                "127.0.0.1:41234",
                                "application/json",
                                "{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                                1764000000L,
                                nonce))
                .as("the request's header")
                .isEqualTo(
                        "porelo-planner-request-1;t=1764000000;n=ZGVmZ2hpamtsbW5vcHFycw"
                                + ";s=mzk3aNeJvNxWu2bLGrFJnBzwo-0Hizqcanwo41mhO_c");
        assertThat(
                        PlannerSignature.answer(
                                TOKEN,
                                nonce,
                                200,
                                "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)))
                .as("the answer's header")
                .isEqualTo("porelo-planner-answer-1;s=C4oEI-9hOCKwI6pKOnvr0qt-xkx0KVZg0J0M6_yIcU8");
        assertThat(PlannerSignature.proof(TOKEN, 41234, bytes(200, 32)))
                .as("the proof")
                .isEqualTo("i_GGT6A769tJy81GkQoj2SAFmcJafS8Wu8ik66-BsOA");
    }

    // Harm: a task's request the planner refuses, one whose signature could pass as form 1's, or
    // one signed for one planner run that a later run takes.
    @Test
    void theTaskRequestFormAndHeaderEqualThePlannersTaskVector() throws Exception {
        final java.util.Map<?, ?> vector;
        try (var in =
                PlannerSignatureTest.class.getResourceAsStream(
                        "/planner-vector/task-request.json")) {
            vector =
                    (java.util.Map<?, ?>)
                            org.fuin.porelo.wire.Json.parse(
                                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        final java.util.Map<?, ?> request = (java.util.Map<?, ?>) vector.get("request");
        final byte[] nonce = java.util.HexFormat.of().parseHex((String) request.get("nonceHex"));
        final long time = Long.parseLong((String) request.get("time"));

        final byte[] form =
                PlannerSignature.taskRequest(
                        (String) request.get("method"),
                        (String) request.get("target"),
                        (String) request.get("host"),
                        (String) request.get("contentType"),
                        ((String) request.get("body")).getBytes(StandardCharsets.UTF_8),
                        time,
                        nonce,
                        (String) vector.get("plannerToken"));
        final java.util.Map<?, ?> other = (java.util.Map<?, ?>) vector.get("otherRun");
        final byte[] otherForm =
                PlannerSignature.taskRequest(
                        (String) request.get("method"),
                        (String) request.get("target"),
                        (String) request.get("host"),
                        (String) request.get("contentType"),
                        ((String) request.get("body")).getBytes(StandardCharsets.UTF_8),
                        time,
                        nonce,
                        (String) other.get("plannerToken"));
        final String header =
                PlannerSignature.taskHeader(time, nonce, (String) vector.get("sshsigArmored"));

        assertThat(java.util.HexFormat.of().formatHex(form))
                .as("the signed bytes, byte for byte")
                .isEqualTo(vector.get("formHex"));
        assertThat(java.util.HexFormat.of().formatHex(otherForm))
                .as(
                        "the same request for another planner run, byte for byte, so no signature passes both")
                .isEqualTo(other.get("formHex"))
                .isNotEqualTo(vector.get("formHex"));
        assertThat(PlannerSignature.TASK_HEADER + ": " + header)
                .as("the header")
                .isEqualTo(vector.get("header"));
    }

    // Harm: a daemon's answer that is no signature sent on as if it were one.
    @Test
    void anAnswerThatIsNoArmoredSshsigIsRefused() {
        final String notSshsig =
                "-----BEGIN SSH SIGNATURE-----\n"
                        + java.util.Base64.getEncoder()
                                .encodeToString("NOTSIG-and-more".getBytes(StandardCharsets.UTF_8))
                        + "\n-----END SSH SIGNATURE-----\n";
        for (String refused :
                java.util.List.of(
                        "",
                        "U1NIU0lH",
                        notSshsig,
                        "-----BEGIN SSH SIGNATURE-----\n%%%\n-----END SSH SIGNATURE-----")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> PlannerSignature.taskHeader(1, new byte[16], refused))
                    .as("refused: %s", refused)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static byte[] bytes(int first, int count) {
        final byte[] bytes = new byte[count];
        for (int i = 0; i < count; i++) {
            bytes[i] = (byte) (first + i);
        }
        return bytes;
    }
}
