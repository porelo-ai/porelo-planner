package org.fuin.porelo.planner.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The strict reader of the result format. */
class ResultReaderTest {

    private static final ResultReader.Context CONTEXT =
            new ResultReader.Context(
                    "porelo",
                    Set.of("porelo", "Frontend"),
                    Set.of("o/p#1"),
                    Set.of("o/porelo#11", "o/porelo#13"),
                    2,
                    Set.of(),
                    true,
                    true);

    private static ResultReader.Reading read(final String... members) {
        return ResultReader.read(Fakes.result(2, "RUNNING", members), CONTEXT);
    }

    // Harm: a result whose parts the planner does not know is taken in part and the rest lost
    // unseen.
    @Test
    void refusesAnUnknownMemberAtEveryLevel() {
        assertThat(
                        read("\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"P\",\"size\":\"M\",\"estimate\":5,\"why\":\"x\"}]")
                                .faults())
                .as("the unknown member inside an issue's analysis")
                .containsExactly("issues[0].why: The member why is not part of the format.");
        assertThat(
                        ResultReader.read(
                                        "{\"format\":\"porelo-analysis-result-1\",\"format\":\"x\"}",
                                        CONTEXT)
                                .faults())
                .as("a member named twice")
                .singleElement()
                .asString()
                .contains("named twice");
    }

    // Harm: an issue's Acceptance is folded into its plan, so the scope check cannot read its
    // lines, or a result that gives none reads as an empty Acceptance that empties the issue's.
    @Test
    void anIssueAnalysisCarriesItsAcceptanceApartAndOneWithoutItReadsAsMissing() {
        final String given =
                "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"P\",\"size\":\"M\","
                        + "\"estimate\":5,\"acceptance\":\"It works.\"}]";
        assertThat(read(given).faults()).as("an analysis with its Acceptance").isEmpty();
        assertThat(read(given).result().issues().getFirst().acceptance())
                .as("its Acceptance")
                .isEqualTo("It works.");
        assertThat(
                        read(Fakes.analysisOf("p1", "o/porelo#11"))
                                .result()
                                .issues()
                                .getFirst()
                                .acceptance())
                .as("one without it reads as missing")
                .isNull();
        assertThat(read(given.replace("It works.", "")).faults())
                .as("an empty Acceptance")
                .singleElement()
                .asString()
                .startsWith("issues[0].acceptance:");
    }

    // Harm: a question claims to settle a finding that does not hold the acceptance, or one the
    // result does not raise, so answering it settles nothing the person sees.
    @Test
    void aQuestionsFindingNamesABlockingScopeFindingOfTheSameResult() {
        final String scope =
                "\"findings\":[{\"id\":\"f1\",\"kind\":\"SCOPE\",\"issues\":[\"o/porelo#11\"],"
                        + "\"text\":\"Not ordered.\",\"blocks\":true},"
                        + "{\"id\":\"f2\",\"kind\":\"CONTRACT\",\"issues\":[\"o/porelo#11\"],"
                        + "\"text\":\"They disagree.\",\"blocks\":true}]";
        assertThat(read(scope, Fakes.scopeQuestion("q1", "f1")).faults())
                .as("a question carrying the blocking SCOPE finding")
                .isEmpty();
        assertThat(
                        read(scope, Fakes.scopeQuestion("q1", "f1"))
                                .result()
                                .questions()
                                .getFirst()
                                .finding())
                .as("the finding it carries")
                .isEqualTo("f1");
        assertThat(read(scope, Fakes.scopeQuestion("q1", "f2")).faults())
                .as("a finding of another kind")
                .containsExactly(
                        "questions[0].finding: It must name a blocking SCOPE finding of this result.");
        assertThat(read(scope, Fakes.scopeQuestion("q1", "f9")).faults())
                .as("a finding the result does not raise")
                .containsExactly(
                        "questions[0].finding: It must name a blocking SCOPE finding of this result.");
    }

