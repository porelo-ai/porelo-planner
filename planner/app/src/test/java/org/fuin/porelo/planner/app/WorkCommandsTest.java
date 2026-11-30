package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Removed work commands must refuse an old script without starting a server. */
class WorkCommandsTest {

    /** Guards against accepting a removed work format command or falling through to Spring. */
    @ParameterizedTest
    @ValueSource(strings = {"issues", "stories", "stage"})
    void markdownWorkCommandsAreUnknown(final String command) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int code =
                WorkCommands.run(
                        List.of(command),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(WorkCommands.named(command)).as("an old script exits before Spring").isTrue();
        assertThat(code).as("an unknown command gives no answer").isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).as("no board or server output").isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the unknown command is identified")
                .contains("unknown command", command);
    }
}
