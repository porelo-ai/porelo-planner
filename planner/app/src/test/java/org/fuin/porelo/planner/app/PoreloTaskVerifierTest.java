package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** porelod's judgment of a task's signature, as its contract answers it. */
class PoreloTaskVerifierTest {

    private static final byte[] FORM = "the form".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] SIGNATURE = {'S', 'S', 'H', 'S', 'I', 'G', 0, 0, 0, 1, (byte) 0xfb};

    private static final String CANNOT = "Porelo cannot judge the signature: ";

    private final FakePorelo porelo = new FakePorelo();

    private TaskVerifier.Verdict judged() {
        return new PoreloTaskVerifier(porelo).verify("walk357", FORM, SIGNATURE);
    }

    @Test
    void aCertifiedSignatureNamesItsCallerAndPorelodIsAskedAsAgreed() {
        // Harm: a call other than porelod's contract makes it refuse every task.
        porelo.answer(
                "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\",\"task\":\"coord\","
                        + "\"later\":1}");

        assertThat(judged())
                .as("the caller")
                .isEqualTo(new TaskVerifier.Certified(new TaskPrincipal("walk357", "coord")));
        assertThat(porelo.asked)
                .as("the one call")
                .containsExactly(
                        new FakePorelo.Asked(
                                "VerifySignature",
                                Map.of(
                                        "service",
                                        "planner",
                                        "project",
                                        "walk357",
                                        "bytes",
                                        Base64.getEncoder().encodeToString(FORM),
                                        "signature",
                                        Base64.getEncoder().encodeToString(SIGNATURE))));
    }

    @Test
    void aRefusalCarriesItsReasonAndPorelosWordsOnOneLine() {
        // Harm: the task's agent is told nothing it can act on, or a second line of Porelo's words
        // reaches the answer unchecked.
        porelo.refuse(
                "SignatureRefused",
                Map.of("reason", "notValidNow", "detail", "certificate has expired\n\tat a frame"));
        assertThat(judged())
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo refused the signature (notValidNow): certificate has"
                                        + " expired"));

        porelo.refuse("SignatureRefused", Map.of("reason", "a\nline", "detail", " "));
        assertThat(judged())
                .as("a reason that is none of the contract's")
                .isEqualTo(new TaskVerifier.Refused("Porelo refused the signature"));
    }

    @Test
    void aProjectThatListsNoSigningForThePlannerRefusesTheSignatureAndIsNotPorelodFailing() {
        // Harm: a project that lets no task sign for the planner would read as porelod failing,
        // so the person is told to look for a fault where the project file is what to mend.
        porelo.refuse("ServiceNotSigned", Map.of("service", "planner"));

        assertThat(judged())
                .as("a refusal of the signature, never a check that could not be made")
                .isInstanceOfSatisfying(
                        TaskVerifier.Refused.class,
                        refused ->
                                assertThat(refused.reason())
                                        .startsWith("Porelo refused the signature")
                                        .doesNotStartWith(CANNOT)
                                        .contains("planner"));
    }

    @Test
    void anAnswerForAnotherProjectOrOfAnotherShapeIsRefused() {
        // Harm: an answer the planner does not check would let a task of one project write the
        // board of another, or name a caller that is no task.
        for (final String answer :
                List.of(
                        "{\"principal\":\"task:other:coord\",\"project\":\"other\","
                                + "\"task\":\"coord\"}",
                        "{\"principal\":\"task:other:coord\",\"project\":\"walk357\","
                                + "\"task\":\"coord\"}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"other\","
                                + "\"task\":\"coord\"}",
                        "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\","
                                + "\"task\":\"other\"}",
                        "{\"principal\":\"task:walk357:coord\",\"task\":\"coord\"}",
                        "{\"principal\":7,\"project\":\"walk357\",\"task\":\"coord\"}",
                        "{}")) {
            porelo.answer(answer);
            assertThat(judged())
                    .as("the answer %s", answer)
                    .isInstanceOf(TaskVerifier.Refused.class);
        }
    }

    @Test
    void anyOtherErrorSaysThatNothingWasJudged() {
        // Harm: an unreadable listing or a fault of the call read as a plain refusal hides that
        // nothing was judged; any of them read as success would let an unjudged task write.
        porelo.refuse(
                "CheckImpossible",
                Map.of("reason", "listingUnreadable", "detail", "the listing cannot be read"));
        assertThat(judged())
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "the listing cannot be read"));
        for (final String error : List.of("InvalidParameter", "SomeLaterError", "NotAllowed")) {
            porelo.refuse(error, Map.of("detail", "unchecked"));
            assertThat(judged())
                    .as("the error %s", error)
                    .isInstanceOfSatisfying(
                            TaskVerifier.Refused.class,
                            refused ->
                                    assertThat(refused.reason())
                                            .startsWith(CANNOT)
                                            .doesNotContain("unchecked"));
        }
        // Harm: the planner's own fault read as the task's sends the person looking there.
        porelo.refuse("InvalidParameter", Map.of("parameter", "task"));
        assertThat(judged())
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "porelod refused the planner's call"));
    }

    @Test
    void aPorelodThatDoesNotAnswerRefusesSayingWhy() {
        // Harm: fail open would let an unverified task write; a silent refusal leaves the person
        // guessing why the task's calls fail.
        porelo.answers(
                call -> {
                    throw new TaskRecords.Unanswered("porelod does not answer VerifySignature");
                });
        assertThat(judged())
                .isEqualTo(
                        new TaskVerifier.Refused(
                                CANNOT + "porelod does not answer VerifySignature"));
    }

    @Test
    void aFormPastPorelodsBoundIsRefusedBeforeItIsAsked() {
        assertThat(
                        new PoreloTaskVerifier(porelo)
                                .verify(
                                        "walk357",
                                        new byte[PoreloTaskVerifier.MOST_FORM + 1],
                                        SIGNATURE))
                .isInstanceOf(TaskVerifier.Refused.class);
        assertThat(porelo.asked).as("nothing asked").isEmpty();
    }

    @Test
    void theMockModeRefusesEveryTask() {
        // Harm: a planner that reaches no Porelo must refuse every task, never let one through.
        assertThat(TaskVerifier.none("the mock mode").verify("walk357", FORM, SIGNATURE))
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "the mock mode"));
    }
}