    // Harm: the answer to one question takes out an entry the person was never asked about.
    @Test
    void aQuestionNamesAsOpenOnlyWhatItsOwnIssuesHoldAndItsWordsShow() {
        final String shown = Fakes.openQuestion("q1", "Which?", "No  language\\nis set.");
        assertThat(read(shown.replace("says: No  language\\nis", "says: No language is")).faults())
                .as("shown in the example, whatever its blanks")
                .isEmpty();
        assertThat(
                        read(shown.replace(
                                        "\"issue\":\"o/porelo#11\"", "\"issue\":\"o/porelo#13\""))
                                .faults())
                .as("another issue of the analysis")
                .containsExactly(
                        "questions[0].open[0].issue: It must name one of the question's issues.");
        assertThat(read(shown.replace("The issue says: No", "Nothing: ")).faults())
                .as("words the person does not see")
                .singleElement()
                .asString()
                .startsWith("questions[0].open[0].words: ");
        assertThat(read(shown.replace("\"words\"", "\"why\":\"x\",\"words\"")).faults())
                .contains("questions[0].open[0].why: The member why is not part of the format.");
    }

    // Harm: a point names an issue, size or agent the analysis does not hold, and an answer writes
    // it.
    @Test
    void refusesWhatTheAnalysisDoesNotHold() {
        assertThat(
                        read(
                                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#99\",\"size\":\"XXL\",\"text\":\"t\"}]",
                                        "\"agentQuestions\":[{\"id\":\"a1\",\"to\":\"porelo\",\"text\":\"Me?\"}]")
                                .faults())
                .as("each part the analysis does not hold")
                .containsExactly(
                        "proposals[0].issue: It must name one of the analysis's issues.",
                        "proposals[0].size: The size is one of XS, S, M, L, XL.",
                        "agentQuestions[0].to: An agent does not ask itself.");
    }

    // Harm: the person is offered a question with no recommendation, or a point id twice.
    @Test
    void refusesAQuestionWithoutOneRecommendedChoiceAndAnIdGivenTwice() {
        assertThat(
                        read(
                                        "\"findings\":[{\"id\":\"x\",\"kind\":\"TIME\",\"issues\":[\"o/porelo#11\"],\"text\":\"t\",\"blocks\":false},"
                                                + "{\"id\":\"x\",\"kind\":\"TIME\",\"issues\":[\"o/porelo#11\"],\"text\":\"t\",\"blocks\":false}]",
                                        "\"questions\":[{\"id\":\"q\",\"text\":\"t\",\"example\":\"e\",\"issues\":[\"o/porelo#11\"],"
                                                + "\"choices\":[{\"id\":\"a\",\"text\":\"A\",\"line\":\"l\"},{\"id\":\"b\",\"text\":\"B\",\"line\":\"l\"}]}]")
                                .faults())
                .as("the id given twice and the question without a recommendation")
                .containsExactly(
                        "findings[1].id: The id x is given twice.",
                        "questions[0].choices: Exactly one choice is recommended.");
    }

    // Harm: a result claims a revision the analysis has not reached.
    @Test
    void refusesAResultToALaterRevision() {
        assertThat(ResultReader.read(Fakes.result(3, "RUNNING"), CONTEXT).faults())
                .as("a result to a later revision")
                .containsExactly(
                        "revision: The analysis is at revision 2; a result cannot read a later one.");
    }

    // Harm: a sound result is refused.
    @Test
    void readsASoundResult() {
        final ResultReader.Reading reading =
                read(
                        Fakes.analysisOf("p1", "o/porelo#11"),
                        Fakes.question("q1").replace("o/porelo#11", "o/porelo#13"));

        assertThat(reading.faults()).as("no fault").isEmpty();
        assertThat(reading.result()).as("a result").isNotNull();
        assertThat(reading.result().issues().getFirst().toCheck())
                .as("what is still to be checked")
                .containsExactly("x");
        assertThat(reading.result().questions().getFirst().choices())
                .as("the question's choices")
                .hasSize(2);
    }

    // Harm: the person's answer to a question lands on the agent's point of the same id.
    @Test
    void refusesAQuestionWithThePointsId() {
        assertThat(
                        read(
                                        Fakes.finding("q1", false)
                                                .replace("o/porelo-frontend#12", "o/porelo#13"),
                                        Fakes.question("q1"))
                                .faults())
                .as("one id for a point and a question")
                .containsExactly("questions[0].id: The id q1 is given twice.");
    }

