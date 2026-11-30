package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** Porelo's verifier run as its command line and answer say, over a stand-in for the process. */
class PoreloTaskVerifierTest {

    private static final Path PORELO = Path.of("/opt/porelo/bin/porelo").toAbsolutePath();

    private static final byte[] FORM = "the form".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] SIGNATURE = {'S', 'S', 'H', 'S', 'I', 'G', 0, 0, 0, 1, (byte) 0xfb};

    /** One run the verifier asked for. */
    private record Run(List<String> command, Map<String, String> environment, String input) {}

    private final List<Run> runs = new ArrayList<>();

    private PoreloTaskVerifier answering(final int code, final String out, final String err) {
        return new PoreloTaskVerifier(
                PORELO,
                (command, environment, input) -> {
                    runs.add(
                            new Run(
                                    command,
                                    environment,
                                    new String(input, StandardCharsets.US_ASCII)));
                    return new PoreloTaskRecords.Result(
                            code, out.getBytes(StandardCharsets.UTF_8), false, err);
                },
                Map.of("PATH", "/usr/bin", "PORELO_PLANNER_TOKEN", "a-secret", "HOME", "/home/p"),
                LimitFactors.DEFAULT);
    }

    @Test
    void aCertifiedSignatureNamesItsCallerAndPoreloIsAskedAsAgreed() {
        // Harm: a command line or an input other than Porelo's contract makes Porelo refuse every
        // task, and a secret of the planner's environment handed on would reach Porelo's child.
        final TaskVerifier.Verdict verdict =
                answering(
                                0,
                                "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\",\"task\":\"coord\"}\n",
                                "")
                        .verify("walk357", FORM, SIGNATURE);
        assertThat(verdict)
                .isEqualTo(new TaskVerifier.Certified(new TaskPrincipal("walk357", "coord")));
        assertThat(runs).hasSize(1);
        assertThat(runs.getFirst().command())
                .containsExactly(
                        PORELO.toString(),
                        LimitFactors.OPTION,
                        LimitFactors.DEFAULT.line(),
                        "task",
                        "verify-signature",
                        "--namespace",
                        "porelo-planner",
                        "--project",
                        "walk357");
        assertThat(runs.getFirst().input())
                .isEqualTo(
                        Base64.getEncoder().encodeToString(FORM)
                                + "\n"
                                + Base64.getEncoder().encodeToString(SIGNATURE)
                                + "\n");
        assertThat(runs.getFirst().environment())
                .as("the environment Porelo gets")
                .containsEntry("PATH", "/usr/bin")
                .doesNotContainKey("PORELO_PLANNER_TOKEN");
    }

    @Test
    void aRefusalCarriesPorelosReasonOnOneLine() {
        // Harm: the task's agent is told nothing it can act on, or a second line of Porelo's
        // output reaches the answer unchecked.
        final TaskVerifier.Verdict verdict =
                answering(65, "", "certificate has expired\n\tat some frame\n")
                        .verify("walk357", FORM, SIGNATURE);
        assertThat(verdict).isEqualTo(new TaskVerifier.Refused("certificate has expired"));
    }

    @Test
    void aRefusalWithoutWordsNamesItsExitCode() {
        // Harm: an empty reason reads as no refusal at all.
        assertThat(answering(65, "", " \n").verify("walk357", FORM, SIGNATURE))
                .isEqualTo(new TaskVerifier.Refused("Porelo refused the signature (exit code 65)"));
    }

    @Test
    void anAnswerForAnotherProjectOrOfAnotherShapeIsRefused() {
        // Harm: a Porelo answer the planner does not check would let a task of one project write
        // the board of another, or name a caller that is no task.
        for (final String out :
                List.of(
                        "{\"principal\":\"task:other:coord\",\"project\":\"other\","
                                + "\"task\":\"coord\"}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"other\","
                                + "\"task\":\"coord\"}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\","
                                + "\"task\":\"other\"}",
                        "{\"principal\":\"task:walk357:coord\",\"task\":\"coord\"}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\","
                                + "\"task\":\"coord\",\"x\":1}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\","
                                + "\"task\":\"coord\"} {}",
                        "not json",
                        "")) {
            assertThat(answering(0, out, "").verify("walk357", FORM, SIGNATURE))
                    .as("the answer %s", out)
                    .isInstanceOf(TaskVerifier.Refused.class);
        }
    }

    @Test
    void eachOfPorelosExitCodesRefusesSayingWhy() {
        // Harm: an unreadable listing or a failed ssh-keygen read as a plain refusal hides that
        // nothing was judged; any of them read as success would let an unjudged task write.
        assertThat(
                        answering(66, "", "organization listing unreadable\n")
                                .verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: the organization's listing"
                                        + " cannot be read: organization listing unreadable"));
        assertThat(answering(70, "", "").verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: ssh-keygen failed"));
        assertThat(answering(64, "", "unknown option\n").verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: Porelo refused the planner's"
                                        + " call (exit code 64)"));
        assertThat(answering(1, "", "").verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: Porelo failed with exit code 1"));
        assertThat(
                        answering(
                                        0,
                                        "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\","
                                                + "\"task\":\"coord\"}",
                                        "")
                                .verify("walk357", FORM, SIGNATURE))
                .as("exit 0 with its whole answer")
                .isInstanceOf(TaskVerifier.Certified.class);
    }

    @Test
    void aPoreloThatCannotBeAskedRefusesSayingWhy() {
        // Harm: fail open would let an unverified task write; a silent refusal leaves the person
        // guessing why the task's calls fail.
        final PoreloTaskVerifier verifier =
                new PoreloTaskVerifier(
                        PORELO,
                        (command, environment, input) -> {
                            throw new TaskRecords.Unanswered(
                                    "Porelo gave no answer within 60 s (verify signature)");
                        },
                        Map.of(),
                        LimitFactors.DEFAULT);
        assertThat(verifier.verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: Porelo gave no answer within"
                                        + " 60 s (verify signature)"));
    }

    @Test
    void noPoreloRefusesEveryTask() {
        // Harm: a planner started without Porelo must refuse every task, never let one through.
        assertThat(
                        TaskVerifier.none("PORELO_EXECUTABLE is not set")
                                .verify("walk357", FORM, SIGNATURE))
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo cannot judge the signature: PORELO_EXECUTABLE is not set"));
    }
}
