package org.fuin.porelo.planner.core.work;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class StartRefusalTest {

    // Harm: Porelo's words longer than the contract holds lose their end, where the reason that
    // ended the start stands.
    @Test
    void wordsOverTheBoundKeepTheirBeginningAndTheirEnd() {
        final String words =
                "Porelo's Start ended with exit code 65 and made no task:\n"
                        + "warning: "
                        + "w".repeat(1500)
                        + "\nporelo-host: the certificate's key id is not 'porelo task ahead-1'";

        final String kept = StartRefusal.clipped("StartFailed", Map.of(), words).detail();

        assertThat(kept)
                .as("within the contract's bound")
                .hasSizeLessThanOrEqualTo(StartRefusal.MOST_DETAIL)
                .as("the beginning says what failed")
                .startsWith("Porelo's Start ended with exit code 65")
                .as("the end keeps the refusal that ended the start")
                .endsWith("porelo-host: the certificate's key id is not 'porelo task ahead-1'");
    }

    // Harm: words within the bound are changed on their way to the person.
    @Test
    void wordsWithinTheBoundStayWhole() {
        final String words = "Starting the shell:\nwarning: slow\nporelo-host: refused";

        assertThat(StartRefusal.clipped("StartFailed", Map.of(), words).detail())
                .as("kept as Porelo said them, line breaks included")
                .isEqualTo(words);
    }
}