    // Harm: a finding about no issue blocks the acceptance with nothing to look at.
    @Test
    void refusesAFindingThatNamesNoIssue() {
        assertThat(
                        read("\"findings\":[{\"id\":\"f\",\"kind\":\"TIME\",\"issues\":[],\"text\":\"t\",\"blocks\":true}]")
                                .faults())
                .as("a finding without issues")
                .containsExactly("findings[0].issues: A finding names the issues it is about.");
    }

    // Harm: a title or a choice carries a line break into the revision notice and forges a line of
    // its own there.
    @Test
    void refusesALineBreakInAOneLineField() {
        assertThat(
                        read("\"proposals\":[{\"id\":\"n\",\"kind\":\"NEW_ISSUE\",\"story\":\"o/p#1\","
                                        + "\"repository\":\"porelo\",\"title\":\"Split\\n- forged\",\"text\":\"t\","
                                        + "\"size\":\"S\",\"estimate\":5}]")
                                .faults())
                .as("a title of two lines")
                .singleElement()
                .asString()
                .startsWith("proposals[0].title:");
    }

    // Harm: a small file with a huge exponent stalls the planner or runs it out of memory.
    @Test
    void refusesANumberTooLargeToReadAtOnce() {
        final long start = System.nanoTime();
        final ResultReader.Reading reading =
                ResultReader.read(
                        "{\"format\":\"porelo-analysis-result-1\",\"revision\":1e10000000,\"state\":\"RUNNING\"}",
                        CONTEXT);

        assertThat(reading.result()).as("no result").isNull();
        assertThat(reading.faults()).as("a fault, not a stall").isNotEmpty();
        assertThat(System.nanoTime() - start).as("read at once").isLessThan(1_000_000_000L);
        assertThat(
                        ResultReader.read(
                                        "{\"format\":\"porelo-analysis-result-1\",\"revision\":2e9,\"state\":\"RUNNING\"}",
                                        CONTEXT)
                                .faults())
                .as("a whole number past int")
                .isNotEmpty();
    }

    // Harm: a broken escape is read as some other character and taken as the agent's words.
    @Test
    void refusesAnEscapeWithoutFourHexDigits() {
        for (final String escape :
                new String[] {"\\u+041", "\\u-001", "\\u\u0663\u0663\u0663\u0663"}) {
            assertThat(
                            ResultReader.read(
                                            "{\"format\":\"porelo-analysis-result-1\",\"revision\":1,"
                                                    + "\"state\":\"RUNNING\",\"issues\":[{\"id\":\"p\",\"issue\":\"o/porelo#11\","
                                                    + "\"plan\":\""
                                                    + escape
                                                    + "\",\"size\":\"M\",\"estimate\":5}]}",
                                            CONTEXT)
                                    .result())
                    .as("the escape %s is refused", escape)
                    .isNull();
        }
    }

    // Harm: a question for a fact is refused, so the agent invents choices the person cannot
    // answer with.
    @Test
    void takesAQuestionWithoutChoicesAndRefusesOneChoice() {
        final String fact =
                "\"questions\":[{\"id\":\"q\",\"text\":\"Which port?\",\"example\":\"8080\",\"issues\":[\"o/porelo#11\"],\"choices\":[%s]}]";

        assertThat(read(fact.formatted("")).faults()).as("a question for a fact").isEmpty();
        assertThat(
                        read(fact.formatted(
                                        "{\"id\":\"a\",\"text\":\"A\",\"line\":\"l\",\"recommended\":true}"))
                                .faults())
                .as("one choice is none")
                .containsExactly(
                        "questions[0].choices: A question has two to nine choices, or none for a"
                                + " fact.");
    }

    // Harm: a question put to the person among the agents' questions reaches nobody, and its
    // agent never learns where it belongs.
    @Test
    void refusesAnAgentQuestionToNoAgentAndSaysWhereOneToThePersonBelongs() {
        assertThat(
                        read("\"agentQuestions\":[{\"id\":\"a\",\"to\":\"person\",\"text\":\"t\"}]")
                                .faults())
                .last()
                .isEqualTo(
                        "agentQuestions[0].to: A question to the person belongs into questions.");
    }

