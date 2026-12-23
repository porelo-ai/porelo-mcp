package org.fuin.porelo.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A call of the daemon's contract becomes a tool only when its {@code x-mcp} marks it for agents in
 * the one form porelo writes.
 */
class AgentMarkerTest {

    // Harm: a contract this program is built against whose markers it reads otherwise than porelo
    // wrote them, so a method meant for agents goes missing or one kept from them is offered.
    @Test
    void everyCallOfTheDaemonsDocumentCarriesAMarkerThisProgramReads() throws Exception {
        final String contract = StandInDaemon.signing();
        final ByteArrayOutputStream said = new ByteArrayOutputStream();

        final List<Tool> tools =
                OpenApiTools.ofDaemon(
                                contract,
                                Lines.printed(new PrintStream(said, true, StandardCharsets.UTF_8)))
                        .tools();

        assertThat(said.toString(StandardCharsets.UTF_8))
                .as("no call without a valid marker")
                .isEmpty();
        assertThat(tools)
                .as("the tools are the calls marked true, and some are kept from agents")
                .extracting(Tool::name)
                .containsExactlyElementsOf(StandInDaemon.meantIn(contract))
                .hasSizeLessThan(StandInDaemon.idsIn(contract, each -> true).size())
                .contains("McpMethods")
                .doesNotContain("Panic", "Approve");
    }

    // Harm: a method porelo never judged fit for agents, or judged unfit, offered to one.
    @Test
    void onlyTrueIsMeantForAgentsAndEveryOtherFormIsToldApart() {
        assertThat(AgentMarker.of(true).kind()).as("true").isEqualTo(AgentMarker.Kind.MEANT);
        assertThat(AgentMarker.of("false it stops every task"))
                .as("false with its reason")
                .isEqualTo(new AgentMarker(AgentMarker.Kind.NOT_MEANT, "it stops every task"));
        assertThat(AgentMarker.of(null).kind()).as("none").isEqualTo(AgentMarker.Kind.MISSING);
        for (final Object broken :
                List.of(
                        false,
                        "true",
                        "false",
                        "false ",
                        "false  a reason",
                        "false a reason ",
                        "false " + "r".repeat(AgentMarker.MOST_REASON + 1),
                        1,
                        List.of(true))) {
            assertThat(AgentMarker.of(broken).kind())
                    .as("%s is no marker", broken)
                    .isEqualTo(AgentMarker.Kind.MALFORMED);
        }
    }
}
