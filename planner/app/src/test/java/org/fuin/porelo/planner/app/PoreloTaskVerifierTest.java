package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.Test;

/** porelod's judgment of a task's signature, as its contract answers it. */
class PoreloTaskVerifierTest {

    private static final byte[] FORM = "the form".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] SIGNATURE = {'S', 'S', 'H', 'S', 'I', 'G', 0, 0, 0, 1, (byte) 0xfb};

    private static final String CANNOT = "Porelo cannot judge the signature: ";

    private final FakePorelo porelo = new FakePorelo();

    private static final AgentOperation WRITE =
            new AgentOperation("setIssueFields", ToolAccess.WRITE);

    /** What Info names, before each judgment. */
    private String served = "1.2";

    private TaskVerifier.Verdict judged(final AgentOperation operation) {
        return new PoreloTaskVerifier(porelo).verify("walk357", FORM, SIGNATURE, operation);
    }

    /** Answers Info with the version served and every other call as told. */
    private void answers(final Function<FakePorelo.Asked, Map<String, Object>> told) {
        porelo.answers(
                call ->
                        call.method().equals("Info")
                                ? Map.of(
                                        "contracts",
                                        List.of(
                                                Map.of(
                                                        "contract",
                                                        "TaskCertificates",
                                                        "version",
                                                        served)))
                                : told.apply(call));
    }

    private void answer(final String json) {
        answers(call -> FakePorelo.map(json));
    }

    private void refuse(final String error, final Map<String, Object> parameters) {
        answers(
                call -> {
                    throw porelo.refusal(call.method(), error, parameters);
                });
    }

    private TaskVerifier.Verdict judged() {
        return judged(WRITE);
    }

    @Test
    void aCertifiedSignatureNamesItsCallerAndPorelodIsAskedAsAgreed() {
        // Harm: a call other than porelod's contract makes it refuse every task.
        answer(
                "{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\",\"task\":\"coord\","
                        + "\"later\":1}");

        assertThat(judged())
                .as("the caller")
                .isEqualTo(new TaskVerifier.Certified(new TaskPrincipal("walk357", "coord")));
        assertThat(porelo.asked)
                .as("the version, then the one call")
                .containsExactly(
                        new FakePorelo.Asked("Info", Map.of()),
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
                                        Base64.getEncoder().encodeToString(SIGNATURE),
                                        "operation",
                                        "setIssueFields",
                                        "kind",
                                        "tool",
                                        "access",
                                        "write")));
    }

    @Test
    void aRefusalCarriesItsReasonAndPorelosWordsOnOneLine() {
        // Harm: the task's agent is told nothing it can act on, or a second line of Porelo's words
        // reaches the answer unchecked.
        refuse(
                "SignatureRefused",
                Map.of("reason", "notValidNow", "detail", "certificate has expired\n\tat a frame"));
        assertThat(judged())
                .isEqualTo(
                        new TaskVerifier.Refused(
                                "Porelo refused the signature (notValidNow): certificate has"
                                        + " expired"));

        refuse("SignatureRefused", Map.of("reason", "a\nline", "detail", " "));
        assertThat(judged())
                .as("a reason that is none of the contract's")
                .isEqualTo(new TaskVerifier.Refused("Porelo refused the signature"));
    }

    @Test
    void aProjectThatListsNoSigningForThePlannerRefusesTheSignatureAndIsNotPorelodFailing() {
        // Harm: a project that lets no task sign for the planner would read as porelod failing,
        // so the person is told to look for a fault where the project file is what to mend.
        refuse("ServiceNotSigned", Map.of("service", "planner"));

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
            answer(answer);
            assertThat(judged())
                    .as("the answer %s", answer)
                    .isInstanceOf(TaskVerifier.Refused.class);
        }
    }

    @Test
    void anyOtherErrorSaysThatNothingWasJudged() {
        // Harm: an unreadable listing or a fault of the call read as a plain refusal hides that
        // nothing was judged; any of them read as success would let an unjudged task write.
        refuse(
                "CheckImpossible",
                Map.of("reason", "listingUnreadable", "detail", "the listing cannot be read"));
        assertThat(judged())
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "the listing cannot be read"));
        for (final String error : List.of("InvalidParameter", "SomeLaterError", "NotAllowed")) {
            refuse(error, Map.of("detail", "unchecked"));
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
        refuse("InvalidParameter", Map.of("parameter", "task"));
        assertThat(judged())
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "porelod refused the planner's call"));
    }

    @Test
    void aPorelodThatDoesNotAnswerRefusesSayingWhy() {
        // Harm: fail open would let an unverified task write; a silent refusal leaves the person
        // guessing why the task's calls fail.
        answers(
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
                                        SIGNATURE,
                                        WRITE))
                .isInstanceOf(TaskVerifier.Refused.class);
        assertThat(porelo.asked).as("nothing asked").isEmpty();
    }

    @Test
    void theMockModeRefusesEveryTask() {
        // Harm: a planner that reaches no Porelo must refuse every task, never let one through.
        assertThat(TaskVerifier.none("the mock mode").verify("walk357", FORM, SIGNATURE, WRITE))
                .isEqualTo(new TaskVerifier.Refused(CANNOT + "the mock mode"));
    }

    @Test
    void readingTheDescriptionIsAskedAsNoOperation() {
        // Harm: a task cannot read what its tools are made from, or the planner passes a request it
        // cannot name as harmless.
        answer("{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\",\"task\":\"coord\"}");
        assertThat(judged(AgentOperation.DESCRIPTION)).isInstanceOf(TaskVerifier.Certified.class);
        assertThat(porelo.asked.getLast().parameters())
                .containsEntry("kind", "none")
                .doesNotContainKeys("operation", "access");
    }

    @Test
    void aGrantThatDoesNotAllowTheOperationIsNoFaultOfTheSignature() {
        // Harm: a task is told its certificate is wrong where its grant is, or is let through.
        refuse(
                "ToolNotGranted",
                Map.of("service", "planner", "kind", "tool", "operation", "setIssueFields"));
        assertThat(judged()).isEqualTo(new TaskVerifier.NotGranted("setIssueFields"));
    }

    @Test
    void aPoreloThatDoesNotSayWhatItServesRefusesEveryTask() {
        // Harm: a task is let through, or judged by its signature alone, while nobody knows whether
        // Porelo judges its grant.
        for (final boolean silent : List.of(true, false)) {
            final FakePorelo unsaid = new FakePorelo();
            unsaid.answers(
                    call -> {
                        if (!call.method().equals("Info")) {
                            return Map.of(
                                    "principal",
                                    "task:walk357:coord",
                                    "project",
                                    "walk357",
                                    "task",
                                    "coord");
                        }
                        if (silent) {
                            throw new TaskRecords.Unanswered("porelod does not answer Info");
                        }
                        throw unsaid.refusal("Info", "Unavailable", Map.of());
                    });

            assertThat(new PoreloTaskVerifier(unsaid).verify("walk357", FORM, SIGNATURE, WRITE))
                    .as(silent ? "no answer" : "an error")
                    .isInstanceOfSatisfying(
                            TaskVerifier.Refused.class,
                            refused -> assertThat(refused.reason()).startsWith(CANNOT));
            assertThat(unsaid.asked)
                    .extracting(FakePorelo.Asked::method)
                    .as("the signature is never asked")
                    .containsExactly("Info");
        }
    }

    @Test
    void aPoreloThatJudgesNoGrantRefusesEveryTask() {
        // Harm: an older Porelo drops the operation and certifies the signature alone, so a task
        // granted nothing does everything.
        answer("{\"principal\":\"task:walk357:coord\",\"project\":\"walk357\",\"task\":\"coord\"}");
        for (final String older : List.of("1.1", "1.0", "0.9", "", "later")) {
            served = older;
            porelo.asked.clear();
            assertThat(judged())
                    .as("the version '%s'", older)
                    .isInstanceOfSatisfying(
                            TaskVerifier.Refused.class,
                            refused -> assertThat(refused.reason()).startsWith(CANNOT));
            assertThat(porelo.asked)
                    .as("nothing but the version is asked")
                    .extracting(FakePorelo.Asked::method)
                    .containsExactly("Info");
        }
        for (final String later : List.of("1.2", "1.10", "2.0")) {
            served = later;
            assertThat(judged())
                    .as("the version %s", later)
                    .isInstanceOf(TaskVerifier.Certified.class);
        }
    }
}