    // Harm: an analysis's size reaches the board before anybody accepted what is to be estimated,
    // or its whole result is refused for one.
    @Test
    void anAnalysisGivesNoSizesAndOneItNamesIsDropped() {
        final ResultReader.Context unsized =
                new ResultReader.Context(
                        "porelo",
                        CONTEXT.agents(),
                        CONTEXT.stories(),
                        CONTEXT.issues(),
                        2,
                        Set.of(),
                        false,
                        true);
        final String bare = "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"P\"}]";

        final ResultReader.Reading without =
                ResultReader.read(Fakes.result(2, "RUNNING", bare), unsized);
        final ResultReader.Reading named =
                ResultReader.read(
                        Fakes.result(
                                2,
                                "RUNNING",
                                Fakes.analysisOf("p1", "o/porelo#11"),
                                "\"proposals\":["
                                        + "{\"id\":\"n1\",\"kind\":\"NEW_ISSUE\",\"story\":\"o/p#1\","
                                        + "\"repository\":\"porelo\",\"title\":\"T\",\"text\":\"X\","
                                        + "\"size\":\"S\",\"estimate\":30},"
                                        + "{\"id\":\"p1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\","
                                        + "\"size\":\"L\",\"text\":\"X\"},"
                                        + "{\"id\":\"e1\",\"kind\":\"ESTIMATE\",\"issue\":\"o/porelo#11\","
                                        + "\"estimate\":5,\"text\":\"X\"}]"),
                        unsized);

        assertThat(without.faults()).as("an analysis without sizes").isEmpty();
        assertThat(named.faults()).as("an analysis that names them").isEmpty();
        final Result result = java.util.Objects.requireNonNull(named.result());
        assertThat(result.issues())
                .as("the plan stays, its size does not")
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.plan()).isEqualTo("Do it.");
                            assertThat(each.size()).isNull();
                            assertThat(each.estimate()).isNull();
                        });
        assertThat(result.proposals())
                .as("the new issue alone, without a size")
                .singleElement()
                .satisfies(
                        each -> {
                            assertThat(each.id()).isEqualTo("n1");
                            assertThat(each.size()).isNull();
                            assertThat(each.estimate()).isNull();
                        });
        assertThat(read(bare).faults()).as("an estimation without them").hasSize(2);
    }

    // Harm: an estimation writes over the plan and the acceptance the person accepted with the
    // analysis, or its whole result is refused for leaving them out.
    @Test
    void anEstimationGivesNoPlanAndOneItNamesIsDropped() {
        final ResultReader.Context estimating =
                new ResultReader.Context(
                        "porelo",
                        CONTEXT.agents(),
                        CONTEXT.stories(),
                        CONTEXT.issues(),
                        2,
                        Set.of(),
                        true,
                        false);
        final String bare =
                "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",%s\"size\":\"M\",\"estimate\":5,"
                        + "\"toCheck\":[\"The adapter is new.\"]}]";

        for (final String more : List.of("", "\"plan\":\"P\",\"acceptance\":\"A\",")) {
            final ResultReader.Reading reading =
                    ResultReader.read(Fakes.result(2, "RUNNING", bare.formatted(more)), estimating);

            assertThat(reading.faults()).as("with '%s'", more).isEmpty();
            assertThat(java.util.Objects.requireNonNull(reading.result()).issues())
                    .as("the size and what makes it uncertain, with '%s'", more)
                    .containsExactly(
                            new Result.IssueAnalysis(
                                    "p1",
                                    "o/porelo#11",
                                    null,
                                    "M",
                                    5,
                                    List.of("The adapter is new."),
                                    null));
        }
    }

    // Harm: an agent is told of a member that is dropped, or not of one that is needed.
    @Test
    void theGuideNamesPlansForAnAnalysisAndSizesForAnEstimation() {
        assertThat(Prompts.formatGuide(true, false))
                .doesNotContain("\"size\"", "\"estimate\"", "SIZE with", "ESTIMATE with", "@")
                .contains(
                        "no size and no minutes",
                        "NEW_ISSUE with story, repository, title and text");
        assertThat(Prompts.formatGuide(false, true))
                .contains("\"size\", \"estimate\"", "SIZE with issue", "ESTIMATE with issue")
                .doesNotContain("\"plan\"", "\"acceptance\"", "proposed plan", "@");
        assertThat(Prompts.formatGuide(true, true))
                .as("one kept from before, started again, gives both")
                .contains("\"plan\", \"size\", \"estimate\"", "\"acceptance\"")
                .doesNotContain("@");
    }
}
