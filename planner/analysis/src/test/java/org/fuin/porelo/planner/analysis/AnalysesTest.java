package org.fuin.porelo.planner.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.analysis.AnalysisView.Standing;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The analysis's rules, proven over fakes of its ports. */
class AnalysesTest {

    private final Fakes fakes = new Fakes();
    private Analyses analyses = fakes.analyses();

    private static AnalysisRefusal.Code code(final Throwable thrown) {
        return ((AnalysisRefusal) thrown).code();
    }

    // Harm: a plan's own result members are refused as unknown, or its order changes flood the
    // person's change list and hold the acceptance.
    @Test
    void anExtensionsMemberIsReadByItsReaderAndItsProposalFormsARevisionOutsideTheChangeList() {
        final Fakes.Order order = new Fakes.Order();
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());

        analyses.resultGiven(
                made.id(),
                "porelo",
                Fakes.result(1, "RUNNING", "\"order\":[\"o/porelo#13 first\"]"));

        final AnalysisView view = analyses.view(made.id());
        assertThat(made.chat()).as("the plan's chat is the analysis's chat").isEqualTo("plan-d1");
        assertThat(order.applied)
                .as("the plan's reader applied the agent's order")
                .containsExactly("o/porelo#13 first");
        assertThat(view.revision()).as("the order's change forms a revision").isEqualTo(2);
        assertThat(view.changes()).as("an order change is not the person's change").isEmpty();
        assertThat(view.agents().get(1).refused())
                .as("the extension's member is no unknown member")
                .isEmpty();
        assertThat(fakes.agents.starts.getFirst().given())
                .as("the extension's own file is given to the agents")
                .containsKey("order.md");
    }

    // Harm: a result whose order the plan never took counts as finished, so the analysis is
    // accepted without that order and nobody is told.
    @Test
    void aResultWhoseOrderCannotBeAppliedIsRefusedAndTheEarlierOneStandsAlsoAfterARestart() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")));
        order.refusing = "order: The plan changed.";

        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE", "\"order\":[\"a\"]"));
        order.refusing = null;

        final Analyses restarted = fakes.analyses();
        restarted.resume();
        for (final Analyses each : List.of(analyses, restarted)) {
            final AnalysisView view = each.view(id);
            final AnalysisView.AgentView agent = view.agents().get(1);
            assertThat(agent.refused())
                    .as("refused with the reason")
                    .containsExactly("order: The plan changed.");
            assertThat(agent.results()).as("the two results handed in").isEqualTo(2);
            assertThat(view.points())
                    .as("the earlier result stands")
                    .extracting(point -> Fakes.plain(point.key()))
                    .containsExactly("porelo/p1");
            assertThat(view.revision()).as("no revision formed").isEqualTo(1);
        }
        assertThat(order.applied).as("nothing applied at the restart either").isEmpty();
        assertThat(fakes.agents.toldTo(analyses.view(id).agents().get(1).task()))
                .as("the agent told once")
                .singleElement()
                .asString()
                .contains("refused", "order: The plan changed.");
    }

    // Harm: an order the plan held already is applied hours later, over the order the person gave
    // the plan since.
    @Test
    void anOrderThatChangedNothingIsNotAppliedAtALaterStart() {
        final Fakes.Order order = new Fakes.Order();
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        order.holds = true;
        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", "\"order\":[\"a\"]"));
        order.holds = false;
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        analyses.poll(id);

        analyses.extend(id, 2, 50_000_000L);

        assertThat(order.applied).as("nothing applied by the extension").isEmpty();
        assertThat(analyses.view(id).revision()).as("no revision formed").isEqualTo(1);
    }

    // Harm: an order whose application failed for a moment is forgotten as soon as another agent
    // hands in its result, and the analysis is accepted without it.
    @Test
    void anOrderWhoseApplicationThrewIsAppliedBeforeAnotherAgentsResultIsTaken() {
        final Fakes.Order order = new Fakes.Order();
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        final List<AnalysisView.AgentView> agents = analyses.view(id).agents();
        final List<String> results =
                List.of(
                        Fakes.result(1, "RUNNING", "\"order\":[\"a\"]"),
                        Fakes.result(1, "RUNNING"));
        for (int agent = 0; agent < results.size(); agent++) {
            fakes.agents.newest.put(
                    Objects.requireNonNull(agents.get(agent).task()).name(),
                    new AgentTasks.Newest(results.get(agent), Fakes.START.toString(), null));
        }
        order.failing = true;
        org.assertj.core.api.Assertions.catchThrowable(() -> analyses.poll(id));
        order.failing = false;

        analyses.poll(id);

        assertThat(order.applied).as("applied at the next poll").containsExactly("a");
        assertThat(analyses.view(id).revision()).as("its revision formed").isEqualTo(2);
        assertThat(analyses.view(id).agents())
                .as("the other agent's result is taken too")
                .extracting(AnalysisView.AgentView::results)
                .containsExactly(1, 1, 0);
    }

    // Harm: the analysis takes no result while an order cannot be applied, and the person waits
    // without a word.
    @Test
    void anOrderThatCannotBeAppliedYetIsNamedToThePersonWithTheReasonUntilItIs() {
        final Fakes.Order order = new Fakes.Order();
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        fakes.agents.newest.put(
                Objects.requireNonNull(analyses.view(id).agents().getFirst().task()).name(),
                new AgentTasks.Newest(
                        Fakes.result(1, "RUNNING", "\"order\":[\"a\"]"),
                        Fakes.START.toString(),
                        null));
        order.failing = true;

        org.assertj.core.api.Assertions.catchThrowable(() -> analyses.poll(id));

        final String line =
                "Frontend's order, which could not be set on the plan's draft yet and is tried"
                        + " again by itself: apply failed.";
        assertThat(analyses.view(id).waiting())
                .as("the agent, that it is tried again, and why")
                .contains(line);

        order.failing = false;
        analyses.poll(id);

        assertThat(analyses.view(id).waiting()).as("gone once applied").doesNotContain(line);
    }

    // Harm: an agent reads a plan's revision as the analysis's and asks for the wrong thing.
    @Test
    void aRevisionNoticeOfAPlanNamesThePlan() {
        final Fakes.Order order = new Fakes.Order();
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());

        analyses.resultGiven(
                made.id(),
                "porelo",
                Fakes.result(1, "RUNNING", "\"order\":[\"o/porelo#13 first\"]"));

        assertThat(fakes.agents.told)
                .as("each agent is told the plan's revision")
                .isNotEmpty()
                .allSatisfy(
                        told ->
                                assertThat(told.getValue())
                                        .startsWith("Revision 2 of the plan, from the planner:"));
        assertThat(order.asked)
                .as("the extension is handed the analysis and the revision it applies to")
                .containsExactly(made.id() + "@1");
    }

    // Harm: a stop after the result was taken and before the order's revision was written loses
    // the agents' move for good.
    @Test
    void aStopAfterATakenResultBeforeItsDraftChangeAppliesItAtTheRestart() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());
        order.failing = true;
        org.assertj.core.api.Assertions.catchThrowable(
                () ->
                        analyses.resultGiven(
                                made.id(),
                                "porelo",
                                Fakes.result(1, "RUNNING", "\"order\":[\"a\"]")));
        order.failing = false;

        final Analyses restarted = fakes.analyses();
        restarted.resume();

        assertThat(order.applied).as("the move applied once, at the restart").containsExactly("a");
        assertThat(restarted.view(made.id()).revision()).as("its revision formed").isEqualTo(2);
    }

    // Harm: an application that throws at the restart is never tried again in the same process,
    // so the agent's order is lost until the next restart.
    @Test
    void aResumeWhoseApplicationThrewTriesItAgain() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());
        order.failing = true;
        org.assertj.core.api.Assertions.catchThrowable(
                () ->
                        analyses.resultGiven(
                                made.id(),
                                "porelo",
                                Fakes.result(1, "RUNNING", "\"order\":[\"a\"]")));
        final Analyses restarted = fakes.analyses();
        org.assertj.core.api.Assertions.catchThrowable(restarted::resume);
        order.failing = false;

        restarted.resume();

        assertThat(order.applied).as("applied at the second try").containsExactly("a");
        assertThat(restarted.view(made.id()).revision()).as("its revision formed").isEqualTo(2);
    }

    // Harm: a stop after the order's revision was written and before the analysis journaled it
    // applies the move twice, or never forms the revision.
    @Test
    void aStopAfterTheDraftChangeBeforeItsRevisionFormsItOnceAtTheRestart() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());
        fakes.journal.failingKind = Event.Revised.class;
        org.assertj.core.api.Assertions.catchThrowable(
                () ->
                        analyses.resultGiven(
                                made.id(),
                                "porelo",
                                Fakes.result(1, "RUNNING", "\"order\":[\"a\"]")));
        fakes.journal.failingKind = null;

        final Analyses restarted = fakes.analyses();
        restarted.resume();

        assertThat(order.asked)
                .as("the same revision handed again")
                .containsExactly(made.id() + "@1", made.id() + "@1");
        assertThat(order.applied).as("the move written once").containsExactly("a");
        assertThat(restarted.view(made.id()).revision()).as("its revision formed").isEqualTo(2);
    }

    // Harm: an analysis of a draft whose stories changed runs on, drawing keys and answering for
    // stories the plan no longer holds.
    @Test
    void anEndedAnalysisStopsItsAgentsAndTakesNoMoreAnswersAlsoAfterARestart() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());

        analyses.end(made.id());

        assertThat(fakes.agents.stopped).as("every agent stopped").hasSize(3);
        assertThat(analyses.view(made.id()).state()).isEqualTo(AnalysisView.State.ENDED);
        assertThat(analyses.ofExtension(order.key())).as("no analysis of the key stands").isNull();
        final Analyses restarted = fakes.analyses();
        assertThat(restarted.view(made.id()).state())
                .as("ended after a restart")
                .isEqualTo(AnalysisView.State.ENDED);
        assertThatThrownBy(() -> restarted.acceptAll(made.id()))
                .as("no more answers")
                .isInstanceOf(AnalysisRefusal.class)
                .extracting(AnalysesTest::code)
                .isEqualTo(AnalysisRefusal.Code.ENDED);
    }

    // Harm: the draft finds an ended analysis, or none, for its key.
    @Test
    void theAnalysisOfAnExtensionsKeyIsTheOneNotEnded() {
        final Fakes.Order order = new Fakes.Order();
        final Made first =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.end(first.id());
        final Made second =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);

        assertThat(analyses.ofExtension(order.key())).isEqualTo(second.id());
        assertThat(analyses.ofExtension("plan/other")).isNull();
    }

    // Harm: the plan's reader cannot tell an agent's JSON null from a value and applies it.
    @Test
    void anExtensionIsHandedJsonNullAsItsOwnValue() {
        final Fakes.Order order = new Fakes.Order();
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());

        analyses.resultGiven(made.id(), "porelo", Fakes.result(1, "RUNNING", "\"order\":null"));

        assertThat(order.checked)
                .as("JSON null reaches the extension as Extension.JSON_NULL")
                .containsExactly(Extension.JSON_NULL);
        assertThat(analyses.view(made.id()).revision())
                .as("a null order changes nothing")
                .isEqualTo(1);
    }

    // Harm: an agent still on an older revision moves the order computed on it over the newer one.
    @Test
    void anExtensionsMemberOfAResultToAnOlderRevisionIsNotApplied() {
        final Fakes.Order order = new Fakes.Order();
        final Made made =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true);
        analyses.start(made.id());
        analyses.resultGiven(made.id(), "porelo", Fakes.result(1, "RUNNING", "\"order\":[\"a\"]"));

        analyses.resultGiven(
                made.id(), "Frontend", Fakes.result(1, "RUNNING", "\"order\":[\"b\"]"));

        assertThat(order.applied).as("only the move to the current revision").containsExactly("a");
        assertThat(analyses.view(made.id()).revision())
                .as("the stale move forms no revision")
                .isEqualTo(2);
    }

    // Harm: a restart over a journal whose extension is gone turns every taken result into a
    // refused one, unseen.
    @Test
    void aRestartRefusesAJournalWhoseExtensionNobodyFinds() {
        final Made made =
                analyses.make(
                        new Scope(List.of("o/p#1"), new Fakes.Order()), new Seen(Map.of()), true);

        assertThatThrownBy(fakes::analyses)
                .as("the restart names the missing extension")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(made.id())
                .hasMessageContaining("plan/d1");
    }

    // Harm: the person answers a point the agent has already replaced.
    @Test
    void aNewerResultReplacesTheAgentsOlderOne() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")));
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "RUNNING", Fakes.analysisOf("p2", "o/porelo#13")));

        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("only the newest result's points")
                .containsExactly("porelo/p2");
        assertThat(analyses.view(id).agents().get(1).results())
                .as("both results were taken")
                .isEqualTo(2);
    }

    // Harm: a result is taken only when the window hands it, so an agent's work never shows.
    @Test
    void aPollReadsEachAgentsNewestResultOnceAndWhatThePlannerFound() {
        final String id = fakes.started(analyses);
        final Task porelo = analyses.view(id).agents().get(1).task();
        fakes.agents.newest.put(
                porelo.name(),
                new AgentTasks.Newest(
                        Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")),
                        Fakes.START.toString(),
                        null));
        fakes.agents.newest.put(
                analyses.view(id).agents().get(0).task().name(),
                new AgentTasks.Newest(null, null, "too-large"));

        analyses.poll(id);
        analyses.poll(id);

        final AnalysisView view = analyses.view(id);
        assertThat(view.points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("the newest result read by the poll")
                .containsExactly("porelo/p1");
        assertThat(view.agents().get(1).results()).as("the same result is taken once").isEqualTo(1);
        assertThat(view.agents().get(0).found())
                .as("what the planner found at the agent's file")
                .isEqualTo("too-large");
    }

    // Harm: the acceptance of an analysis writes over the board's size and minutes, or names
    // them as changed and holds the acceptance.
    @Test
    void anAcceptedAnalysisWritesItsPlanAndNoSize() {
        final String id = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of())).id();
        analyses.start(id);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "DONE", Fakes.analysesOf("porelo"), Fakes.newIssue("n1")));
        Fakes.acceptWhole(analyses, id);

        assertThat(analyses.accepted(id)).as("the analysis is accepted").isTrue();
        assertThat(fakes.writes.done)
                .as("the plans and the new issue, no size and no estimate")
                .isNotEmpty()
                .noneMatch(each -> each.startsWith("size") || each.startsWith("estimate"));
        assertThat(fakes.agents.starts.getFirst().given().get("format.md"))
                .as("the format its agents are given")
                .isEqualTo(Prompts.formatGuide(true, false));
    }

    // Harm: an issue is filed twice, or one the person rejected is filed.
    @Test
    void anAcceptedNewIssueIsFiledOnceAndARejectedOneNever() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", Fakes.newIssue("n1")));
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "RUNNING", Fakes.newIssue("n2")));

        analyses.answer(id, Fakes.key(analyses, id, "porelo/n1"), new Answer.Accept());
        analyses.answer(
                id, Fakes.key(analyses, id, "Frontend/n2"), new Answer.Reject("Not needed."));
        analyses.resultGiven(id, "porelo", Fakes.result(2, "RUNNING", Fakes.newIssue("n1")));
        assertThatThrownBy(
                        () ->
                                analyses.answer(
                                        id,
                                        Fakes.key(analyses, id, "porelo/n1"),
                                        new Answer.Accept()))
                .as("a point accepted is not accepted again")
                .isInstanceOf(AnalysisRefusal.class);
        analyses.acceptAll(id);

        assertThat(fakes.writes.done)
                .as("one issue filed, the rejected one never")
                .containsExactly("file o/porelo#101 Split");
        assertThat(analyses.view(id).changes())
                .extracting(AnalysisView.Change::line)
                .as("the filed issue is the person's change")
                .containsExactly("New issue o/porelo#101 \"Split\" in o/p#1, S, 30 min");
    }

    // Harm: the issue the person just filed cannot be named by any agent, so every result after
    // the revision is refused.
    @Test
    void anIssueFiledInTheAnalysisIsOneOfItsIssuesFromThen() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", Fakes.newIssue("n1")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/n1"), new Answer.Accept());

        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        2,
                        "RUNNING",
                        Fakes.newIssue("n1"),
                        Fakes.analysisOf("p9", "o/porelo#101")));

        final AnalysisView view = analyses.view(id);
        assertThat(view.agents().get(1).refused()).as("the filed issue is known").isEmpty();
        assertThat(view.points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("the analysis of the filed issue is a point")
                .contains("porelo/p9");
        assertThat(analyses.again(id)).as("the agents start anew over it").hasSize(3);
        assertThat(fakes.agents.starts.getLast().analysis())
                .as("of the same analysis")
                .isEqualTo(id);
        assertThat(view.bound())
                .as("the bound counted when the agents started")
                .isEqualTo(120_000_000L);
        assertThat(analyses.view(id).bound())
                .as("analyzing again counts the filed issue in the bound")
                .isEqualTo(160_000_000L);
    }

    // Harm: the person cannot get past a finding they judged wrong.
    @Test
    void aRejectedBlockingFindingNoLongerHoldsTheAcceptance() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", Fakes.finding("f1", true)));
        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id))
                .as("the blocking finding refuses the acceptance")
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal ->
                                assertThat(refusal.reasons())
                                        .as("the refusal names the finding")
                                        .containsExactly("The finding Architect/f1 blocks."));

        analyses.answer(
                id,
                Fakes.key(analyses, id, "Architect/f1"),
                new Answer.Reject("It is agreed already."));
        Fakes.acceptWhole(analyses, id);

        assertThat(analyses.view(id).state())
                .as("accepted once the finding is rejected")
                .isEqualTo(AnalysisView.State.ACCEPTED);
    }

    // Harm: a blocking finding accepted by mistake, or with Accept all, holds the analysis for
    // good.
    @Test
    void anAcceptedBlockingFindingCanStillBeRejectedToLiftIt() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", Fakes.finding("f1", true)));
        analyses.acceptAll(id);
        assertThat(analyses.view(id).waiting())
                .as("an accepted blocking finding still blocks")
                .containsExactly("The finding Architect/f1 blocks.");

        analyses.answer(id, Fakes.key(analyses, id, "Architect/f1"), new Answer.Reject("Settled."));
        Fakes.acceptWhole(analyses, id);

        assertThat(analyses.view(id).state())
                .as("the rejection lifts it")
                .isEqualTo(AnalysisView.State.ACCEPTED);
    }

    // Harm: the person accepts an analysis an agent has not read since the last change.
    @Test
    void theAcceptanceIsRefusedWhileAnAgentHasNoResultToTheCurrentRevision() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", Fakes.newIssue("n1")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/n1"), new Answer.Accept());
        fakes.allGive(analyses, id, 1);

        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id))
                .as("refused while results are to revision 1")
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal ->
                                assertThat(refusal.reasons())
                                        .as("each agent without a result to revision 2")
                                        .contains(
                                                "Frontend has no result to revision 2.",
                                                "porelo has no result to revision 2.",
                                                "Architect has no result to revision 2."));
        fakes.allGive(analyses, id, 2);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted once all read revision 2").isTrue();
    }

    // Harm: the analysis is accepted with a part in an issue's plan that neither the order nor an
    // approved design names, or the person's choice about it is lost and the part built anyway.
    @Test
    void aScopeFindingHoldsTheAcceptanceUntilItsQuestionIsAnsweredAndTheChoiceIsWritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1, "ASKING", Fakes.scopeFinding("f1", "q1"), Fakes.analysesOf("porelo")));

        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id))
                .as("refused while the SCOPE finding's question is open")
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal ->
                                assertThat(refusal.reasons())
                                        .as("the finding and its question")
                                        .containsExactly(
                                                "The finding porelo/f1 blocks.",
                                                "The question porelo/q1 to you is open."));
        assertThat(analyses.view(id).questions().getFirst().question().finding())
                .as("the view names the finding the question carries")
                .isEqualTo("f1");

        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1, "DONE", Fakes.scopeFinding("f1", "q1"), Fakes.analysesOf("porelo")));
        Fakes.acceptWhole(analyses, id);

        assertThat(analyses.accepted(id)).as("answering the question settles the finding").isTrue();
        assertThat(fakes.writes.done)
                .filteredOn(line -> line.startsWith("decision"))
                .as("the chosen choice under the issue's Operator decisions")
                .containsExactly(
                        "decision o/porelo#11 Keep the setting? Drop it: Build only the order.");
    }

    // Harm: a finding of two questions is told as settled while the person still owes one answer.
    @Test
    void aScopeFindingOfTwoQuestionsBlocksUntilBothAreAnswered() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String two =
                Fakes.scopeFinding("f1", "q1").replaceFirst("]$", "")
                        + ","
                        + Fakes.scopeQuestion("q2", "f1").substring("\"questions\":[".length());
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "ASKING", two, Fakes.analysesOf("porelo")));

        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        assertThat(analyses.view(id).waiting())
                .as("one of two answered")
                .contains("The finding porelo/f1 blocks.");

        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q2"), "a", null)),
                Fakes.ANY_DECISION);
        assertThat(analyses.view(id).waiting())
                .as("both answered")
                .doesNotContain("The finding porelo/f1 blocks.");
    }

    // Harm: the screen shows a finding as settled by an answer that no longer carries it, while the
    // acceptance is refused for it.
    @Test
    void anAnsweredQuestionItsAgentDroppedIsShownButNoLongerCarriesTheFinding() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String both = Fakes.scopeFinding("f1", "q1");
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "ASKING", both, Fakes.analysesOf("porelo")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);

        final String alone = both.substring(0, both.indexOf(",\"questions\""));
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "DONE", alone, Fakes.analysesOf("porelo")));

        final AnalysisView view = analyses.view(id);
        assertThat(view.waiting()).contains("The finding porelo/f1 blocks.");
        assertThat(view.questions())
                .singleElement()
                .satisfies(
                        question -> {
                            assertThat(question.answer()).as("the answer stays").isNotNull();
                            assertThat(question.question().finding()).as("carries").isNull();
                        });
    }

    // Harm: an analysis is accepted while a question is still open.
    @Test
    void theAcceptanceIsRefusedWhileAQuestionToThePersonOrBetweenAgentsIsOpen() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "ASKING", Fakes.question("q1"), Fakes.analysesOf("porelo")));
        analyses.resultGiven(
                id,
                "Frontend",
                Fakes.result(
                        1,
                        "RUNNING",
                        Fakes.analysesOf("Frontend"),
                        "\"agentQuestions\":[{\"id\":\"a1\",\"to\":\"porelo\",\"text\":\"Which API?\"}]"));

        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id))
                .as("refused while questions are open")
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal ->
                                assertThat(refusal.reasons())
                                        .as("both open questions are named")
                                        .containsExactlyInAnyOrder(
                                                "The question porelo/q1 to you is open.",
                                                "Frontend asks porelo (Frontend/a1)."));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "DONE", Fakes.analysesOf("Frontend")));
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "DONE", Fakes.question("q1"), Fakes.analysesOf("porelo")));
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted once both are answered").isTrue();
    }

    // Harm: loose stories get an order or a release gate nobody asked for.
    @Test
    void anAnalysisWithoutExtensionHasNoOrder() {
        final String id = fakes.started(analyses);

        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", "\"order\":[\"x\"]"));

        final AnalysisView view = analyses.view(id);
        assertThat(view.extension()).as("no extension").isNull();
        assertThat(view.chat()).as("a chat of its own").isEqualTo("analysis-" + id);
        assertThat(view.revision()).as("no order moved").isEqualTo(1);
        assertThat(view.agents().get(1).refused())
                .as("the order member is unknown here")
                .containsExactly("order: The member order is not part of the format.");
        assertThat(fakes.agents.starts.getFirst().given())
                .as("only the analysis's own files")
                .containsOnlyKeys("stories.md", "answers.md", "format.md");
    }

    // Harm: a restart loses the person's answers, the revision or the agents' tasks.
    @Test
    void theJournalRestoresAnAnalysisAfterARestart() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "ASKING", Fakes.newIssue("n1"), Fakes.question("q1")));
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "RUNNING", Fakes.finding("f1", true)));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/n1"), new Answer.Accept());
        analyses.answer(id, Fakes.key(analyses, id, "Frontend/f1"), new Answer.Reject("No."));
        analyses.answerQuestions(
                id,
                List.of(
                        new QuestionAnswer(
                                Fakes.key(analyses, id, "porelo/q1"), null, "My words.")),
                Fakes.ANY_DECISION);

        final AnalysisView before = analyses.view(id);
        final AnalysisView after = fakes.analyses().view(id);

        assertThat(after).as("the restarted view equals the one before").isEqualTo(before);
        assertThat(after.revision()).as("the filed issue's revision").isEqualTo(2);
        assertThat(fakes.writes.done)
                .as("nothing is written again at the restart")
                .containsExactly("file o/porelo#101 Split");
    }

    // Harm: Accept all applies the changes one revision each, or overrides the person's answers.
    @Test
    void acceptAllAppliesEveryOpenPointAsOneRevisionAndLeavesAnsweredOnes() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"Bigger.\"},"
                                + "{\"id\":\"e1\",\"kind\":\"ESTIMATE\",\"issue\":\"o/porelo#13\",\"estimate\":20,\"text\":\"Docs.\"},"
                                + "{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\",\"issue\":\"o/porelo#13\",\"blocker\":\"o/porelo#11\",\"text\":\"After.\"}]"));
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "RUNNING", Fakes.finding("f1", false)));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/b1"), new Answer.Reject("Not so."));

        analyses.acceptAll(id);

        final AnalysisView view = analyses.view(id);
        assertThat(view.revision()).as("one revision for all").isEqualTo(2);
        assertThat(view.changes())
                .as("each applied change, the rejected one not")
                .containsExactly(
                        new AnalysisView.Change(2, "o/porelo#11: size M -> L"),
                        new AnalysisView.Change(2, "o/porelo#13: estimate none -> 20 min"));
        assertThat(view.points())
                .extracting(point -> Fakes.plain(point.key()), AnalysisView.PointView::standing)
                .as("the rejected point stays rejected")
                .containsExactly(
                        tuple("porelo/s1", Standing.ACCEPTED),
                        tuple("porelo/e1", Standing.ACCEPTED),
                        tuple("porelo/b1", Standing.REJECTED),
                        tuple("Architect/f1", Standing.ACCEPTED));
        assertThat(fakes.writes.done)
                .as("the writes of the accepted proposals")
                .containsExactly("size o/porelo#11 L", "estimate o/porelo#13 20");
        final Task porelo = view.agents().get(1).task();
        assertThat(fakes.agents.toldTo(porelo))
                .as("one notice of the revision")
                .containsExactly(
                        "Revision 2 of the analysis, from the planner:\n- o/porelo#11: size M -> L\n"
                                + "- o/porelo#13: estimate none -> 20 min\n"
                                + "Hand in your result again with `revision` 2, changed or not: the"
                                + " analysis waits for a result of every agent to this revision.");
    }

    // Harm: an agent a new revision does not touch rests on its older result, and the analysis
    // waits for it without end.
    @Test
    void theStartPromptAsksForAResultToEachLaterRevision() {
        final Agent agent =
                new Agent(
                        "porelo",
                        Agent.Kind.LANE,
                        List.of("porelo"),
                        false,
                        "analyst",
                        "claude",
                        "model",
                        null);

        assertThat(Prompts.prompt("a1", agent, 1, true))
                .as("a result to each later revision, also where nothing changes for the agent")
                .endsWith(
                        "Each later revision reaches your inbox: read it and hand in your result"
                                + " again with `revision` set to its number, changed or not, since the"
                                + " analysis waits for a result of every agent to it.");
    }

    // Harm: two size changes of one issue name the size it had before both, so the person reads a
    // change that never happened.
    @Test
    void eachChangeOfOneIssueNamesTheValueTheChangeBeforeLeft() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"}]"));
        analyses.resultGiven(
                id,
                "Architect",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":[{\"id\":\"s2\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"XL\",\"text\":\"t\"}]"));

        analyses.answer(id, Fakes.key(analyses, id, "porelo/s1"), new Answer.Accept());
        analyses.answer(id, Fakes.key(analyses, id, "Architect/s2"), new Answer.Accept());

        assertThat(analyses.view(id).changes())
                .extracting(AnalysisView.Change::line)
                .as("the second change starts where the first ended")
                .containsExactly("o/porelo#11: size M -> L", "o/porelo#11: size L -> XL");
    }

    // Harm: Accept all that fails midway files an issue again when the person tries again.
    @Test
    void acceptAllThatFailsMidwayKeepsWhatItAppliedAndAppliesNothingTwice() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        Fakes.newIssue("n1")
                                .replace(
                                        "]",
                                        ",{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"}]")));
        fakes.writes.failing = "size";

        assertThatThrownBy(() -> analyses.acceptAll(id))
                .as("the refused write is named")
                .isInstanceOf(AnalysisRefusal.class);
        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()), AnalysisView.PointView::standing)
                .as("the issue filed beside the failure is accepted")
                .containsExactly(
                        tuple("porelo/n1", Standing.ACCEPTED), tuple("porelo/s1", Standing.OPEN));
        assertThat(analyses.view(id).revision())
                .as("what was applied forms its revision")
                .isEqualTo(2);

        fakes.writes.failing = null;
        analyses.acceptAll(id);

        assertThat(fakes.writes.done)
                .as("the issue is filed once")
                .containsExactly("file o/porelo#101 Split", "size o/porelo#11 L");
    }

    // Harm: an answer never reaches the agent that asked, or a question left out counts as
    // answered.
    @Test
    void aBlockOfAnswersReachesTheAskingAgentsInboxAndALeftOutQuestionStaysOpen() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "ASKING",
                        "\"questions\":[{\"id\":\"q1\",\"text\":\"Which?\",\"example\":\"E.\",\"issues\":[\"o/porelo#11\"],"
                                + "\"choices\":[{\"id\":\"a\",\"text\":\"A\",\"line\":\"1\",\"recommended\":true},{\"id\":\"b\",\"text\":\"B\",\"line\":\"2\"}]},"
                                + "{\"id\":\"q2\",\"text\":\"How?\",\"example\":\"E.\",\"issues\":[\"o/porelo#13\"],"
                                + "\"choices\":[{\"id\":\"a\",\"text\":\"A\",\"line\":\"1\",\"recommended\":true},{\"id\":\"b\",\"text\":\"B\",\"line\":\"2\"}]}]"));

        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "b", "And more.")),
                Fakes.ANY_DECISION);

        final AnalysisView view = analyses.view(id);
        assertThat(view.questions())
                .extracting(
                        question -> Fakes.plain(question.key()),
                        AnalysisView.QuestionView::standing)
                .as("the answered question, the other still open")
                .containsExactly(
                        tuple("porelo/q1", Standing.ANSWERED), tuple("porelo/q2", Standing.OPEN));
        assertThat(fakes.agents.toldTo(view.agents().get(1).task()))
                .as("the answer in the asking agent's inbox")
                .containsExactly("The person answered your questions:\n- q1: B; And more.");
        assertThat(fakes.agents.toldTo(view.agents().get(0).task()))
                .as("nothing to an agent that did not ask")
                .isEmpty();
        assertThatThrownBy(
                        () ->
                                analyses.answerQuestions(
                                        id,
                                        List.of(
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q2"),
                                                        "z",
                                                        null)),
                                        Fakes.ANY_DECISION))
                .as("a choice the question does not offer")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .as("refused as an unknown choice")
                                        .isEqualTo(AnalysisRefusal.Code.UNKNOWN_CHOICE));
    }

    // Harm: an answer no issue can take is recorded, which nothing can change later, and refuses
    // every acceptance; or an answer written nowhere is refused.
    @Test
    void anAnswerIsJudgedByTheWholeDecisionItWritesBeforeAnythingOfItsBlockIsRecorded() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "ASKING", Fakes.scopeFinding("f1", "q1")));
        final List<String> judged = new java.util.ArrayList<>();

        assertThatThrownBy(
                        () ->
                                analyses.answerQuestions(
                                        id,
                                        List.of(
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "Frontend/q1"),
                                                        "a",
                                                        null),
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q1"),
                                                        "b",
                                                        "Yes.")),
                                        (question, decision) -> {
                                            judged.add(Fakes.plain(question) + ": " + decision);
                                            throw new IllegalArgumentException("refused");
                                        }))
                .as("the judge's own refusal")
                .hasMessage("refused");

        assertThat(judged)
                .as("each decision as its issue would hold it, up to the one refused")
                .containsExactly("Frontend/q1: Which? A: First.");
        assertThat(analyses.view(id).questions())
                .extracting(AnalysisView.QuestionView::standing)
                .as("both questions stay open")
                .containsOnly(Standing.OPEN);
        assertThat(fakes.agents.told).as("no agent is told").isEmpty();
        judged.clear();
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "b", "Yes.")),
                (question, decision) -> judged.add(Fakes.plain(question) + ": " + decision));
        assertThat(judged)
                .containsExactly(
                        "porelo/q1: Keep the setting? Keep it: Build the setting too.; Yes.");
    }

    // Harm: one answer given on the console keeps the person's other answers of its block from
    // their agents, or is overwritten or told a second time.
    @Test
    void aBlockLeavesOutAQuestionAnsweredAlreadyAndRecordsAndTellsTheOthersAlone() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.resultGiven(
                id, "Frontend", Fakes.result(1, "ASKING", Fakes.scopeFinding("f1", "q1")));
        final AnalysisView view = analyses.view(id);
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "Frontend/q1"), "a", null)),
                Fakes.ANY_DECISION);
        final List<String> judged = new java.util.ArrayList<>();
        final List<QuestionAnswer> block =
                List.of(
                        new QuestionAnswer(Fakes.key(analyses, id, "Frontend/q1"), "b", "Dropped."),
                        new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "b", null));

        final List<String> already =
                analyses.answerQuestions(id, block, (question, decision) -> judged.add(question));

        assertThat(already)
                .as("the one left out")
                .containsExactly(Fakes.key(analyses, id, "Frontend/q1"));
        assertThat(judged)
                .as("the answer dropped is not judged")
                .containsExactly(Fakes.key(analyses, id, "porelo/q1"));
        assertThat(fakes.analyses().view(id).questions())
                .extracting(
                        question -> Fakes.plain(question.key()), AnalysisView.QuestionView::answer)
                .as("what the journal holds")
                .containsExactlyInAnyOrder(
                        tuple(
                                "Frontend/q1",
                                new QuestionAnswer(
                                        Fakes.key(analyses, id, "Frontend/q1"), "a", null)),
                        tuple(
                                "porelo/q1",
                                new QuestionAnswer(
                                        Fakes.key(analyses, id, "porelo/q1"), "b", null)));
        assertThat(fakes.agents.toldTo(view.agents().get(0).task()))
                .as("the console's answer once")
                .hasSize(1);
        assertThat(fakes.agents.toldTo(view.agents().get(1).task()))
                .as("the answer taken")
                .containsExactly("The person answered your questions:\n- q1: B");

        assertThat(analyses.answerQuestions(id, block, Fakes.ANY_DECISION))
                .as("a block answered already as a whole, in the order sent")
                .containsExactly(
                        Fakes.key(analyses, id, "Frontend/q1"),
                        Fakes.key(analyses, id, "porelo/q1"));
        assertThat(fakes.agents.told).as("nobody is told again").hasSize(2);
    }

    // Harm: a block that names a question twice records one of two answers the person did not
    // choose between, or a wrong block loses its other answers' refusal.
    @Test
    void aQuestionNamedTwiceStillRefusesTheWholeBlock() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));

        assertThatThrownBy(
                        () ->
                                analyses.answerQuestions(
                                        id,
                                        List.of(
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q1"),
                                                        "a",
                                                        null),
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q1"),
                                                        "b",
                                                        null)),
                                        Fakes.ANY_DECISION))
                .as("a question named twice")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown)).isEqualTo(AnalysisRefusal.Code.ANSWERED));
        assertThat(analyses.view(id).questions())
                .extracting(AnalysisView.QuestionView::standing)
                .as("nothing is recorded")
                .containsOnly(Standing.OPEN);
    }

    // Harm: one agent's inbox that fails keeps the other agents from the person's answers.
    @Test
    void anAnswerThatCannotReachOneAgentStillReachesTheOthers() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "ASKING", Fakes.question("q1")));
        final AnalysisView view = analyses.view(id);
        fakes.agents.failing.add(view.agents().get(0).task().name());

        assertThatThrownBy(
                        () ->
                                analyses.answerQuestions(
                                        id,
                                        List.of(
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "Frontend/q1"),
                                                        "a",
                                                        null),
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q1"),
                                                        "b",
                                                        null)),
                                        Fakes.ANY_DECISION))
                .as("the failed inbox is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(fakes.agents.toldTo(view.agents().get(1).task()))
                .as("the other agent got its answer")
                .containsExactly("The person answered your questions:\n- q1: B");
        assertThat(analyses.view(id).questions())
                .extracting(AnalysisView.QuestionView::standing)
                .as("both answers are journaled")
                .containsOnly(Standing.ANSWERED);

        fakes.agents.failing.clear();
        final List<QuestionAnswer> again =
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "Frontend/q1"), "a", null));
        assertThat(analyses.answerQuestions(id, again, Fakes.ANY_DECISION))
                .as("answered already")
                .containsExactly(Fakes.key(analyses, id, "Frontend/q1"));
        assertThat(fakes.agents.toldTo(view.agents().get(0).task()))
                .as("sent again, the answer that never arrived reaches its agent")
                .containsExactly("The person answered your questions:\n- q1: A");
        analyses.answerQuestions(id, again, Fakes.ANY_DECISION);
        assertThat(fakes.agents.told).as("each agent is told once").hasSize(2);
    }

    // Harm: a block the planner cannot read as a whole is taken in part.
    @Test
    void anUnknownChoiceOfAQuestionAnsweredAlreadyRefusesTheWholeBlock() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "Frontend/q1"), "a", null)),
                Fakes.ANY_DECISION);

        assertThatThrownBy(
                        () ->
                                analyses.answerQuestions(
                                        id,
                                        List.of(
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "Frontend/q1"),
                                                        "z",
                                                        null),
                                                new QuestionAnswer(
                                                        Fakes.key(analyses, id, "porelo/q1"),
                                                        "b",
                                                        null)),
                                        Fakes.ANY_DECISION))
                .as("a choice the question does not offer")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .isEqualTo(AnalysisRefusal.Code.UNKNOWN_CHOICE));
        assertThat(analyses.view(id).questions())
                .filteredOn(question -> Fakes.plain(question.key()).equals("porelo/q1"))
                .extracting(AnalysisView.QuestionView::standing)
                .as("the other question stays open")
                .containsExactly(Standing.OPEN);
    }

    // Harm: Analyze again throws the person's answers away.
    @Test
    void analyzeAgainKeepsTheAnswersAndHandsThemToTheNewAgents() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        final List<Task> first =
                List.copyOf(analyses.view(id).agents().stream().map(a -> a.task()).toList());

        final Map<String, Task> again = analyses.again(id);
        analyses.poll(id);

        assertThat(fakes.agents.stopped)
                .as("the old agents are stopped by the next poll")
                .containsExactlyElementsOf(first);
        assertThat(again).as("three new agents").hasSize(3).doesNotContainValue(first.getFirst());
        assertThat(fakes.agents.starts.getLast().given().get("answers.md"))
                .as("the answer handed to the new agents")
                .contains("- porelo/q1: choice a");
        assertThat(fakes.analyses().view(id).agents().get(1).task())
                .as("a restart reads the new task")
                .isEqualTo(again.get("porelo"));
    }

    // Harm: Analyze again that cannot start a new agent leaves the analysis with no agent running.
    @Test
    void analyzeAgainThatCannotStartAnAgentKeepsTheOldOnesRunning() {
        final String id = fakes.started(analyses);
        final List<Task> first =
                List.copyOf(analyses.view(id).agents().stream().map(a -> a.task()).toList());
        fakes.agents.failStart = 6;

        assertThatThrownBy(() -> analyses.again(id))
                .as("the failed start is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(fakes.agents.stopped)
                .as("only the two new agents are stopped")
                .hasSize(2)
                .doesNotContainAnyElementsOf(first);
        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::task)
                .as("the old agents stay the analysis's")
                .containsExactlyElementsOf(first);
        assertThat(analyses.view(id).state())
                .as("still running")
                .isEqualTo(AnalysisView.State.RUNNING);
    }

    // Harm: tokens already spent count against no bound.
    @Test
    void aStartThatFailsAfterItsFirstAgentCountsThatAgentsTask() {
        final String id = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true).id();
        fakes.agents.failStart = 2;
        assertThatThrownBy(() -> analyses.start(id)).isInstanceOf(IllegalStateException.class);
        final Task first = task(id, 1);

        assertThat(fakes.agents.stopped).as("the first agent is stopped").containsExactly(first);
        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.MADE);
        assertThat(analyses.view(id).tasksStarted()).as("the one that ran").isOne();

        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        analyses.start(id);
        analyses.poll(id);

        assertThat(fakes.agents.usageOf).as("whose usage is read").hasSize(4).contains(first);
        assertThat(fakes.agents.usageSince)
                .as("since the start that failed")
                .isEqualTo(Fakes.START);
    }

    // Harm: an agent whose stop failed as its start broke off spends on for as long as the person's
    // next start takes, or that start's own agents are stopped as they come up.
    @Test
    void aStopOwedFromABrokenStartIsTriedAgainWhileTheNextStartGoesOn() throws Exception {
        final String id = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true).id();
        final Task first = task(id, 1);
        fakes.agents.failStart = 2;
        fakes.agents.failing.add(first.name());
        assertThatThrownBy(() -> analyses.start(id)).isInstanceOf(IllegalStateException.class);
        fakes.agents.failing.clear();

        // The next start's first agent stands, and its second waits.
        fakes.agents.heldFrom = 4;
        fakes.agents.startsHeld = new java.util.concurrent.CountDownLatch(1);
        final var next = java.util.concurrent.CompletableFuture.runAsync(() -> analyses.start(id));
        assertThat(fakes.agents.starting.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("the owed one alone").containsExactly(first);
        fakes.agents.freeStarts();
        next.get(30, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.RUNNING);
        assertThat(fakes.agents.stopped).as("still").containsExactly(first);
    }

    // Harm: an agent nobody knows spends without a bound.
    @Test
    void anAgentOfAStartThePlannerDidNotSurviveIsStoppedAndCounted() {
        final String id = fakes.started(analyses);
        final Task first = task(id, 1);
        reopenedAfter(id, Event.AgentStarted.class);

        assertThat(analyses.view(id).state()).as("as before").isEqualTo(AnalysisView.State.MADE);
        analyses.poll(id);

        assertThat(fakes.agents.stopped).containsExactly(first);
        assertThat(analyses.view(id).tasksStarted()).isOne();
    }

    // Harm: an agent Porelo was still starting as the planner stopped is lost, and spends unseen.
    @Test
    void aStartNoAnswerIsRecordedOfIsAskedForUntilPoreloKnowsWhatBecameOfIt() {
        final String id = fakes.started(analyses);
        final Task first = task(id, 1);
        fakes.agents.became.clear();
        final String key = reopenedAfter(id, Event.Starting.class);

        fakes.agents.became.put(key, new AgentTasks.Became.UnderWay());
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("still being started").isEmpty();
        assertThat(analyses.view(id).tasksStarted()).isZero();

        fakes.agents.became.put(key, new AgentTasks.Became.Ran(first));
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("known now").containsExactly(first);
        assertThat(analyses.view(id).tasksStarted()).isOne();
    }

    // Harm: one task counts as two, so the person reads of an agent that never ran.
    @Test
    void anAgentsStartWrittenTwiceCountsOnce() {
        final String id = fakes.started(analyses);
        final List<Event> all = new java.util.ArrayList<>(fakes.journal.events(id));
        final Event first =
                all.stream().filter(Event.AgentStarted.class::isInstance).findFirst().orElseThrow();
        all.add(all.indexOf(first), first);
        fakes.journal.events.put(id, all);

        assertThat(fakes.analyses().view(id).tasksStarted()).isEqualTo(3);
    }

    // Harm: the old agents, whose work goes on, are stopped or forgotten.
    @Test
    void analyzeAgainThePlannerDidNotSurviveKeepsTheOldAgents() {
        final String id = fakes.started(analyses);
        final List<Task> old =
                analyses.view(id).agents().stream().map(AnalysisView.AgentView::task).toList();
        analyses.again(id);
        fakes.agents.stopped.clear();
        final List<Event> all = fakes.journal.events(id);
        final int again =
                all.indexOf(
                        all.stream()
                                .filter(Event.AgentStarted.class::isInstance)
                                .skip(3)
                                .findFirst()
                                .orElseThrow());
        fakes.journal.events.put(id, new java.util.ArrayList<>(all.subList(0, again + 1)));
        analyses = fakes.analyses();

        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("the new one alone").containsExactly(task(id, 4));
        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::task)
                .containsExactlyElementsOf(old);
        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.RUNNING);
    }

    // Harm: the records of tasks that ended before Analyze again are no longer read, so the usage
    // stays unread and stops the new agents.
    @Test
    void anAnalysisStartedBeforeItsAgentsWereRecordedOneByOneKeepsItsFirstStart() {
        final String id = fakes.started(analyses);
        fakes.journal.events.put(
                id,
                new java.util.ArrayList<>(
                        fakes.journal.events(id).stream()
                                .filter(event -> !(event instanceof Event.Starting))
                                .filter(event -> !(event instanceof Event.AgentStarted))
                                .toList()));
        analyses = fakes.analyses();
        final java.time.Instant first = fakes.clock.instant();
        assertThat(analyses.view(id).tasksStarted()).as("named by Started").isEqualTo(3);

        fakes.clock.now = first.plus(Duration.ofMinutes(30));
        analyses.again(id);
        analyses.poll(id);

        assertThat(fakes.agents.usageSince).isEqualTo(first);
        assertThat(fakes.agents.usageOf).hasSize(6);
    }

    // Harm: an agent the new revision does not touch rests on its older result, and the analysis
    // waits for it without a word until its end time.
    @Test
    void everyAgentThatRestsWithoutAResultToANewRevisionIsAskedTwiceMoreWithAPauseBetween() {
        final String id = revisedByAnOrder();
        final List<Task> tasks = tasksOf(id);
        fakes.agents.resting.addAll(List.of(tasks.get(0), tasks.get(1)));

        final List<Integer> askings = new java.util.ArrayList<>();
        for (int poll = 0; poll < 12; poll++) {
            analyses.poll(id);
            askings.add(askedAgain(tasks.get(0)).size());
        }

        assertThat(askings)
                .as("asked at the third and the sixth poll at rest, then no more")
                .containsExactly(0, 0, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2);
        assertThat(askedAgain(tasks.get(0)))
                .as("for a result to the new revision")
                .allSatisfy(words -> assertThat(words).contains("`revision` 2"));
        assertThat(askedAgain(tasks.get(1))).as("the lane whose order formed it too").hasSize(2);
        assertThat(askedAgain(tasks.get(2))).as("not one that works").isEmpty();
    }

    // Harm: the analysis waits for an agent that gives nothing, and the person is not told whom it
    // waits for nor what helps.
    @Test
    void anAgentThatRestsAfterTheLastAskingIsNamedToThePersonUntilItsResultComes() {
        final String id = revisedByAnOrder();
        final Task resting = tasksOf(id).getFirst();
        fakes.agents.resting.add(resting);
        for (int poll = 0; poll < 8; poll++) {
            analyses.poll(id);
        }
        assertThat(analyses.view(id).waiting())
                .as("as long as the last asking may be answered")
                .noneSatisfy(line -> assertThat(line).contains("Analyze again"));
        fakes.changed.clear();

        analyses.poll(id);

        assertThat(fakes.changed).as("the page is told").containsExactly(id);
        assertThat(analyses.view(id).waiting())
                .as("whose result is missing, and what helps")
                .anySatisfy(
                        line ->
                                assertThat(line)
                                        .startsWith("Frontend, which rests without a result")
                                        .contains("revision 2", "Analyze again"));

        analyses.resultGiven(id, "Frontend", Fakes.result(2, "RUNNING"));

        assertThat(analyses.view(id).waiting())
                .as("its result came")
                .noneSatisfy(line -> assertThat(line).contains("Analyze again"));
    }

    // Harm: an agent that waits for the person's answer, or one a bound stopped, is pressed for a
    // result it cannot give.
    @Test
    void anAgentThatAsksThePersonOrThatABoundStoppedIsNotAskedAgain() {
        final String id = revisedByAnOrder();
        final List<Task> tasks = tasksOf(id);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "ASKING", Fakes.question("q1")));
        fakes.agents.resting.addAll(tasks);
        analyses.poll(id);
        analyses.poll(id);
        analyses.poll(id);
        assertThat(askedAgain(tasks.get(0))).as("the one that asks the person").isEmpty();
        assertThat(askedAgain(tasks.get(1))).as("another at rest").hasSize(1);

        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        for (int poll = 0; poll < 6; poll++) {
            analyses.poll(id);
        }

        assertThat(askedAgain(tasks.get(1))).as("none after the bound").hasSize(1);
    }

    // Harm: an agent that says it asks but names no question is waited for without an end, since
    // there is nothing the person could answer.
    @Test
    void anAgentThatAsksWithoutAQuestionIsAskedAgainAndNamedInTheEnd() {
        final String id = revisedByAnOrder();
        final Task resting = tasksOf(id).getFirst();
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "ASKING"));
        fakes.agents.resting.add(resting);

        for (int poll = 0; poll < 9; poll++) {
            analyses.poll(id);
        }

        assertThat(askedAgain(resting)).as("asked twice").hasSize(2);
        assertThat(analyses.view(id).waiting())
                .as("then named to the person")
                .anySatisfy(line -> assertThat(line).startsWith("Frontend, which rests without a"));
    }

    /** An analysis whose agents gave a result each, and the last one's order formed revision 2. */
    private String revisedByAnOrder() {
        final Fakes.Order order = new Fakes.Order();
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        for (final String agent : List.of("Frontend", "Architect")) {
            analyses.resultGiven(id, agent, Fakes.result(1, "DONE", Fakes.analysesOf(agent)));
        }
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "DONE", Fakes.analysesOf("porelo"), "\"order\":[\"a\"]"));
        assertThat(analyses.view(id).revision()).as("a new revision").isEqualTo(2);
        return id;
    }

    private List<Task> tasksOf(final String id) {
        return analyses.view(id).agents().stream()
                .map(AnalysisView.AgentView::task)
                .map(Objects::requireNonNull)
                .toList();
    }

    /** What a task was told beyond the revisions' notices. */
    private List<String> askedAgain(final Task task) {
        return fakes.agents.toldTo(task).stream()
                .filter(words -> !words.startsWith("Revision "))
                .toList();
    }

    // Harm: the person waits up to the time bound, 1 to 168 hours, for an agent that is gone.
    @Test
    void anAgentWhoseTaskEndedWithoutAFinishedResultIsNamedAndAsksThePerson() {
        final String id = fakes.started(analyses);
        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(5));
        fakes.agents.gone.add(task(id, 1));
        fakes.changed.clear();

        analyses.poll(id);

        final AnalysisView view = analyses.view(id);
        assertThat(view.standing()).isEqualTo(AnalysisStanding.STOPPED);
        assertThat(view.state()).as("no bound stopped it").isEqualTo(AnalysisView.State.RUNNING);
        final String first = view.agents().getFirst().agent().name();
        assertThat(view.agents())
                .extracting(AnalysisView.AgentView::live)
                .containsExactly(
                        AnalysisView.Live.ENDED,
                        AnalysisView.Live.RUNNING,
                        AnalysisView.Live.RUNNING);
        assertThat(view.waiting())
                .contains("The task of " + first + " ended without a finished result.")
                .doesNotContain(first + " has no result to revision 1.");
        assertThat(analyses.open())
                .extracting(Open::standing, Open::since)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                AnalysisStanding.STOPPED, fakes.clock.instant()));
        assertThat(fakes.changed).as("the pages are told").containsExactly(id);

        analyses.poll(id);
        assertThat(fakes.changed).as("once").containsExactly(id);
    }

    // Harm: finished work is called lost, or an acceptance is held for an agent that is done.
    @Test
    void aTaskThatEndedAfterItsFinishedResultRaisesNothing() {
        final String id = fakes.started(analyses);
        analyses.poll(id);
        for (final AnalysisView.AgentView agent : analyses.view(id).agents()) {
            final String name = agent.agent().name();
            final Task task = java.util.Objects.requireNonNull(agent.task());
            fakes.agents.newest.put(
                    task.name(),
                    new AgentTasks.Newest(
                            Fakes.result(1, "DONE", Fakes.analysesOf(name)), "now", null));
            fakes.agents.gone.add(task);
        }

        analyses.poll(id);

        assertThat(analyses.view(id).agents())
                .as("handed in just before the end")
                .extracting(AnalysisView.AgentView::live)
                .containsOnly(AnalysisView.Live.RESULT_GIVEN);
        assertThat(analyses.view(id).standing()).isEqualTo(AnalysisStanding.READY);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).isTrue();
    }

    // Harm: every agent is called ended while Porelo is away, or one that ended runs again.
    @Test
    void aPollThatCannotReadWhichTasksEndedChangesNothing() {
        final String id = fakes.started(analyses);
        fakes.agents.gone.add(task(id, 1));
        fakes.agents.goneFails = true;
        assertThatThrownBy(() -> analyses.poll(id)).hasMessage("list failed");
        assertThat(analyses.view(id).standing()).isEqualTo(AnalysisStanding.RUNNING);

        fakes.agents.goneFails = false;
        analyses.poll(id);
        fakes.agents.goneFails = true;
        assertThatThrownBy(() -> analyses.poll(id)).hasMessage("list failed");
        assertThat(analyses.view(id).standing()).isEqualTo(AnalysisStanding.STOPPED);

        fakes.agents.goneFails = false;
        fakes.agents.gone.clear();
        analyses.poll(id);
        assertThat(analyses.view(id).standing())
                .as("brought back after a restart of the computer")
                .isEqualTo(AnalysisStanding.RUNNING);
    }

    // Harm: the new agents stand as stopped, or a restart hides the ended one for good.
    @Test
    void analyzeAgainClearsAnEndedAgentAndARestartFindsItAgain() {
        final String id = fakes.started(analyses);
        fakes.agents.gone.add(task(id, 1));
        analyses.poll(id);
        analyses = fakes.analyses();
        analyses.poll(id);
        assertThat(analyses.view(id).standing())
                .as("found again")
                .isEqualTo(AnalysisStanding.STOPPED);

        analyses.again(id);

        assertThat(analyses.view(id).standing()).isEqualTo(AnalysisStanding.RUNNING);
        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::live)
                .containsOnly(AnalysisView.Live.RUNNING);
    }

    // Harm: an answer already kept is shown to the person as failed, since a dead task takes no
    // words.
    @Test
    void anAnswerIsNotToldToATaskThatEnded() {
        final String id = fakes.started(analyses);
        final Task architect = architectTask(id);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "ASKING", Fakes.question("q1")));
        fakes.agents.gone.add(architect);
        fakes.agents.failing.add(architect.name());
        assertThatThrownBy(() -> analyses.poll(id)).as("its result cannot be read").isNotNull();

        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "Architect/q1"), "a", null)),
                Fakes.ANY_DECISION);

        assertThat(fakes.agents.toldTo(architect)).isEmpty();
        assertThat(analyses.view(id).standing())
                .as("no answer finishes it")
                .isEqualTo(AnalysisStanding.STOPPED);

        // Harm: a task a restart brings back waits for an answer the person gave long ago.
        fakes.agents.gone.clear();
        assertThatThrownBy(() -> analyses.poll(id)).as("back, but it takes no words").isNotNull();
        fakes.agents.failing.clear();
        analyses.poll(id);
        analyses.poll(id);
        assertThat(fakes.agents.toldTo(architect))
                .as("told once it takes words, and once alone")
                .singleElement()
                .asString()
                .startsWith("The person answered your questions:");
    }

    private Task architectTask(final String id) {
        return analyses.view(id).agents().stream()
                .filter(agent -> agent.agent().name().equals("Architect"))
                .map(AnalysisView.AgentView::task)
                .map(java.util.Objects::requireNonNull)
                .findFirst()
                .orElseThrow();
    }

    private static Task task(final String id, final int number) {
        return new Task("box", "project", "analysis-" + id + "-" + number);
    }

    /** Opens the analyses as if the planner stopped after the first event of a kind. */
    private String reopenedAfter(final String id, final Class<? extends Event> kind) {
        final List<Event> all = fakes.journal.events(id);
        final Event last = all.stream().filter(kind::isInstance).findFirst().orElseThrow();
        fakes.journal.events.put(
                id, new java.util.ArrayList<>(all.subList(0, all.indexOf(last) + 1)));
        analyses = fakes.analyses();
        return last instanceof Event.Starting starting ? starting.key() : "";
    }

    // Harm: Discuss reaches nobody, or ends the point the person still has to decide.
    @Test
    void discussPutsThePointIntoItsAgentsInboxAndLeavesItOpen() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "RUNNING", Fakes.finding("f1", true)));

        analyses.answer(id, Fakes.key(analyses, id, "Architect/f1"), new Answer.Discuss());

        final AnalysisView view = analyses.view(id);
        assertThat(view.points().getFirst().standing())
                .as("the point is in discussion")
                .isEqualTo(Standing.IN_DISCUSSION);
        assertThat(fakes.agents.toldTo(view.agents().get(2).task()))
                .as("the point in its agent's inbox")
                .containsExactly(
                        "The person wants to discuss this with you in your console:\n"
                                + "Your finding f1 (CONTRACT): They disagree.");
        analyses.answer(
                id,
                Fakes.key(analyses, id, "Architect/f1"),
                new Answer.Reject("Talked it through."));
        assertThat(analyses.view(id).points().getFirst().standing())
                .as("the point is still the person's to decide")
                .isEqualTo(Standing.REJECTED);
    }

    // Harm: a result the planner cannot read is lost, so nobody sees why the agent's work is
    // missing, and the agent never learns it.
    @Test
    void aResultWithAnUnknownMemberIsRefusedKeptAndToldToItsAgent() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")));

        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", "\"mood\":\"good\""));

        final AnalysisView.AgentView porelo = analyses.view(id).agents().get(1);
        assertThat(porelo.refused())
                .as("the refused result's faults")
                .containsExactly("mood: The member mood is not part of the format.");
        assertThat(porelo.results()).as("both results counted").isEqualTo(2);
        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("the earlier result stays")
                .containsExactly("porelo/p1");
        assertThat(fakes.agents.toldTo(porelo.task()))
                .as("the agent is told why")
                .containsExactly(
                        "Your newest result was refused; the planner keeps your earlier one:\n"
                                + "- mood: The member mood is not part of the format.");
    }

    // Harm: the person accepts the analysis and only then learns that the board takes no such
    // issue.
    @Test
    void aNewIssueTheBoardWouldRefuseGoesBackToItsAgent() {
        final String id = fakes.started(analyses);
        fakes.board.refusal = "The text is unclear.";

        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", Fakes.newIssue("n1")));

        final AnalysisView.AgentView porelo = analyses.view(id).agents().get(1);
        assertThat(porelo.refused())
                .as("the refused result's faults")
                .containsExactly("proposals[0]: The text is unclear.");
        assertThat(analyses.view(id).points()).as("no point for the person").isEmpty();
        assertThat(fakes.agents.toldTo(porelo.task()))
                .as("the agent is told why")
                .singleElement()
                .asString()
                .endsWith("- proposals[0]: The text is unclear.");
    }

    // Harm: agents run on past the analysis's time and cost the person tokens nobody released.
    @Test
    void theAgentsAreStoppedWhenTheEndTimePasses() {
        final String id = fakes.started(analyses);
        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(59));
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("none stopped before the end").isEmpty();

        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("all stopped at the end").hasSize(3);
        assertThat(analyses.view(id).state())
                .as("the analysis stopped")
                .isEqualTo(AnalysisView.State.STOPPED);
        assertThat(analyses.view(id).stoppedBy())
                .as("by its end time")
                .isEqualTo(Event.Bound.END_TIME);
    }

    // Harm: one agent that cannot be read or stopped keeps the analysis running past its bound.
    @Test
    void theBoundStopsEveryOtherAgentWhereOneCannotBeReadOrStopped() {
        final String id = fakes.started(analyses);
        fakes.agents.failing.add(analyses.view(id).agents().get(0).task().name());
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));

        assertThatThrownBy(() -> analyses.poll(id))
                .as("the failed task is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(fakes.agents.stopped).as("the two others are stopped").hasSize(2);
        assertThat(analyses.view(id).stoppedBy())
                .as("the bound is journaled")
                .isEqualTo(Event.Bound.END_TIME);
    }

    // Harm: an agent whose stop failed at the bound spends on past it, and nobody stops it.
    @Test
    void aStopThatFailsAtABoundIsTriedAgainByTheNextPollAlsoAfterARestart() {
        final String id = fakes.started(analyses);
        final Task left = Objects.requireNonNull(analyses.view(id).agents().get(0).task());
        fakes.agents.failing.add(left.name());
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        assertThatThrownBy(() -> analyses.poll(id)).isInstanceOf(IllegalStateException.class);
        assertThat(analyses.view(id).agents().get(0).live())
                .as("the agent still running is not called ended")
                .isNotEqualTo(AnalysisView.Live.ENDED);
        assertThat(analyses.view(id).agents().get(1).live())
                .as("a stopped one is")
                .isEqualTo(AnalysisView.Live.ENDED);
        fakes.agents.failing.clear();

        final Analyses restarted = fakes.analyses();
        restarted.poll(id);

        assertThat(fakes.agents.stopped).as("stopped by the next poll").hasSize(3).contains(left);
        assertThat(restarted.view(id).agents().get(0).live())
                .as("ended once stopped")
                .isEqualTo(AnalysisView.Live.ENDED);
        restarted.poll(id);
        assertThat(fakes.agents.stopped).as("no further stop").hasSize(3);
    }

    // Harm: the agents Analyze again replaced go on spending beside the new ones, known to nobody.
    @Test
    void anAgentAnalyzeAgainCouldNotStopIsStoppedByTheNextPollAlsoAfterARestart() {
        final String id = fakes.started(analyses);
        final Task old = Objects.requireNonNull(analyses.view(id).agents().get(0).task());
        fakes.agents.failing.add(old.name());

        assertThat(analyses.again(id)).as("the new agents are answered").hasSize(3);
        assertThatThrownBy(() -> analyses.poll(id)).isInstanceOf(IllegalStateException.class);
        assertThat(fakes.agents.stopped).as("the two others are stopped").hasSize(2);
        fakes.agents.failing.clear();

        fakes.analyses().poll(id);

        assertThat(fakes.agents.stopped)
                .as("the old one is stopped, none of the new ones")
                .hasSize(3)
                .contains(old);
    }

    // Harm: the person waits for the answer up to a minute for each old agent, and the window
    // shows a timeout though the new agents run.
    @Test
    void analyzeAgainAnswersWhileTheStopsOfTheOldAgentsHangAndAPollStopsThem() throws Exception {
        final String id = fakes.started(analyses);
        final List<Task> old =
                analyses.view(id).agents().stream()
                        .map(AnalysisView.AgentView::task)
                        .map(Objects::requireNonNull)
                        .toList();
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Map<String, Task>> again =
                CompletableFuture.supplyAsync(() -> analyses.again(id));
        try {
            assertThat(again).as("answered").succeedsWithin(Duration.ofSeconds(5));
        } finally {
            stops.countDown();
        }

        analyses.poll(id);

        assertThat(fakes.agents.stopped)
                .as("each replaced agent once, none of the new ones")
                .containsExactlyInAnyOrderElementsOf(old);
    }

    // Harm: an old agent that runs on until the poll stops it hands in a result that counts as the
    // new agent's.
    @Test
    void aResultAReplacedAgentHandsInBeforeItIsStoppedIsNotTaken() {
        final String id = fakes.started(analyses);
        final Task old = Objects.requireNonNull(analyses.view(id).agents().get(1).task());
        analyses.again(id);
        fakes.agents.failing.add(task(id, 1).name());
        fakes.agents.newest.put(
                old.name(),
                new AgentTasks.Newest(
                        Fakes.result(1, "DONE", Fakes.analysesOf("porelo")),
                        Fakes.START.toString(),
                        null));

        // One whose stops fail and one that stops them.
        assertThatThrownBy(() -> analyses.poll(id)).isInstanceOf(IllegalStateException.class);
        fakes.agents.failing.clear();
        analyses.poll(id);

        assertThat(analyses.view(id).points()).as("nothing of the old agent").isEmpty();
        assertThat(analyses.view(id).agents())
                .as("no result counted for any new agent")
                .extracting(AnalysisView.AgentView::results)
                .containsOnly(0);
    }

    // Harm: a stop of the planner between the new start and the old agents' stops loses those.
    @Test
    void theAgentsReplacedBeforeAPlannersStopAreStoppedAfterTheRestart() {
        final String id = fakes.started(analyses);
        final List<Task> old =
                analyses.view(id).agents().stream()
                        .map(AnalysisView.AgentView::task)
                        .map(Objects::requireNonNull)
                        .toList();
        old.forEach(task -> fakes.agents.failing.add(task.name()));
        analyses.again(id);
        fakes.agents.failing.clear();

        fakes.analyses().poll(id);

        assertThat(fakes.agents.stopped)
                .as("each replaced agent once")
                .containsExactlyInAnyOrderElementsOf(old);
    }

    // Harm: the agents an extension started are stopped for the one the bound could not stop.
    @Test
    void anExtensionKeepsItsNewAgentsWhileTheOldOneIsStillToBeStopped() {
        final String id = fakes.started(analyses);
        final Task left = Objects.requireNonNull(analyses.view(id).agents().get(0).task());
        fakes.agents.failing.add(left.name());
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));
        assertThatThrownBy(() -> analyses.poll(id)).isInstanceOf(IllegalStateException.class);
        analyses.extend(id, 2, 50_000_000L);
        fakes.agents.failing.clear();

        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("the old three alone").hasSize(3).contains(left);
        assertThat(analyses.view(id).state())
                .as("the extended analysis runs on")
                .isEqualTo(AnalysisView.State.RUNNING);
    }

    // Harm: Porelo is asked twice to stop one task while the first stop is still under way.
    @Test
    void aStopUnderWayIsNotSentASecondTime() throws Exception {
        final String id = fakes.started(analyses);
        analyses.again(id);
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            final var first = threads.submit(() -> analyses.poll(id));
            assertThat(fakes.agents.stopping.await(30, TimeUnit.SECONDS))
                    .as("the first stop is under way")
                    .isTrue();

            final var poll = threads.submit(() -> analyses.poll(id));
            poll.get(30, TimeUnit.SECONDS);
            stops.countDown();
            first.get(30, TimeUnit.SECONDS);
        }
        analyses.poll(id);

        assertThat(fakes.agents.stopped)
                .as("each old agent once")
                .hasSize(3)
                .doesNotHaveDuplicates();
    }

    // Harm: agents spend past the usage bound.
    @Test
    void theAgentsAreStoppedWhenTheUsageReachesItsBound() {
        final String id = fakes.started(analyses);
        fakes.agents.usage = 10L;
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("none stopped below the bound").isEmpty();

        fakes.agents.usage = 120_000_000L;
        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("all stopped at the bound").hasSize(3);
        assertThat(analyses.view(id).stoppedBy()).as("by its usage").isEqualTo(Event.Bound.USAGE);
        assertThat(analyses.view(id).usage())
                .as("the usage that reached it")
                .isEqualTo(120_000_000L);
    }

    // Harm: the bound is not the one the person was told, or stops the agents a token early.
    @Test
    void theUsageBoundIsFortyMillionTokensPerIssueOfTheScope() {
        final String id = fakes.started(analyses);
        assertThat(analyses.view(id).bound())
                .as("three issues of forty million")
                .isEqualTo(120_000_000L);

        fakes.agents.usage = 119_999_999L;
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("none a token below").isEmpty();

        fakes.agents.usage = 120_000_000L;
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("all at the bound").hasSize(3);
    }

    // Harm: one answer Porelo owes, as while it restarts, ends the work of every agent.
    @Test
    void oneUnreadablePollLeavesTheAnalysisRunning() {
        final String id = fakes.started(analyses);
        fakes.agents.usage = null;

        analyses.poll(id);

        assertRunsOn(id);
    }

    // Harm: misses hours apart add up and stop agents whose usage is read well below the bound.
    @Test
    void aReadUsageBetweenUnreadablePollsStartsTheCountAnew() {
        final String id = fakes.started(analyses);
        pollUnreadable(id, 2);
        fakes.agents.usage = 10L;
        analyses.poll(id);

        pollUnreadable(id, 2);

        assertRunsOn(id);
        assertThat(analyses.view(id).usage()).as("the usage last read stays").isEqualTo(10L);
    }

    // Harm: agents run on while their usage cannot be read, past a bound nobody can check.
    @Test
    void threeUnreadablePollsInARowStopThem() {
        final String id = fakes.started(analyses);
        pollUnreadable(id, 2);
        assertRunsOn(id);

        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("each stopped once").hasSize(3).doesNotHaveDuplicates();
        assertThat(analyses.view(id).state())
                .as("the analysis stopped")
                .isEqualTo(AnalysisView.State.STOPPED);
        assertThat(analyses.view(id).stoppedBy())
                .as("as at the usage bound")
                .isEqualTo(Event.Bound.USAGE);
        assertThat(analyses.view(id).usage()).as("below the bound, as last read").isZero();
    }

    // Harm: an analysis whose model refused every request can never be started again, or its new
    // agents are stopped before their first answer, as the old tasks' usage stays unread for good.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAnalysisWhoseUsageStaysUnreadStartsAgainAndRunsOn(final boolean extended) {
        final String id = fakes.started(analyses);
        fakes.agents.usage = 10L;
        analyses.poll(id);
        analyses.view(id).agents().forEach(agent -> fakes.agents.unread.add(agent.task()));
        for (int poll = 0; poll < 3; poll++) {
            analyses.poll(id);
        }
        assertThat(analyses.view(id).stoppedBy()).isEqualTo(Event.Bound.USAGE);

        final Map<String, Task> again =
                extended ? analyses.extend(id, 1, 1_000) : analyses.again(id);
        fakes.agents.usage = 7L;
        for (int poll = 0; poll < 3; poll++) {
            analyses.poll(id);
        }

        assertThat(again).as("every agent anew").hasSize(3);
        assertThat(analyses.view(id).stoppedBy()).as("no bound reached").isNull();
        assertThat(analyses.view(id).usage()).as("what the new agents used").isEqualTo(7L);

        fakes.agents.unread.clear();
        analyses.poll(id);
        assertThat(fakes.agents.usageOf)
                .as("the refused requests never count as average ones of the new agents")
                .containsExactlyInAnyOrderElementsOf(again.values());

        fakes.agents.unread.addAll(again.values());
        for (int poll = 0; poll < 3; poll++) {
            analyses.poll(id);
        }
        assertThat(analyses.view(id).stoppedBy())
                .as("new agents whose usage cannot be read are stopped too")
                .isEqualTo(Event.Bound.USAGE);
    }

    // Harm: an old agent that cannot be stopped and whose usage nobody can read spends on beside
    // the new ones without any bound.
    @Test
    void anOldAgentNotStoppedWhoseUsageStaysUnreadStopsTheNewOnesToo() {
        final String id = fakes.started(analyses);
        final Task old =
                java.util.Objects.requireNonNull(analyses.view(id).agents().getFirst().task());
        fakes.agents.usage = 10L;
        fakes.agents.unread.add(old);
        fakes.agents.failing.add(old.name());
        analyses.again(id);

        for (int poll = 0; poll < 3; poll++) {
            assertThat(analyses.view(id).stoppedBy()).as("before poll " + poll).isNull();
            assertThatThrownBy(() -> analyses.poll(id)).hasMessageContaining(old.name());
        }

        assertThat(analyses.view(id).stoppedBy()).isEqualTo(Event.Bound.USAGE);
    }

    // Harm: a usage read that throws, unlike one that answers nothing, lets the agents run on
    // without any bound.
    @Test
    void aThrownUsageReadCountsAsUnreadable() {
        final String id = fakes.started(analyses);
        fakes.agents.usageFails = true;
        for (int poll = 1; poll <= 2; poll++) {
            assertThatThrownBy(() -> analyses.poll(id))
                    .as("the failed read is thrown")
                    .hasMessage("usage failed");
        }
        assertRunsOn(id);

        assertThatThrownBy(() -> analyses.poll(id))
                .as("the failed read is thrown")
                .hasMessage("usage failed");

        assertThat(fakes.agents.stopped).as("all stopped").hasSize(3);
        assertThat(analyses.view(id).stoppedBy())
                .as("as at the usage bound")
                .isEqualTo(Event.Bound.USAGE);
    }

    // Harm: agents whose usage cannot be read run on past the analysis's end.
    @Test
    void anUnreadablePollStillChecksTheEndTime() {
        final String id = fakes.started(analyses);
        fakes.agents.usage = null;
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));

        analyses.poll(id);

        assertThat(fakes.agents.stopped).as("all stopped at the end").hasSize(3);
        assertThat(analyses.view(id).stoppedBy())
                .as("by its end time")
                .isEqualTo(Event.Bound.END_TIME);
    }

    // Harm: agents whose usage read throws run on past the analysis's end.
    @Test
    void aThrownUsageReadStillChecksTheEndTime() {
        final String id = fakes.started(analyses);
        fakes.agents.usageFails = true;
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(1));

        assertThatThrownBy(() -> analyses.poll(id))
                .as("the failed read is thrown")
                .hasMessage("usage failed");

        assertThat(fakes.agents.stopped).as("all stopped at the end").hasSize(3);
        assertThat(analyses.view(id).stoppedBy())
                .as("by its end time")
                .isEqualTo(Event.Bound.END_TIME);
    }

    // Harm: agents started anew are stopped for polls that missed the usage of the ones before.
    @Test
    void newlyStartedAgentsStartTheCountAnew() {
        final String id = fakes.started(analyses);
        pollUnreadable(id, 2);
        fakes.agents.usage = 0L;
        final List<Task> old =
                List.copyOf(analyses.view(id).agents().stream().map(a -> a.task()).toList());
        analyses.again(id);
        pollUnreadable(id, 2);
        assertThat(fakes.agents.stopped)
                .as("the replaced agents alone are stopped")
                .containsExactlyInAnyOrderElementsOf(old);
        fakes.agents.stopped.clear();
        assertRunsOn(id);

        analyses.poll(id);
        assertThat(analyses.view(id).stoppedBy()).as("stopped").isEqualTo(Event.Bound.USAGE);
        fakes.agents.usage = 0L;
        analyses.extend(id, 1, 1_000);
        fakes.agents.stopped.clear();
        pollUnreadable(id, 2);

        assertRunsOn(id);
    }

    // Harm: a planner started again stops the agents for polls missed before it went down.
    @Test
    void aRestartStartsTheCountAnew() {
        final String id = fakes.started(analyses);
        pollUnreadable(id, 2);

        final Analyses restarted = fakes.analyses();
        restarted.poll(id);
        restarted.poll(id);

        assertThat(fakes.agents.stopped).as("no agent asked to stop").isEmpty();
        assertThat(restarted.view(id).state())
                .as("still running")
                .isEqualTo(AnalysisView.State.RUNNING);
    }

    // Harm: one agent that cannot be stopped keeps the others running, or the bound unrecorded.
    @Test
    void theThirdUnreadablePollStopsEveryOtherAgentWhereOneCannotBeStopped() {
        final String id = fakes.started(analyses);
        pollUnreadable(id, 2);
        fakes.agents.failing.add(analyses.view(id).agents().get(0).task().name());

        assertThatThrownBy(() -> analyses.poll(id))
                .as("the failed task is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(fakes.agents.stopped).as("the two others are stopped").hasSize(2);
        assertThat(analyses.view(id).stoppedBy())
                .as("the bound is journaled")
                .isEqualTo(Event.Bound.USAGE);
    }

    /** Polls the analysis while its agents' usage cannot be read. */
    private void pollUnreadable(final String id, final int polls) {
        fakes.agents.usage = null;
        for (int poll = 0; poll < polls; poll++) {
            analyses.poll(id);
        }
    }

    private void assertRunsOn(final String id) {
        assertThat(fakes.agents.stopped).as("no agent asked to stop").isEmpty();
        assertThat(analyses.view(id).stoppedBy()).as("no bound reached").isNull();
        assertThat(analyses.view(id).state())
                .as("still running")
                .isEqualTo(AnalysisView.State.RUNNING);
    }

    // Harm: an analysis without rules runs without an end.
    @Test
    void theEndTimeIsOneHourWithoutWorkRules() {
        final String id = fakes.started(analyses);

        assertThat(analyses.view(id).end())
                .as("one hour from the start")
                .isEqualTo(Fakes.START.plus(Duration.ofHours(1)));
    }

    // Harm: a bound throws away what the agents and the person did.
    @Test
    void aStoppedAnalysisKeepsItsResultsAndAnswers() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "ASKING", Fakes.finding("f1", false), Fakes.question("q1")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/f1"), new Answer.Accept());
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);

        fakes.clock.now = Fakes.START.plus(Duration.ofHours(2));
        analyses.poll(id);

        final AnalysisView view = analyses.view(id);
        assertThat(view.state()).as("stopped").isEqualTo(AnalysisView.State.STOPPED);
        assertThat(view.points().getFirst().standing())
                .as("the accepted point stays")
                .isEqualTo(Standing.ACCEPTED);
        assertThat(view.questions().getFirst().standing())
                .as("the answer stays")
                .isEqualTo(Standing.ANSWERED);
        assertThat(view.agents())
                .as("every agent ended")
                .allSatisfy(
                        agent ->
                                assertThat(agent.live())
                                        .as("ended")
                                        .isEqualTo(AnalysisView.Live.ENDED));
    }

    // Harm: a stopped analysis starts agents again on its own, spending what nobody released.
    @Test
    void anAnalysisWhoseBoundIsReachedStartsNoAgentAgainUntilItIsExtendedOrAnalyzedAgain() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "RUNNING", Fakes.newIssue("n1"), Fakes.finding("f1", false)));
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(2));
        analyses.poll(id);
        final int starts = fakes.agents.starts.size();
        final int told = fakes.agents.told.size();

        analyses.poll(id);
        analyses.answer(id, Fakes.key(analyses, id, "porelo/n1"), new Answer.Accept());
        assertThatThrownBy(
                        () ->
                                analyses.answer(
                                        id,
                                        Fakes.key(analyses, id, "porelo/f1"),
                                        new Answer.Discuss()))
                .as("no discussion with a stopped agent")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .as("refused as stopped")
                                        .isEqualTo(AnalysisRefusal.Code.STOPPED));

        assertThat(fakes.agents.starts).as("no agent started").hasSize(starts);
        assertThat(fakes.agents.told).as("no agent told").hasSize(told);
        analyses.extend(id, 2, 1_000);
        assertThat(fakes.agents.starts).as("extending starts them").hasSize(starts + 3);
    }

    // Harm: Extend starts agents without the answers, or keeps the old bounds.
    @Test
    void extendingSetsNewBoundsAndStartsTheAgentsAgainWithTheAnswers() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), null, "Do B.")),
                Fakes.ANY_DECISION);
        fakes.agents.usage = 120_000_000L;
        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(30));
        analyses.poll(id);
        assertThatThrownBy(() -> analyses.extend(id, 169, 1))
                .as("more than 168 hours")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .as("refused as bounds")
                                        .isEqualTo(AnalysisRefusal.Code.BOUNDS));

        analyses.extend(id, 3, 10_000_000L);

        final AnalysisView view = analyses.view(id);
        assertThat(view.state()).as("running again").isEqualTo(AnalysisView.State.RUNNING);
        assertThat(view.end())
                .as("three hours from now")
                .isEqualTo(fakes.clock.now.plus(Duration.ofHours(3)));
        assertThat(view.bound()).as("the new bound for three issues").isEqualTo(30_000_000L);
        assertThat(fakes.agents.starts).as("three new agents").hasSize(6);
        assertThat(fakes.agents.starts.getLast().given().get("answers.md"))
                .as("with the person's answers")
                .contains("porelo/q1: Do B.");
        fakes.agents.usage = 120_000_000L + 29_999_999L;
        analyses.poll(id);
        assertThat(analyses.view(id).state())
                .as("running a token below the new bound, counted from the extension")
                .isEqualTo(AnalysisView.State.RUNNING);
        fakes.agents.usage = 120_000_000L + 30_000_000L;
        analyses.poll(id);
        assertThat(analyses.view(id).stoppedBy())
                .as("stopped at the new bound")
                .isEqualTo(Event.Bound.USAGE);
    }

    // Harm: an extension too large to count starts the agents and leaves them running unbounded.
    @Test
    void anExtensionWhoseBoundCannotBeCountedStartsNothing() {
        final String id = fakes.started(analyses);
        fakes.clock.now = Fakes.START.plus(Duration.ofHours(2));
        analyses.poll(id);
        final int starts = fakes.agents.starts.size();

        assertThatThrownBy(() -> analyses.extend(id, 1, Long.MAX_VALUE))
                .as("a bound beyond counting")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .as("refused as bounds")
                                        .isEqualTo(AnalysisRefusal.Code.BOUNDS));
        assertThat(fakes.agents.starts).as("no agent started").hasSize(starts);
    }

    // Harm: Analyze again keeps bounds the work rules no longer give.
    @Test
    void analyzeAgainTakesTheWorkRulesBoundsAnew() {
        final String id = fakes.started(analyses);
        fakes.rules =
                new Rules(
                        fakes.rules.owners(),
                        fakes.rules.lane(),
                        fakes.rules.reviewers(),
                        4,
                        1_000L);
        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(10));

        analyses.again(id);

        assertThat(analyses.view(id).end())
                .as("the rules' four hours")
                .isEqualTo(fakes.clock.now.plus(Duration.ofHours(4)));
        assertThat(analyses.view(id).bound()).as("the rules' tokens per issue").isEqualTo(3_000L);
    }

    // Harm: a restart forgets a stop and starts spending again, or forgets the bounds.
    @Test
    void aRestartReadsTheBoundsAndAStopFromTheJournal() {
        final String id = fakes.started(analyses);
        fakes.agents.usage = 120_000_000L;
        analyses.poll(id);

        final Analyses restarted = fakes.analyses();
        restarted.poll(id);

        final AnalysisView view = restarted.view(id);
        assertThat(view.stoppedBy()).as("the stop").isEqualTo(Event.Bound.USAGE);
        assertThat(view.bound()).as("the bound").isEqualTo(120_000_000L);
        assertThat(view.end()).as("the end").isEqualTo(Fakes.START.plus(Duration.ofHours(1)));
        assertThat(fakes.agents.stopped).as("stopped once, not again").hasSize(3);
    }

    // Harm: an analysis starts over stories the person did not see as they are now.
    @Test
    void anAnalysisIsMadeOnlyOverTheVersionsSeenAndStartsNothing() {
        assertThatThrownBy(
                        () ->
                                analyses.make(
                                        new Scope(List.of("o/p#1")),
                                        new Seen(Map.of("o/porelo#11", "v0")),
                                        true))
                .as("a version the board no longer has")
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal -> {
                            assertThat(refusal.code())
                                    .as("refused as changed")
                                    .isEqualTo(AnalysisRefusal.Code.CHANGED);
                            assertThat(refusal.reasons())
                                    .as("naming the changed issue")
                                    .containsExactly("o/porelo#11");
                        });

        final Made made =
                analyses.make(
                        new Scope(List.of("o/p#1")), new Seen(Map.of("o/porelo#11", "v1")), true);

        assertThat(fakes.agents.starts).as("making starts nothing").isEmpty();
        assertThat(made.agents())
                .extracting(Agent::name, Agent::repositories, Agent::wholeProject)
                .as("a lane per owner and the whole-set reviewer")
                .containsExactly(
                        tuple("Frontend", List.of("porelo-frontend"), false),
                        tuple("porelo", List.of("porelo"), false),
                        tuple("Architect", List.of("porelo", "porelo-frontend"), true));
        assertThat(analyses.view(made.id()).state())
                .as("made, not started")
                .isEqualTo(AnalysisView.State.MADE);
    }

    /** The fakes' rules with the project's own repository, owners and reviewers given. */
    private void ownRules(
            final String own,
            final Map<String, String> owners,
            final List<Rules.Reviewer> reviewers) {
        fakes.own = own;
        fakes.rules =
                new Rules(
                        owners,
                        fakes.rules.lane(),
                        reviewers,
                        fakes.rules.hours(),
                        fakes.rules.tokensPerIssue());
    }

    private List<org.assertj.core.groups.Tuple> agentsMade() {
        return analyses
                .make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true)
                .agents()
                .stream()
                .map(agent -> tuple(agent.name(), agent.repositories(), agent.wholeProject()))
                .toList();
    }

    // Harm: an issue of the project's own repository, where no task works, gets a lane of its own
    // whose start Porelo always refuses, so the analysis never starts.
    @Test
    void anIssueOfTheProjectsOwnRepositoryIsTheReviewersReadingAlone() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());

        assertThat(agentsMade())
                .as("no lane for the own repository; the reviewer reads it")
                .containsExactly(
                        tuple("Frontend", List.of("porelo-frontend"), false),
                        tuple("Architect", List.of("porelo", "porelo-frontend"), true));
    }

    // Harm: without a reviewer an issue of the own repository is analyzed by nobody, or by a lane
    // Porelo refuses to start in that repository.
    @Test
    void withoutAReviewerAnIssueOfTheOwnRepositoryGoesToALaneReadingEveryRepository() {
        ownRules("porelo", fakes.rules.owners(), List.of());

        assertThat(agentsMade())
                .as("the own repository's lane reads every repository")
                .containsExactly(
                        tuple("Frontend", List.of("porelo-frontend"), false),
                        tuple("porelo", List.of("porelo"), true));
    }

    // Harm: work rules that put the own repository under a lane break, as that lane is started in
    // the one repository Porelo refuses.
    @Test
    void aLaneTheOwnersGiveTheOwnRepositoryReadsEveryRepository() {
        ownRules(
                "porelo",
                Map.of("porelo", "Core", "porelo-frontend", "Frontend"),
                fakes.rules.reviewers());

        assertThat(agentsMade())
                .as("the owners' lane kept, reading every repository")
                .containsExactly(
                        tuple("Core", List.of("porelo"), true),
                        tuple("Frontend", List.of("porelo-frontend"), false),
                        tuple("Architect", List.of("porelo", "porelo-frontend"), true));
    }

    // Harm: a journal that cannot be written leaves a half-made analysis the window can start.
    @Test
    void anAnalysisTheJournalCannotHoldIsNotMade() {
        fakes.journal.failing = true;

        assertThatThrownBy(
                        () -> analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true))
                .as("the journal's failure is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(analyses.ids()).as("no analysis is listed").isEmpty();
    }

    // Harm: rules out of range give an analysis no end or no bound.
    @Test
    void theBuiltInBoundsHoldWhereTheWorkRulesNameNoneInRange() {
        fakes.rules =
                new Rules(
                        fakes.rules.owners(), fakes.rules.lane(), fakes.rules.reviewers(), 169, 0L);
        final String id = fakes.started(analyses);

        assertThat(analyses.view(id).end())
                .as("one hour, the built-in end")
                .isEqualTo(Fakes.START.plus(Duration.ofHours(1)));
        assertThat(analyses.view(id).bound())
                .as("forty million per issue, the built-in bound")
                .isEqualTo(120_000_000L);
    }

    // Harm: the window cannot open the console of the agent behind a row.
    @Test
    void everyAgentRowPointAndQuestionCarriesItsAgentAndTask() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "ASKING", Fakes.finding("f1", false), Fakes.question("q1")));
        analyses.resultGiven(
                id,
                "Frontend",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"agentQuestions\":[{\"id\":\"a1\",\"to\":\"porelo\",\"text\":\"Which API?\"}]"));

        final AnalysisView view = analyses.view(id);
        final Task porelo = view.agents().get(1).task();
        final Task frontend = view.agents().get(0).task();
        assertThat(view.agents())
                .as("every agent row")
                .allSatisfy(agent -> assertThat(agent.task()).as("has its task").isNotNull());
        assertThat(view.points().getFirst().task())
                .as("the point's agent's task")
                .isEqualTo(porelo);
        assertThat(view.questions().getFirst().task())
                .as("the question's agent's task")
                .isEqualTo(porelo);
        assertThat(view.between())
                .as("both agents' tasks of a question between them")
                .containsExactly(
                        new AnalysisView.BetweenView(
                                "Frontend/a1",
                                "Frontend",
                                frontend,
                                "porelo",
                                porelo,
                                "Which API?"));
    }

    // Harm: the accepted analysis never reaches the issues, or its agents run on after it.
    @Test
    void acceptingWritesEachAcceptedIssueAnalysisAndStopsTheAgents() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"Do it.\",\"size\":\"M\",\"estimate\":90},"
                                + "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"P.\",\"size\":\"S\",\"estimate\":10}]"));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Accept());
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p2"), new Answer.Reject("Later."));
        assertThat(fakes.writes.done).as("nothing written before the acceptance").isEmpty();

        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.done)
                .as("the accepted and the undecided analysis, the rejected one not")
                .containsExactly("analysis o/porelo#11 M 90", "analysis o/porelo-frontend#12 M 90");
        assertThat(fakes.agents.stopped).as("every agent stopped").hasSize(3);
        assertThat(analyses.accepted(id)).as("accepted").isTrue();
        assertThatThrownBy(
                        () ->
                                analyses.answer(
                                        id,
                                        Fakes.key(analyses, id, "porelo/p2"),
                                        new Answer.Accept()))
                .as("no answer after the acceptance")
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .as("refused as accepted")
                                        .isEqualTo(AnalysisRefusal.Code.ACCEPTED));
    }

    // Harm: the accepted Acceptance never reaches the issue's Acceptance section, or an analysis
    // that gave none empties the section the issue already has.
    @Test
    void acceptingWritesAnIssuesAcceptanceAndLeavesAMissingOneUnwritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"Do it.\",\"size\":\"M\",\"estimate\":90,\"acceptance\":\"The test passes.\"},"
                                + "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"P.\",\"size\":\"S\",\"estimate\":10}]"));
        analyses.acceptAll(id);

        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.acceptances)
                .as("the given Acceptance written, the missing one read as missing")
                .containsOnly(
                        java.util.Map.entry("o/porelo-frontend#12", "missing"),
                        java.util.Map.entry("o/porelo#11", "The test passes."),
                        java.util.Map.entry("o/porelo#13", "missing"));
    }

    // Harm: an issue whose text cannot take its analysis refuses the acceptance after the other
    // issues were written, so half of what the person accepted stands and the analysis is open.
    @Test
    void anIssueThatCannotTakeItsAnalysisRefusesTheAcceptanceWithNothingWritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"A.\",\"size\":\"M\",\"estimate\":90},"
                                + "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"B.\",\"size\":\"S\",\"estimate\":10}]"));
        analyses.acceptAll(id);
        fakes.writes.checked.clear();
        fakes.writes.unfit = "o/porelo#13";

        final AnalysisRefusal refused =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        AnalysisRefusal.class, () -> Fakes.acceptWhole(analyses, id));

        assertThat(refused.code()).as("refused").isEqualTo(AnalysisRefusal.Code.NOT_ACCEPTABLE);
        assertThat(refused.reasons()).as("naming the issue").containsExactly("o/porelo#13");
        assertThat(fakes.writes.checked)
                .as("every issue checked at once, before any write")
                .singleElement()
                .satisfies(
                        each ->
                                assertThat(each.issues().keySet())
                                        .containsExactlyInAnyOrder(
                                                "o/porelo#11",
                                                "o/porelo-frontend#12",
                                                "o/porelo#13"));
        assertThat(fakes.writes.done).as("nothing written").isEmpty();
        assertThat(analyses.accepted(id)).as("the analysis is not accepted").isFalse();
    }

    // Harm: an issue analysis the board refuses can never be taken out, so nothing the person
    // accepted is ever written; or an applied change is shown as rejected while it stands.
    @Test
    void anAcceptedIssueAnalysisMayBeRejectedAndIsNotWrittenAndNoOtherAcceptedPointMay() {
        final String id = fakes.started(analyses);
        final String issues =
                "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"A.\",\"size\":\"M\",\"estimate\":90},"
                        + "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"B.\",\"size\":\"S\",\"estimate\":10}]";
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "DONE", issues, Fakes.newIssue("n1"), Fakes.finding("f1", false)));
        analyses.acceptAll(id);

        analyses.answer(
                id,
                Fakes.key(analyses, id, "porelo/p1"),
                new Answer.Reject("Its plan is refused."));

        for (final String other : List.of("porelo/n1", "porelo/f1")) {
            assertThatThrownBy(
                            () ->
                                    analyses.answer(
                                            id,
                                            Fakes.key(analyses, id, other),
                                            new Answer.Reject("No.")))
                    .as("an accepted point that is no issue analysis stays accepted")
                    .satisfies(
                            thrown ->
                                    assertThat(code(thrown))
                                            .isEqualTo(AnalysisRefusal.Code.ANSWERED));
        }
        fakes.allGive(analyses, id, 2);
        // The agent changed the rejected analysis since, which is the person's to decide anew.
        analyses.resultGiven(
                id, "porelo", Fakes.result(2, "DONE", issues.replace("\"A.\"", "\"C.\"")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Reject("Still."));
        Fakes.acceptWhole(analyses, id);
        assertThat(fakes.writes.done)
                .as("the other analyses alone")
                .containsExactly(
                        "file o/porelo#101 Split",
                        "analysis o/porelo#13 S 10",
                        "analysis o/porelo-frontend#12 M 90");
    }

    // Harm: an analysis the agent changed after the person accepted it is written unread, or one
    // the agent left out is never written.
    @Test
    void anAcceptedIssueAnalysisIsWrittenAsThePersonAcceptedIt() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"A.\",\"size\":\"M\",\"estimate\":90},"
                                + "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"B.\",\"size\":\"S\",\"estimate\":10}]"));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Accept());
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p2"), new Answer.Accept());
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"C.\",\"size\":\"L\",\"estimate\":60}]"));
        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()), AnalysisView.PointView::standing)
                .as("the changed analysis is open again, the one left out stands as accepted")
                .containsExactly(
                        tuple("porelo/p2", Standing.OPEN), tuple("porelo/p1", Standing.ACCEPTED));
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"C.\",\"size\":\"L\",\"estimate\":60}]"));

        analyses.answer(id, Fakes.key(analyses, id, "porelo/p2"), new Answer.Reject("No."));
        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.done)
                .as("the one left out as accepted, the changed one not")
                .containsExactly("analysis o/porelo#11 M 90", "analysis o/porelo-frontend#12 M 90");
    }

    // Harm: an accepted analysis its agent left out since is written unseen, and where the board
    // refuses it nobody can take it out, so nothing of the analysis is ever accepted.
    @Test
    void anAcceptedIssueAnalysisItsAgentLeftOutIsShownAndMayBeRejectedAsLongAsItWouldBeWritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String second =
                "{\"id\":\"p2\",\"issue\":\"o/porelo#13\",\"plan\":\"B.\",\"size\":\"S\",\"estimate\":10}]";
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        "\"issues\":[{\"id\":\"p1\",\"issue\":\"o/porelo#11\",\"plan\":\"A.\",\"size\":\"M\",\"estimate\":90},"
                                + second,
                        Fakes.finding("f1", true)));
        analyses.acceptAll(id);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE", "\"issues\":[" + second));

        final AnalysisView left = analyses.view(id);
        assertThat(left.points())
                .extracting(point -> Fakes.plain(point.key()), AnalysisView.PointView::standing)
                .as("the analysis left out, as accepted; the finding left out is gone")
                .containsExactly(
                        tuple("Frontend/a12", Standing.ACCEPTED),
                        tuple("porelo/p2", Standing.ACCEPTED),
                        tuple("porelo/p1", Standing.ACCEPTED));
        assertThat(left.waiting()).as("the acceptance waits for nothing").isEmpty();
        final Analyses restarted = fakes.analyses();
        assertThat(restarted.view(id)).as("a restart reads the same").isEqualTo(left);
        for (final Answer other : List.of(new Answer.Accept(), new Answer.Discuss())) {
            assertThatThrownBy(
                            () ->
                                    restarted.answer(
                                            id, Fakes.key(restarted, id, "porelo/p1"), other))
                    .as("nothing but a Reject is taken for it")
                    .satisfies(
                            thrown ->
                                    assertThat(code(thrown))
                                            .isEqualTo(AnalysisRefusal.Code.ANSWERED));
        }

        restarted.answer(
                id,
                Fakes.key(restarted, id, "porelo/p1"),
                new Answer.Reject("The board refuses it."));

        assertThat(restarted.view(id).points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("no longer written, no longer shown")
                .containsExactly("Frontend/a12", "porelo/p2");
        Fakes.acceptWhole(restarted, id);
        assertThat(fakes.writes.done)
                .as("the other analyses alone")
                .containsExactly("analysis o/porelo-frontend#12 M 90", "analysis o/porelo#13 S 10");
    }

    // Harm: a blocker the person accepted is never written, so the plan starts an issue too early.
    @Test
    void anAcceptedBlockerIsWrittenAndFormsARevision() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":[{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\",\"issue\":\"o/porelo#13\",\"blocker\":\"o/porelo#11\",\"text\":\"After.\"}]"));

        analyses.answer(id, Fakes.key(analyses, id, "porelo/b1"), new Answer.Accept());

        assertThat(fakes.writes.done)
                .as("the blocker written")
                .containsExactly("blocker+ o/porelo#13 o/porelo#11");
        assertThat(analyses.view(id).changes())
                .as("as the person's change")
                .containsExactly(new AnalysisView.Change(2, "o/porelo#13 waits on o/porelo#11"));
        assertThat(analyses.view(id).points().getFirst().revision())
                .as("the point names its revision")
                .isEqualTo(2);
    }

    // Harm: a question the person wants to talk about never reaches the agent that asked it.
    @Test
    void discussOnAQuestionPutsItIntoTheAskingAgentsInboxAndLeavesItOpen() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));

        analyses.answer(id, Fakes.key(analyses, id, "porelo/q1"), new Answer.Discuss());

        final AnalysisView view = analyses.view(id);
        assertThat(view.questions().getFirst().standing())
                .as("the question is in discussion")
                .isEqualTo(Standing.IN_DISCUSSION);
        assertThat(fakes.agents.toldTo(view.agents().get(1).task()))
                .as("in the asking agent's inbox")
                .containsExactly(
                        "The person wants to discuss this with you in your console:\nYour question q1: Which?");
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        assertThat(analyses.view(id).questions().getFirst().standing())
                .as("answered after the talk")
                .isEqualTo(Standing.ANSWERED);
        analyses.again(id);
        assertThat(fakes.agents.starts.getLast().given().get("answers.md"))
                .as("the answer handed on once, not also as discussed")
                .contains("- porelo/q1: choice a")
                .doesNotContain("porelo/q1: discussed");
    }

    // Harm: a reviewer runs under another agent program than its rules name, one that may take
    // no model or another model.
    @Test
    void eachAgentIsStartedWithTheRoleProgramAndModelItsRulesName() {
        fakes.started(analyses);

        assertThat(fakes.agents.starts)
                .extracting(
                        start -> start.agent().name(),
                        start -> start.agent().role(),
                        start -> start.agent().agent(),
                        start -> start.agent().model())
                .as("each lane's and the reviewer's own role, program and model")
                .containsExactly(
                        tuple("Frontend", "author", "claude", "opus"),
                        tuple("porelo", "author", "claude", "opus"),
                        tuple("Architect", "reviewer", "codex", "large"));
    }

    // Harm: a read of Porelo that hangs keeps every person from reading or answering an analysis.
    @Test
    void aPollWaitingOnPoreloLeavesTheAnalysisReadableAndAnswerable() throws Exception {
        final String id = fakes.started(analyses);
        fakes.agents.hold();
        final CompletableFuture<Void> poll = CompletableFuture.runAsync(() -> analyses.poll(id));
        try {
            assertThat(fakes.agents.entered.await(10, TimeUnit.SECONDS))
                    .as("the poll waits on Porelo")
                    .isTrue();

            assertThat(CompletableFuture.supplyAsync(() -> analyses.view(id)))
                    .as("the analysis is read meanwhile")
                    .succeedsWithin(Duration.ofSeconds(5));
            assertThat(
                            CompletableFuture.runAsync(
                                    () ->
                                            analyses.resultGiven(
                                                    id, "porelo", Fakes.result(1, "RUNNING"))))
                    .as("and written")
                    .succeedsWithin(Duration.ofSeconds(5));
        } finally {
            fakes.agents.free();
        }
        assertThat(poll).as("the poll ends").succeedsWithin(Duration.ofSeconds(10));
    }

    // Harm: a result read from a task that Analyze again replaced meanwhile counts as the new
    // agent's.
    @Test
    void aResultReadWhileTheAgentsWereReplacedIsNotTaken() throws Exception {
        final String id = fakes.started(analyses);
        final Task old = analyses.view(id).agents().get(1).task();
        fakes.agents.newest.put(
                old.name(),
                new AgentTasks.Newest(
                        Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")),
                        Fakes.START.toString(),
                        null));
        fakes.agents.hold();
        final CompletableFuture<Void> poll = CompletableFuture.runAsync(() -> analyses.poll(id));
        try {
            assertThat(fakes.agents.entered.await(10, TimeUnit.SECONDS))
                    .as("the poll waits on Porelo")
                    .isTrue();
            assertThat(CompletableFuture.runAsync(() -> analyses.again(id)))
                    .as("the agents are replaced meanwhile")
                    .succeedsWithin(Duration.ofSeconds(5));
        } finally {
            fakes.agents.free();
        }
        assertThat(poll).as("the poll ends").succeedsWithin(Duration.ofSeconds(10));

        final AnalysisView view = analyses.view(id);
        assertThat(view.agents().get(1).task()).as("a new task").isNotEqualTo(old);
        assertThat(view.points()).as("the old task's result is not taken").isEmpty();
        assertThat(view.agents().get(1).results()).as("no result counted").isZero();
    }

    // Harm: a usage read before the person accepted stops the accepted analysis's agents a second
    // time and marks it stopped by a bound.
    @Test
    void aBoundReadWhileThePersonAcceptedIsNotJournaled() throws Exception {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        fakes.agents.usage = 120_000_000L;
        fakes.agents.hold();
        final CompletableFuture<Void> poll = CompletableFuture.runAsync(() -> analyses.poll(id));
        try {
            assertThat(fakes.agents.entered.await(10, TimeUnit.SECONDS))
                    .as("the poll waits on Porelo")
                    .isTrue();
            assertThat(CompletableFuture.runAsync(() -> Fakes.acceptWhole(analyses, id)))
                    .as("the person accepts meanwhile")
                    .succeedsWithin(Duration.ofSeconds(5));
        } finally {
            fakes.agents.free();
        }
        assertThat(poll).as("the poll ends").succeedsWithin(Duration.ofSeconds(10));

        assertThat(fakes.agents.stopped)
                .as("each agent stopped once, by the acceptance")
                .hasSize(3);
        assertThat(analyses.view(id).state()).as("accepted").isEqualTo(AnalysisView.State.ACCEPTED);
        assertThat(analyses.view(id).stoppedBy()).as("by no bound").isNull();
    }

    // Harm: the window shows an analysis as it was, since nobody hears that a result came in or
    // the person answered.
    @Test
    void theListenerHearsOfEachAnalysisThatChanged() {
        final String id = fakes.started(analyses);
        fakes.changed.clear();

        analyses.poll(id);
        assertThat(fakes.changed).as("a poll that finds nothing new").isEmpty();

        fakes.agents.newest.put(
                analyses.view(id).agents().get(1).task().name(),
                new AgentTasks.Newest(
                        Fakes.result(1, "RUNNING", Fakes.analysisOf("p1", "o/porelo#11")),
                        Fakes.START.toString(),
                        null));
        analyses.poll(id);
        assertThat(fakes.changed).as("a new result").containsExactly(id);

        fakes.changed.clear();
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Reject("No."));
        assertThat(fakes.changed).as("the person's answer").containsExactly(id);
    }

    // Harm: the usage is summed over the project's earlier tasks, or the key stock's total
    // misses the tasks an Extend or Analyze again started.
    @Test
    void theUsageCountsFromTheFirstStartAndTheViewCountsEveryTaskStarted() {
        final String id = fakes.started(analyses);
        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(5));

        analyses.again(id);
        analyses.poll(id);

        assertThat(fakes.agents.usageSince).as("since the first start").isEqualTo(Fakes.START);
        assertThat(analyses.view(id).tasksStarted()).as("both starts' tasks").isEqualTo(6);
    }

    // Harm: an agent whose Stop failed at the acceptance runs on, or the acceptance's failure
    // keeps its key stock from being ended.
    @Test
    void aStopThatFailsAtTheAcceptanceStillAcceptsAndTheNextPollStopsIt() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final Task left = analyses.view(id).agents().get(0).task();
        fakes.agents.failing.add(left.name());

        Fakes.acceptWhole(analyses, id);

        assertThat(analyses.accepted(id)).as("accepted all the same").isTrue();
        assertThat(fakes.agents.stopped).as("the others stopped").hasSize(2).doesNotContain(left);
        fakes.agents.failing.clear();
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("the next poll stops it").hasSize(3).contains(left);
        analyses.poll(id);
        assertThat(fakes.agents.stopped).as("and stops it only once").hasSize(3);
    }

    // Harm: a restart forgets the task a failed Stop left running after the acceptance.
    @Test
    void aTaskLeftRunningAtTheAcceptanceIsStoppedAfterARestart() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final Task left = analyses.view(id).agents().get(0).task();
        fakes.agents.failing.add(left.name());
        Fakes.acceptWhole(analyses, id);
        fakes.agents.failing.clear();

        fakes.analyses().pollAll();

        assertThat(fakes.agents.stopped).as("stopped after the restart").hasSize(3).contains(left);
    }

    // Harm: agents run on without a journaled start, so nothing ever stops them or counts them.
    @Test
    void aStartTheJournalCannotHoldStopsTheTasksItStarted() {
        final Made made = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true);
        fakes.journal.failingKind = Event.Started.class;

        assertThatThrownBy(() -> analyses.start(made.id()))
                .as("the journal's failure is thrown")
                .isInstanceOf(IllegalStateException.class);

        assertThat(fakes.agents.stopped).as("every task started is stopped").hasSize(3);
        assertThat(analyses.view(made.id()).state())
                .as("still only made")
                .isEqualTo(AnalysisView.State.MADE);
    }

    // Harm: one analysis's broken journal keeps every other analysis of the project from being
    // read, polled or answered.
    @Test
    void anUnreadableJournalFailsOnlyItsOwnAnalysis() {
        final String broken = fakes.started(analyses);
        final String whole = fakes.started(analyses);
        fakes.journal.unreadable.add(broken);

        final Analyses restarted = fakes.analyses();

        assertThat(restarted.view(whole).id()).as("the other one is read").isEqualTo(whole);
        assertThatThrownBy(() -> restarted.view(broken))
                .as("the broken one fails closed")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(broken);
        assertThat(restarted.ids()).as("only the one read is listed").containsExactly(whole);
        restarted.pollAll();
    }

    // -- What goes on while an acceptance writes --

    /** Every agent's finished result while the board holds all issues but one as closed. */
    private void oneIssueOpen(final String id) {
        fakes.board.closed.addAll(List.of("o/porelo-frontend#12", "o/porelo#13"));
        for (final AnalysisView.AgentView agent : analyses.view(id).agents()) {
            analyses.resultGiven(id, agent.agent().name(), Fakes.result(1, "DONE"));
        }
    }

    /** An analysis of story one whose one issue analysis is accepted, so it can be accepted. */
    private String acceptable() {
        final String id = fakes.started(analyses);
        oneIssueOpen(id);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "DONE", Fakes.analysisOf("p1", "o/porelo#11")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Accept());
        return id;
    }

    /** Accepts an analysis beside the test, held at its first write into an issue. */
    private CompletableFuture<Void> acceptHeldAtItsWrite(final String id) throws Exception {
        fakes.writes.hold();
        final CompletableFuture<Void> accept =
                CompletableFuture.runAsync(() -> Fakes.acceptWhole(analyses, id));
        assertThat(fakes.writes.entered.await(10, TimeUnit.SECONDS))
                .as("the acceptance writes")
                .isTrue();
        return accept;
    }

    /** What a call beside the acceptance ends with, null where it was taken. */
    private static @Nullable Throwable beside(final Runnable call) throws Exception {
        final CompletableFuture<Throwable> ended = new CompletableFuture<>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                call.run();
                                ended.complete(null);
                            } catch (final Throwable thrown) {
                                ended.complete(thrown);
                            }
                        });
        return ended.get(5, TimeUnit.SECONDS);
    }

    // Harm: a slow tracker keeps every person from reading any analysis of the project, and its
    // stream from every frame, until the last issue is written and the last agent stopped.
    @Test
    void anAnalysisIsReadWhileItsAcceptanceWritesAndWhileItStopsTheAgents() throws Exception {
        final String id = acceptable();
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(CompletableFuture.supplyAsync(() -> analyses.view(id).state()))
                    .as("the analysis as it stood before, while the write waits")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isEqualTo(AnalysisView.State.RUNNING);
            assertThat(CompletableFuture.supplyAsync(analyses::ids))
                    .as("the project's analyses")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isEqualTo(List.of(id));

            fakes.writes.free();
            assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS))
                    .as("the agents are being stopped")
                    .isTrue();
            assertThat(CompletableFuture.supplyAsync(() -> analyses.view(id).state()))
                    .as("the analysis while a Stop waits")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isEqualTo(AnalysisView.State.RUNNING);
        } finally {
            fakes.writes.free();
            stops.countDown();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(analyses.accepted(id)).as("accepted").isTrue();
        assertThat(fakes.agents.stopped).as("each agent stopped once").hasSize(3);
    }

    // Harm: an answer given while the acceptance writes changes what the person accepts after it
    // was read, or a second acceptance writes everything twice.
    @Test
    void everyCallOfThePersonIsRefusedWhileAnAcceptanceWritesAndChangesNothing() throws Exception {
        final String id = fakes.started(analyses);
        oneIssueOpen(id);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "ASKING",
                        Fakes.analysisOf("p1", "o/porelo#11"),
                        Fakes.finding("f1", false),
                        Fakes.question("q1")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Accept());
        final List<QuestionAnswer> block =
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null));
        analyses.answerQuestions(id, block, Fakes.ANY_DECISION);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        Fakes.analysisOf("p1", "o/porelo#11"),
                        Fakes.finding("f1", false),
                        Fakes.question("q1")));
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            final List<Event> events = fakes.journal.events(id);
            final List<String> judged = new java.util.ArrayList<>();
            final Map<String, Runnable> calls = new java.util.LinkedHashMap<>();
            calls.put("a second acceptance", () -> Fakes.acceptWhole(analyses, id));
            calls.put(
                    "an answer",
                    () ->
                            analyses.answer(
                                    id,
                                    Fakes.key(analyses, id, "porelo/f1"),
                                    new Answer.Reject("No.")));
            calls.put(
                    "a block of answers",
                    () -> analyses.answerQuestions(id, block, (key, line) -> judged.add(key)));
            calls.put("Accept all", () -> analyses.acceptAll(id));
            calls.put("Analyze again", () -> analyses.again(id));
            calls.put("Extend", () -> analyses.extend(id, 1, 1));
            for (final Map.Entry<String, Runnable> call : calls.entrySet()) {
                assertThat(beside(call.getValue()))
                        .as("%s is refused at once", call.getKey())
                        .isInstanceOfSatisfying(
                                AnalysisRefusal.class,
                                refused ->
                                        assertThat(refused.code())
                                                .isEqualTo(AnalysisRefusal.Code.NOT_ACCEPTABLE))
                        .hasMessage("The analysis is being accepted; try again in a moment.");
            }
            assertThat(fakes.journal.events(id)).as("nothing recorded").isEqualTo(events);
            assertThat(judged).as("no answer judged").isEmpty();
            assertThat(fakes.agents.starts).as("no agent started").hasSize(3);
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(fakes.writes.done)
                .as("written once, the answer with it")
                .containsExactly(
                        "analysis o/porelo#11 M 90", "decision o/porelo#11 Which? A: First.");
    }

    // Harm: a result handed in while the acceptance wrote is lost when the write fails, or the
    // analysis stays closed to the person for good.
    @Test
    void aResultGivenWhileAnAcceptanceWritesIsTakenOnceItFailedAndTheAnalysisIsOpenAgain()
            throws Exception {
        final String id = acceptable();
        fakes.writes.failing = "analysis";
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        final int events = fakes.journal.events(id).size();
        try {
            for (final String finding : List.of("f1", "f2")) {
                assertThat(
                                beside(
                                        () ->
                                                analyses.resultGiven(
                                                        id,
                                                        "Architect",
                                                        Fakes.result(
                                                                1,
                                                                "DONE",
                                                                Fakes.finding(finding, false)))))
                        .as("the result is not refused")
                        .isNull();
            }
            assertThat(fakes.journal.events(id)).as("nor taken yet").hasSize(events);
        } finally {
            fakes.writes.free();
        }
        assertThat(accept)
                .as("the failed write is thrown on")
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableOfType(java.util.concurrent.ExecutionException.class)
                .withMessageContaining("Not all of it is saved");

        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()))
                .as("the newest result given meanwhile stands")
                .containsExactlyInAnyOrder("porelo/p1", "Architect/f2");
        assertThat(fakes.agents.stopped).as("no agent stopped").isEmpty();
        fakes.writes.failing = null;
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted at the next try").isTrue();
        assertThat(fakes.writes.done)
                .as("written then")
                .containsExactly("analysis o/porelo#11 M 90");
    }

    // Harm: a result handed in while the acceptance wrote changes an analysis that is accepted.
    @Test
    void aResultGivenWhileAnAcceptanceWritesChangesNothingOnceAccepted() throws Exception {
        final String id = acceptable();
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(
                            beside(
                                    () ->
                                            analyses.resultGiven(
                                                    id,
                                                    "Architect",
                                                    Fakes.result(
                                                            1,
                                                            "RUNNING",
                                                            Fakes.finding("f1", true)))))
                    .as("the result is not refused")
                    .isNull();
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));

        assertThat(fakes.journal.events(id))
                .as("the result is not recorded")
                .filteredOn(
                        event ->
                                event instanceof Event.ResultTaken taken
                                        && taken.content().contains("f1"))
                .isEmpty();
        assertThat(analyses.accepted(id)).as("accepted").isTrue();
    }

    // Harm: a draft deleted while its analysis is being accepted leaves that analysis standing for
    // good, or a restart reads it back as standing.
    @Test
    void anEndWhileAnAcceptanceWritesEndsTheAnalysisAfterIt() throws Exception {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        oneIssueOpen(id);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "DONE", Fakes.analysisOf("p1", "o/porelo#11")));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/p1"), new Answer.Accept());
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(beside(() -> analyses.end(id))).as("the end is taken").isNull();
            assertThat(CompletableFuture.supplyAsync(() -> analyses.ofExtension(order.key())))
                    .as("and the draft has no analysis at once")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isNull();
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));

        assertThat(fakes.journal.events(id).reversed().subList(0, 3))
                .extracting(Object::getClass)
                .as("the end after the acceptance and its stops")
                .isEqualTo(List.of(Event.Ended.class, Event.Stopped.class, Event.Accepted.class));
        assertThat(analyses.view(id).state()).as("ended").isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.stopped).as("each agent stopped once").hasSize(3);
        assertThat(fakes.analyses().view(id))
                .as("a restart reads the same analysis back")
                .isEqualTo(analyses.view(id));
    }

    // Harm: a draft deleted while its analysis's acceptance fails leaves its agents running with
    // nobody to stop them.
    @Test
    void anEndWhileAnAcceptanceWritesStopsTheAgentsThoughTheAcceptanceFails() throws Exception {
        final String id = acceptable();
        fakes.writes.failing = "analysis";
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(beside(() -> analyses.end(id))).as("the end is taken").isNull();
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the failed write is thrown on").failsWithin(Duration.ofSeconds(10));

        assertThat(analyses.view(id).state()).as("ended").isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.stopped).as("each agent stopped").hasSize(3);
    }

    // Harm: the list of projects waits until Porelo stopped the last agent of an analysis somebody
    // ends, or the person starts or accepts one whose agents are being stopped.
    @Test
    void whileAnEndStopsTheAgentsTheOpenAnalysesAreAnsweredAndNothingElseIsTaken()
            throws Exception {
        final String id = acceptable();
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Void> end = CompletableFuture.runAsync(() -> analyses.end(id));
        try {
            assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS))
                    .as("the agents are being stopped")
                    .isTrue();
            assertThat(CompletableFuture.supplyAsync(() -> analyses.open()))
                    .as("the open analyses while a Stop waits")
                    .succeedsWithin(Duration.ofSeconds(5));
            for (final Runnable call :
                    List.<Runnable>of(
                            () -> analyses.again(id),
                            () -> analyses.acceptAll(id),
                            () -> Fakes.acceptWhole(analyses, id))) {
                assertThat(code(java.util.Objects.requireNonNull(beside(call))))
                        .as("a call while the agents are being stopped")
                        .isEqualTo(AnalysisRefusal.Code.ENDED);
            }
            assertThat(beside(() -> analyses.end(id))).as("a second end").isNull();
            assertThat(beside(() -> analyses.poll(id))).as("a poll").isNull();
        } finally {
            stops.countDown();
        }
        assertThat(end).as("the end is over").succeedsWithin(Duration.ofSeconds(10));
        assertThat(analyses.open()).as("ended").isEmpty();
        assertThat(fakes.agents.stopped).as("each agent stopped once").hasSize(3);
        assertThat(fakes.writes.saves).as("nothing written").isEmpty();
    }

    // Harm: an end asked while an acceptance writes holds up the list of projects after it.
    @Test
    void whileAnEndAskedDuringAnAcceptanceStopsTheAgentsTheOpenAnalysesAreAnswered()
            throws Exception {
        final String id = acceptable();
        fakes.writes.failing = "analysis";
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(beside(() -> analyses.end(id))).as("the end is taken").isNull();
            fakes.writes.free();
            assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS))
                    .as("the agents are being stopped")
                    .isTrue();
            assertThat(CompletableFuture.supplyAsync(() -> analyses.open()))
                    .as("the open analyses while a Stop waits")
                    .succeedsWithin(Duration.ofSeconds(5));
        } finally {
            fakes.writes.free();
            stops.countDown();
        }
        assertThat(accept).as("the failed write is thrown on").failsWithin(Duration.ofSeconds(10));
        assertThat(analyses.view(id).state()).as("ended").isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.stopped).as("each agent stopped once").hasSize(3);
    }

    // Harm: after a stop of the planner in the middle of an end, the agents run on and the analysis
    // is open again.
    @Test
    void anEndAStopCutOffWhileItStoppedTheAgentsIsFinishedByThePoll() throws Exception {
        final String id = acceptable();
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Void> end = CompletableFuture.runAsync(() -> analyses.end(id));
        final Analyses restarted;
        try {
            assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS)).isTrue();
            restarted = fakes.analyses();
        } finally {
            stops.countDown();
        }
        assertThat(end).succeedsWithin(Duration.ofSeconds(10));
        fakes.agents.stopped.clear();

        restarted.poll(id);

        assertThat(restarted.view(id).state()).isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.stopped).as("each agent stopped").hasSize(3);
    }

    /** An analysis of two stories that belongs to neither a run nor a draft. */
    private String ofTwoStories() {
        return analyses.make(new Scope(List.of("o/p#1", "o/p#2")), new Seen(Map.of()), true).id();
    }

    private void assertNotEndable(final String id, final String why) {
        assertThat(analyses.view(id).endable()).as("told: %s", why).isFalse();
        assertThatThrownBy(() -> analyses.endByPerson(id))
                .as(why)
                .isInstanceOf(AnalysisRefusal.class)
                .extracting(AnalysesTest::code)
                .isEqualTo(AnalysisRefusal.Code.NOT_ENDABLE);
    }

    // Harm: agents go on spending on an analysis nobody wants, and it stays in the menu for good.
    @Test
    void anAnalysisOfTwoStoriesThePersonEndsStopsItsAgentsAndIsOpenNoMore() {
        final String made = ofTwoStories();
        final String id = ofTwoStories();
        analyses.start(id);
        assertThat(analyses.view(made).endable()).as("before its start").isTrue();
        assertThat(analyses.view(id).endable()).as("while it runs").isTrue();

        analyses.endByPerson(made);
        analyses.endByPerson(id);

        assertThat(fakes.agents.stopped).as("each agent of the started one").hasSize(3);
        assertThat(analyses.open()).as("none is open").isEmpty();
        assertThat(fakes.analyses().open()).as("nor after a restart").isEmpty();
        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.writes.saves).as("no issue written").isEmpty();
        assertThat(fakes.writes.moved).as("no issue moved").isEmpty();
        assertNotEndable(id, "one ended already");
    }

    // Harm: a run or a plan's draft waits for an analysis that is gone.
    @Test
    void anAnalysisOfARunOrADraftIsNotThePersonsToEndAndNothingOfItStops() {
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final String draft =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(draft);
        analyses.makeOfRun("r1", "o/p#1", List.of("o/porelo#11"), null, "", true);
        analyses.start("r1");

        assertNotEndable(draft, "a draft's");
        assertNotEndable("r1", "a run's");

        assertThat(fakes.agents.stopped).as("nothing stopped").isEmpty();
        assertThat(analyses.open()).as("both stand").hasSize(2);
    }

    // Harm: the plans the person accepted are written into the issues, and the analysis reads as
    // ended without them.
    @Test
    void anAnalysisBeingAcceptedIsNotEndedByThePersonAndItsAcceptanceStands() throws Exception {
        final String id = acceptable();
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            assertThat(analyses.view(id).endable()).as("told while it is accepted").isFalse();
            assertThat(
                            code(
                                    java.util.Objects.requireNonNull(
                                            beside(() -> analyses.endByPerson(id)))))
                    .isEqualTo(AnalysisRefusal.Code.NOT_ENDABLE);
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));

        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.ACCEPTED);
        assertThat(fakes.journal.events(id))
                .as("no end was kept")
                .noneMatch(Event.EndAsked.class::isInstance);
        assertNotEndable(id, "an accepted one");
    }

    // Harm: a second window reads an analysis whose agents are being stopped as running on.
    @Test
    void anAnalysisBeingEndedIsNotEndedOnceMore() throws Exception {
        final String id = fakes.started(analyses);
        final CountDownLatch stops = new CountDownLatch(1);
        fakes.agents.stopsHeld = stops;
        final CompletableFuture<Void> end =
                CompletableFuture.runAsync(() -> analyses.endByPerson(id));
        try {
            assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS)).isTrue();
            assertNotEndable(id, "one being ended");
        } finally {
            stops.countDown();
        }
        assertThat(end).succeedsWithin(Duration.ofSeconds(10));
        assertThat(fakes.agents.stopped).as("each agent stopped once").hasSize(3);
    }

    // Harm: the planner restarts after an update in the middle of a start, so the agents already
    // up are stopped, their keys are spent and the analysis stands as not started.
    @Test
    void anAnalysisIsToldAsStartingUntilItsStartEnded() throws Exception {
        final String id = ofTwoStories();
        assertThat(analyses.starting()).as("before the start").isFalse();
        fakes.agents.startsHeld = new CountDownLatch(1);
        final CompletableFuture<Void> start = CompletableFuture.runAsync(() -> analyses.start(id));
        try {
            assertThat(fakes.agents.starting.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(analyses.starting()).as("while its agents start").isTrue();
        } finally {
            fakes.agents.freeStarts();
        }
        assertThat(start).as("the start ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(analyses.starting()).as("after the start").isFalse();
    }

    // Harm: an end pressed while the agents start is lost, and they run on unwanted.
    @Test
    void anEndOfThePersonWhileTheAgentsStartIsKeptAndEndsTheAnalysisAfterIt() throws Exception {
        final String id = ofTwoStories();
        fakes.agents.startsHeld = new CountDownLatch(1);
        final CompletableFuture<Void> start = CompletableFuture.runAsync(() -> analyses.start(id));
        try {
            assertThat(fakes.agents.starting.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(analyses.view(id).endable()).as("while its agents start").isTrue();
            assertThat(beside(() -> analyses.endByPerson(id))).as("taken").isNull();
            assertThat(analyses.view(id).state())
                    .as("as it stood before")
                    .isEqualTo(AnalysisView.State.MADE);
            assertNotEndable(id, "one whose end is kept");
        } finally {
            fakes.agents.freeStarts();
        }
        assertThat(start).as("the start is given up").failsWithin(Duration.ofSeconds(10));

        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.starts).as("no further agent started").hasSize(1);
        assertThat(fakes.agents.stopped).as("the one started is stopped").hasSize(1);
    }

    // Harm: a bound reached while the acceptance writes stops the agents as by a bound, and a
    // failed acceptance leaves an analysis that says so though the person only accepted it.
    @Test
    void aPollWhileAnAcceptanceWritesRecordsAndStopsNothing() throws Exception {
        final String id = acceptable();
        fakes.agents.hold();
        final CompletableFuture<Void> earlier = CompletableFuture.runAsync(() -> analyses.poll(id));
        assertThat(fakes.agents.entered.await(10, TimeUnit.SECONDS))
                .as("a poll begun before waits on Porelo")
                .isTrue();
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            fakes.clock.now = Fakes.START.plus(Duration.ofDays(8));
            final List<Event> events = fakes.journal.events(id);
            fakes.agents.newest.put(
                    analyses.view(id).agents().get(2).task().name(),
                    new AgentTasks.Newest(
                            Fakes.result(1, "RUNNING", Fakes.finding("f1", true)),
                            Fakes.START.toString(),
                            null));
            fakes.agents.free();

            assertThat(earlier)
                    .as("the poll begun before ends")
                    .succeedsWithin(Duration.ofSeconds(5));
            assertThat(beside(() -> analyses.poll(id))).as("a poll begun meanwhile").isNull();

            assertThat(fakes.journal.events(id)).as("nothing recorded").isEqualTo(events);
            assertThat(fakes.agents.stopped).as("nothing stopped").isEmpty();
        } finally {
            fakes.agents.free();
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(analyses.view(id).stoppedBy()).as("stopped by no bound").isNull();
    }

    /** A poll that found the end time passed and is held at its first Stop. */
    private CompletableFuture<Void> pollHeldAtItsStop(final String id, final CountDownLatch stops)
            throws Exception {
        fakes.agents.stopsHeld = stops;
        fakes.clock.now = Fakes.START.plus(Duration.ofDays(8));
        final CompletableFuture<Void> poll = CompletableFuture.runAsync(() -> analyses.poll(id));
        assertThat(fakes.agents.stopping.await(10, TimeUnit.SECONDS))
                .as("the poll stops the agents at the bound")
                .isTrue();
        return poll;
    }

    // Harm: an analysis whose agents a bound stopped reads as running for good after an acceptance
    // that failed, so nobody extends it.
    @Test
    void aBoundWhoseStopsWentOutIsRecordedThoughAnAcceptanceWritesAndFails() throws Exception {
        final String id = acceptable();
        final CountDownLatch stops = new CountDownLatch(1);
        final CompletableFuture<Void> poll = pollHeldAtItsStop(id, stops);
        fakes.writes.failing = "analysis";
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            stops.countDown();
            assertThat(poll).as("the poll ends").succeedsWithin(Duration.ofSeconds(10));
        } finally {
            stops.countDown();
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance fails").failsWithin(Duration.ofSeconds(10));

        assertThat(analyses.view(id).state())
                .as("stopped, as its agents are")
                .isEqualTo(AnalysisView.State.STOPPED);
        assertThat(analyses.view(id).stoppedBy())
                .as("by its end time")
                .isEqualTo(Event.Bound.END_TIME);
        final Analyses again = fakes.analyses();
        // Which issues are closed is the board's to tell, read at each poll.
        again.poll(id);
        assertThat(again.view(id))
                .as("a restart reads the same analysis back")
                .isEqualTo(analyses.view(id));
    }

    // Harm: an analysis accepted while a bound stopped its agents reads as stopped after a restart,
    // or its tasks are stopped at every poll from then on.
    @Test
    void anAcceptanceAfterABoundRecordedMeanwhileStandsAlsoAfterARestart() throws Exception {
        final String id = acceptable();
        final CountDownLatch stops = new CountDownLatch(1);
        final CompletableFuture<Void> poll = pollHeldAtItsStop(id, stops);
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        try {
            stops.countDown();
            assertThat(poll).as("the poll ends").succeedsWithin(Duration.ofSeconds(10));
        } finally {
            stops.countDown();
            fakes.writes.free();
        }
        assertThat(accept).as("the acceptance ends").succeedsWithin(Duration.ofSeconds(10));

        assertThat(fakes.journal.events(id))
                .filteredOn(
                        event ->
                                event instanceof Event.Accepted
                                        || event instanceof Event.BoundReached)
                .extracting(Object::getClass)
                .as("the acceptance after the bound")
                .isEqualTo(List.of(Event.BoundReached.class, Event.Accepted.class));
        final Analyses after = fakes.analyses();
        assertThat(after.view(id).state())
                .as("accepted after a restart")
                .isEqualTo(AnalysisView.State.ACCEPTED);
        assertThat(after.view(id)).as("the same analysis").isEqualTo(analyses.view(id));
        final int stopped = fakes.agents.stopped.size();
        after.poll(id);
        assertThat(fakes.agents.stopped).as("no task stopped again").hasSize(stopped);
    }

    // Harm: two acceptances of a project change the same issue side by side, and one writes over
    // the other.
    @Test
    void twoAcceptancesOfAProjectNeverWriteSideBySide() throws Exception {
        final String first = acceptable();
        final String second = acceptable();
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(first);
        final CompletableFuture<Void> other =
                CompletableFuture.runAsync(() -> Fakes.acceptWhole(analyses, second));
        try {
            final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            Throwable refused = null;
            while (!(refused instanceof AnalysisRefusal) && System.nanoTime() < until) {
                // Refused only once the second acceptance is under way, else as answered already.
                refused =
                        beside(
                                () ->
                                        analyses.answer(
                                                second,
                                                Fakes.key(analyses, second, "porelo/p1"),
                                                new Answer.Accept()));
                if (refused instanceof AnalysisRefusal answered
                        && answered.code() == AnalysisRefusal.Code.ANSWERED) {
                    refused = null;
                    Thread.sleep(5);
                }
            }
            assertThat(refused)
                    .as("the second acceptance is under way")
                    .hasMessage("The analysis is being accepted; try again in a moment.");
            assertThat(other).as("and waits for the first one's writes").isNotDone();
            assertThat(fakes.writes.checked).as("nor judged yet").hasSize(1);
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).as("the first ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(other).as("the second ends").succeedsWithin(Duration.ofSeconds(10));
        assertThat(fakes.writes.mostAtOnce).as("never two at once").hasValue(1);
        assertThat(fakes.writes.done).as("both written").hasSize(2);
    }

    // -- What may be accepted --

    private List<String> refused(final Runnable call) {
        return refusal(call).reasons();
    }

    private AnalysisRefusal refusal(final Runnable call) {
        final AnalysisRefusal refused =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        AnalysisRefusal.class, call::run);
        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.code()).as("the code").isEqualTo(AnalysisRefusal.Code.NOT_ACCEPTABLE);
        return refused;
    }

    // Harm: the person reads that an analysis is not ready though a point stops it, or that nothing
    // was saved though an earlier try left some of it on the board.
    @Test
    void aRefusalSaysWhetherPointsStopItAndWhetherNothingWasSaved() {
        final String id = fakes.started(analyses);
        assertThat(refusal(() -> Fakes.acceptWhole(analyses, id)))
                .as("not ready")
                .hasMessage("The analysis cannot be accepted yet.");

        fakes.allGive(analyses, id, 1);
        fakes.writes.unfit = "o/porelo#13";
        assertThat(refusal(() -> Fakes.acceptWhole(analyses, id)))
                .as("one point")
                .hasMessage("Not accepted, and nothing was saved: 1 point cannot be taken over.");

        analyses.resultGiven(
                id,
                "Architect",
                Fakes.result(
                        1,
                        "DONE",
                        Fakes.newIssue("n1")
                                .replace(
                                        "]",
                                        ",{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"},"
                                                + "{\"id\":\"s2\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"XL\",\"text\":\"t\"}]")));
        fakes.writes.unfitPoint = "Architect/n1";
        assertThat(refusal(() -> analyses.acceptAll(id)))
                .as("Accept all: an analysis, the new issue, and two sizes against an analysis")
                .hasMessage("Not accepted, and nothing was saved: 4 points cannot be taken over.");

        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE"));
        fakes.writes.unfit = null;
        fakes.writes.refusing = "o/porelo#13";
        assertThat(refusal(() -> Fakes.acceptWhole(analyses, id)))
                .as("a save the board refused in part")
                .hasMessage(
                        "Not all of it is saved; accept again, and only what is missing is"
                                + " written.");
        fakes.writes.unfit = "o/porelo#13";
        assertThat(refusal(() -> Fakes.acceptWhole(analyses, id)))
                .as("the next try, after a part was saved")
                .hasMessage(
                        "Not accepted: 1 point cannot be taken over. What was saved before"
                                + " stands.");
    }

    // Harm: an analysis whose agents still work is accepted, and its issues move on unanalyzed.
    @Test
    void aResultItsAgentStillWorksOnHoldsTheAcceptance() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "RUNNING", Fakes.analysesOf("porelo")));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("porelo has no finished result to revision 1.");
        assertThat(analyses.view(id).agents().get(1).live())
                .as("it works on")
                .isEqualTo(AnalysisView.Live.RUNNING);

        fakes.allGive(analyses, id, 1);
        assertThat(analyses.view(id).agents().get(1).live())
                .as("finished")
                .isEqualTo(AnalysisView.Live.RESULT_GIVEN);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted once finished").isTrue();
    }

    // Harm: the person accepts an older result while the agent's correction of it is still owed.
    @Test
    void aRefusedNewestResultHoldsTheAcceptanceUntilACorrectedOne() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE", "\"mood\":\"good\""));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("The newest result of porelo was refused.");

        fakes.allGive(analyses, id, 1);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted once corrected").isTrue();
    }

    // Harm: the person accepts an earlier result while the agent's later one could not be used.
    @Test
    void aLaterResultThatCannotBeUsedHoldsTheAcceptanceUntilAUsableOne() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String porelo = analyses.view(id).agents().get(1).task().name();
        final String earlier = Fakes.result(1, "DONE", Fakes.analysesOf("porelo"));
        fakes.agents.newest.put(
                porelo, new AgentTasks.Newest(earlier, Fakes.START.toString(), "too-large"));
        analyses.poll(id);

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("The newest result of porelo cannot be used: too-large.");

        fakes.agents.newest.put(
                porelo, new AgentTasks.Newest(earlier, Fakes.START.toString(), null));
        analyses.poll(id);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("accepted once usable").isTrue();
    }

    // Harm: an issue no agent analyzed is moved on without a plan, or a closed one, or one in a
    // repository no lane works, holds the acceptance for good.
    @Test
    void anOpenIssueWithoutAnAnalysisHoldsTheAcceptanceAndAClosedOneDoesNot() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "DONE", Fakes.analysisOf("a11", "o/porelo#11")));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("The issue o/porelo#13 has no analysis.");
        assertThat(analyses.view(id).agents().get(1).live())
                .as("its agent has not finished")
                .isEqualTo(AnalysisView.Live.RUNNING);

        fakes.board.closed.add("o/porelo#13");
        analyses.poll(id);
        assertThat(analyses.view(id).waiting()).as("a poll sees it closed").isEmpty();
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("a closed issue needs none").isTrue();
    }

    @Test
    void anIssueInARepositoryNoLaneWorksIsWaitedForByNobody() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "DONE", Fakes.analysesOf("Frontend")));
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE"));

        assertThat(analyses.view(id).waiting()).as("nothing holds the acceptance").isEmpty();
    }

    // Harm: the person takes the whole story as analyzed, though nobody analyzed one of its issues.
    @Test
    void anOpenIssueOfTheOwnRepositoryNobodyAnalyzesIsNamedUntilTheAnalysisIsClosed() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());
        final String id = analyses.make(new Scope(List.of("o/p#1")), new Seen(Map.of()), true).id();

        assertThat(notAnalyzed(id))
                .as("before the start")
                .containsExactly("o/porelo#11", "o/porelo#13");
        analyses.start(id);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "DONE", Fakes.analysesOf("Frontend")));
        assertThat(notAnalyzed(id))
                .as("before the acceptance; the issue of a lane is not named")
                .containsExactly("o/porelo#11", "o/porelo#13");
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "DONE", Fakes.analysisOf("p1", "o/porelo#11")));
        assertThat(notAnalyzed(id))
                .as("one the reviewer gave an analysis is not named")
                .containsExactly("o/porelo#13");
        fakes.board.closed.add("o/porelo#13");
        assertThat(notAnalyzed(id)).as("nor is a closed one").isEmpty();
        fakes.board.closed.clear();
        Fakes.acceptWhole(analyses, id);

        assertThat(notAnalyzed(id)).as("none once accepted").isEmpty();
    }

    // Harm: the person rejects a plan and reads that nobody analyzed the issue.
    @Test
    void anIssueWhoseAnalysisThePersonDecidedIsNotNamedOnceItsAgentLeftItOut() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "DONE", Fakes.analysisOf("p1", "o/porelo#11")));
        analyses.answer(id, Fakes.key(analyses, id, "Architect/p1"), new Answer.Reject("No."));
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE"));

        assertThat(notAnalyzed(id)).containsExactly("o/porelo#13");
    }

    // Harm: an issue nobody analyzed goes to the analyzed state with no plan, and is built so.
    @Test
    void theAcceptanceOfADraftsAnalysisLeavesAnIssueWithoutAPlanInNoLaneWhereItStands() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());
        fakes.writes.to = "Analyzed";
        final Fakes.Order order = new Fakes.Order();
        fakes.extensions.put(order.key(), order);
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "DONE", Fakes.analysesOf("Frontend")));
        // An answered SCOPE question of #11 writes a decision into it, which is no plan.
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "ASKING", Fakes.scopeFinding("f1", "q1")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "Architect/q1"), "a", null)),
                Fakes.ANY_DECISION);
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "DONE", Fakes.scopeFinding("f1", "q1")));

        assertThat(analyses.staying(id))
                .as("told before the acceptance")
                .containsExactlyInAnyOrder("o/porelo#11", "o/porelo#13");
        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.moved)
                .singleElement()
                .satisfies(
                        moving ->
                                assertThat(moving.kept())
                                        .as("both stay, the analyzed one moves")
                                        .containsExactlyInAnyOrder("o/porelo#11", "o/porelo#13"));
        assertThat(fakes.analyses().kept(id))
                .as("also for a planner started anew")
                .containsExactlyInAnyOrder("o/porelo#11", "o/porelo#13");
    }

    // Harm: the person is not told that an issue added since gets no plan, or is told so of one
    // their own accepted proposal filed.
    @Test
    void anIssueAddedAfterTheStartIsNamedAlsoAfterAnalyzeAgainAndAFiledOneNever() {
        ownRules("porelo", fakes.rules.owners(), fakes.rules.reviewers());
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "RUNNING", Fakes.newIssue("n1")));
        analyses.answer(id, Fakes.key(analyses, id, "Architect/n1"), new Answer.Accept());
        added("o/p#1", "o/porelo#101", "porelo");
        added("o/p#1", "o/porelo-frontend#40", "porelo-frontend");
        final List<String> named = List.of("o/porelo#11", "o/porelo#13", "o/porelo-frontend#40");

        assertThat(notAnalyzed(id)).as("while it runs").isEqualTo(named);
        analyses.again(id);
        assertThat(notAnalyzed(id)).as("after Analyze again").isEqualTo(named);
    }

    // Harm: each agent started anew is asked for a plan that then refuses its whole result, and
    // its work is paid twice.
    @Test
    void analyzeAgainAsksNoAgentForAnIssueAddedAfterTheStart() {
        added("o/p#2", "o/porelo#21", "porelo");
        final String id =
                analyses.make(new Scope(List.of("o/p#1", "o/p#2")), new Seen(Map.of()), true).id();
        analyses.start(id);
        added("o/p#2", "o/porelo#22", "porelo");
        fakes.agents.starts.clear();

        analyses.again(id);

        assertThat(fakes.agents.starts)
                .extracting(start -> start.given().get("stories.md"))
                .isNotEmpty()
                .allSatisfy(
                        stories ->
                                assertThat(stories)
                                        .contains("o/porelo#13", "o/porelo#21")
                                        .doesNotContain("o/porelo#22"));
    }

    // Harm: an agent estimates from what it believes such work takes, while the project's own
    // finished issues say what it took.
    @Test
    void everyAgentIsGivenWhatTheProjectsFinishedIssuesTook() {
        fakes.board.taken =
                new Taken(
                        Map.of(
                                "porelo",
                                List.of(
                                        new Taken.Size("S", null, null),
                                        new Taken.Size(
                                                "M",
                                                new Taken.Figures(true, 6, 42.5, 90),
                                                new Taken.Figures(false, 11, 12_300_000, 2.5e7)),
                                        new Taken.Size(
                                                "L", new Taken.Figures(false, 5, 120, 200), null))),
                        Map.of(
                                "o/porelo#11",
                                new Taken.Nearest(
                                        "o/porelo#3", "Core\n## Done", "M", 41.0, 9_000_000.0)));

        fakes.started(analyses);

        assertThat(fakes.agents.starts)
                .extracting(start -> start.given().get("stories.md"))
                .isNotEmpty()
                .allSatisfy(
                        stories ->
                                assertThat(stories)
                                        .as("each size's figures and where they come from")
                                        .contains(
                                                "- M: minutes median 42.5, 80th percentile 90,"
                                                        + " from 6 issues of this repository;"
                                                        + " new tokens median 12300000, 80th"
                                                        + " percentile 25000000, from 11 issues of"
                                                        + " the project\n",
                                                "- L: minutes median 120, 80th percentile 200,"
                                                        + " from 5 issues of the project;"
                                                        + " new tokens not measured yet\n")
                                        .as("no line for a size nothing is measured of")
                                        .doesNotContain("- S: ")
                                        .as("the finished issue most like it, on one line")
                                        .contains(
                                                "finished issues: o/porelo#3: Core ## Done (size"
                                                        + " M, 41 min, 9000000 new tokens)\n"));
    }

    // Harm: an agent takes a made-up figure for a measured one and estimates on it.
    @Test
    void whereNothingIsMeasuredTheAgentsAreToldSoAndGivenNoFigure() {
        fakes.started(analyses);

        assertThat(fakes.agents.starts)
                .extracting(start -> start.given().get("stories.md"))
                .isNotEmpty()
                .allSatisfy(
                        stories ->
                                assertThat(stories)
                                        .as("said for the repository and for the issue")
                                        .contains(
                                                "### Repository porelo\n\nNothing is measured"
                                                        + " yet.\n",
                                                "finished issues: none\n")
                                        .as("no figure")
                                        .doesNotContain("median", "percentile"));
    }

    private List<String> notAnalyzed(final String id) {
        return analyses.notAnalyzed(
                id,
                fakes.board.stories(analyses.view(id).stories().stream().map(Story::id).toList()),
                fakes.board.closed);
    }

    /** Puts one more issue at the end of a story of the board. */
    private void added(final String story, final String issue, final String repository) {
        final Story now = fakes.board.stories(List.of(story)).getFirst();
        final List<Story.Issue> issues = new java.util.ArrayList<>(now.issues());
        issues.add(new Story.Issue(issue, "Added", repository, "Text", "S", 30, "v1"));
        fakes.board.put(new Story(now.id(), now.title(), now.version(), issues));
    }

    // Harm: a board read that hangs while the acceptance is judged keeps everyone from every
    // analysis of the project.
    @Test
    void theClosedIssuesAreReadWhileNoAnalysisIsHeld() {
        final String id = fakes.started(analyses);
        final List<Boolean> held = new java.util.ArrayList<>();
        fakes.board.onClosed = () -> held.add(Thread.holdsLock(analyses));
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE"));

        analyses.poll(id);
        refused(() -> Fakes.acceptWhole(analyses, id));

        assertThat(held).as("read by the poll and by the acceptance").containsExactly(false, false);
    }

    // Harm: an agent that waits in its own console looks finished, and nobody learns why the
    // acceptance is held.
    @Test
    void anAgentThatAsksWithoutAQuestionHoldsTheAcceptanceAsWaitingInItsConsole() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.analysesOf("porelo")));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("porelo asks without a question; it waits in its console.");
    }

    // Harm: the person's answer changes nothing, since the plan written before it is accepted.
    @Test
    void anAnsweredAgentOwesAFinishedResultGivenAfterTheAnswer() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String[] members = {Fakes.question("q1"), Fakes.analysesOf("porelo")};

        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE", members));
        assertThat(analyses.view(id).agents().get(1).refused())
                .as("no result is finished with a question of its own open")
                .containsExactly(
                        "state: A result with an open question to the person is ASKING, not DONE.");
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", members));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly("porelo has no finished result since your answer.");

        analyses.resultGiven(id, "porelo", Fakes.result(1, "DONE", members));
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.accepted(id)).as("no new revision is needed").isTrue();
        assertThat(analyses.view(id).revision()).isEqualTo(1);
    }

    // Harm: an answer to one question counts for another the agent put in its place.
    @Test
    void aChangedQuestionIsOpenAgainUnderANewKey() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        final String before = Fakes.key(analyses, id, "porelo/q1");
        final List<QuestionAnswer> block = List.of(new QuestionAnswer(before, "a", null));
        analyses.answerQuestions(id, block, Fakes.ANY_DECISION);

        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "ASKING", Fakes.question("q1").replace("Which?", "Whose?")));

        assertThat(analyses.view(id).questions().getFirst().standing())
                .as("open again")
                .isEqualTo(Standing.OPEN);
        assertThat(fakes.analyses().view(id)).as("a restart reads it").isEqualTo(analyses.view(id));
        assertThat(analyses.answerQuestions(id, block, Fakes.ANY_DECISION))
                .as("the key of the question as it was, answered already")
                .containsExactly(before);
        assertThat(analyses.view(id).questions().getFirst().standing())
                .as("open still")
                .isEqualTo(Standing.OPEN);
    }

    // Harm: the choice the person took about a part no order names is lost once the agent leaves
    // the answered question out.
    @Test
    void aDecisionWhoseQuestionItsAgentLeftOutIsShownAndWritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1, "ASKING", Fakes.scopeFinding("f1", "q1"), Fakes.analysesOf("porelo")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);

        fakes.allGive(analyses, id, 1);

        assertThat(analyses.view(id).questions())
                .extracting(AnalysisView.QuestionView::standing)
                .as("still shown")
                .containsExactly(Standing.ANSWERED);
        Fakes.acceptWhole(analyses, id);
        assertThat(fakes.writes.done)
                .contains("decision o/porelo#11 Keep the setting? Drop it: Build only the order.");
    }

    // Harm: whoever builds the issue reads that nothing was decided, though the person decided it.
    @Test
    void anAnswerWithoutAFindingIsWrittenAsADecisionAndNamesTheOpenEntryItSettles() {
        fakes.board.text("- No language is set.");
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        answered(id, Fakes.openQuestion("q1", "Which?", "No language is set."));
        fakes.allGive(analyses, id, 1);

        Fakes.acceptWhole(analyses, id);

        assertThat(texts())
                .extracting(IssueWrites.Write.Text::decisions, IssueWrites.Write.Text::answered)
                .as("the decision with the words its question left out, and the entry to take out")
                .contains(
                        tuple(
                                List.of(
                                        "Which? A: First. (settles the open question: No language"
                                                + " is set.)"),
                                List.of("No language is set.")));
    }

    // Harm: an agent puts another question under the id of an answered one, and the answer is
    // lost while its entry still stands as open.
    @Test
    void anAnswerStaysADecisionThoughItsAgentGivesAnotherQuestionUnderItsId() {
        fakes.board.text("- No language is set.\n- No size is set.");
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        answered(id, Fakes.openQuestion("q1", "No language is set. Which?", "No language is set."));
        answered(id, Fakes.openQuestion("q1", "No size is set. Which?", "No size is set."));
        fakes.allGive(analyses, id, 1);

        Fakes.acceptWhole(fakes.analyses(), id);

        assertThat(texts())
                .extracting(IssueWrites.Write.Text::decisions, IssueWrites.Write.Text::answered)
                .as("both, after a restart too")
                .contains(
                        tuple(
                                List.of(
                                        "No language is set. Which? A: First.",
                                        "No size is set. Which? A: First."),
                                List.of("No language is set.", "No size is set.")));
    }

    // Harm: the agents started anew never learn the first answer, and ask or plan against it.
    @Test
    void analyzeAgainHandsOnEveryAnswerThoughTwoQuestionsHadOneId() {
        final String id = fakes.started(analyses);
        answered(id, Fakes.question("q1").replace("Which?", "Which language?"));
        answered(id, Fakes.question("q1").replace("Which?", "Which size?"));

        analyses.again(id);

        assertThat(fakes.agents.starts.getLast().given().get("answers.md"))
                .contains("Which language?", "Which size?");
    }

    // Harm: an answer names an entry that is not there, and the real one stays open.
    @Test
    void wordsNoAgentWasGivenAsOpenAreRefusedWhereTheTextGivenIsKnown() {
        fakes.board.text("- No language is set.");
        final Analyses before = analyses;
        final String id = fakes.started(before);
        final String result =
                Fakes.result(1, "ASKING", Fakes.openQuestion("q1", "Which?", "No size is set."));

        before.resultGiven(id, "porelo", result);

        assertThat(before.view(id).agents().get(1).refused())
                .as("the member is named")
                .singleElement()
                .asString()
                .startsWith("questions[0].open[0].words: ");
        // A person's change since the start does not count against the agents.
        fakes.board.text("- Reworded.");
        before.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1, "ASKING", Fakes.openQuestion("q1", "Which?", "No language is set.")));
        assertThat(before.view(id).agents().get(1).refused()).as("as given").isEmpty();

        final Analyses after = fakes.analyses();
        after.resultGiven(id, "porelo", result);
        assertThat(after.view(id).agents().get(1).refused())
                .as("after a restart nobody knows what the agents were given")
                .isEmpty();
    }

    // Harm: an old open question that holds a date can never be answered, or a date the person
    // types is taken because of it.
    @Test
    void theWordsCopiedFromTheIssueAreNotJudgedWithTheAnswer() {
        fakes.board.text("- Until 2026-12-24 only?");
        final String id = fakes.started(analyses);
        final String question =
                Fakes.openQuestion(
                        "q1", "Until 2026-12-24 only? Or longer?", "Until 2026-12-24 only?");
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", question));
        final List<String> judged = new java.util.ArrayList<>();

        analyses.answerQuestions(
                id,
                List.of(
                        new QuestionAnswer(
                                Fakes.key(analyses, id, "porelo/q1"),
                                "a",
                                "Until 2026-12-24 only?")),
                (key, decision) -> judged.add(decision));

        assertThat(judged)
                .as("the person's own words are judged whole")
                .containsExactly("\u2026 Or longer? A: First.; Until 2026-12-24 only?");
    }

    /** Answers the only open question of the lane porelo, which it gives with its analyses. */
    private void answered(final String id, final String question) {
        analyses.resultGiven(
                id, "porelo", Fakes.result(1, "ASKING", question, Fakes.analysesOf("porelo")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
    }

    /** The texts of issues every save wrote. */
    private List<IssueWrites.Write.Text> texts() {
        return fakes.writes.saves.stream()
                .flatMap(List::stream)
                .filter(IssueWrites.Write.Text.class::isInstance)
                .map(IssueWrites.Write.Text.class::cast)
                .toList();
    }

    // Harm: the person's answer lands on a point that reads otherwise than what they were shown.
    @Test
    void aPointThatChangedHasANewKeyAndTheOldOneIsUnknown() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final String before = Fakes.key(analyses, id, "porelo/a11");
        final String same = Fakes.key(analyses, id, "porelo/a13");
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1, "DONE", Fakes.analysesOf("porelo").replaceFirst("Do it.", "Do more.")));

        assertThatThrownBy(() -> analyses.answer(id, before, new Answer.Accept()))
                .satisfies(
                        thrown ->
                                assertThat(code(thrown))
                                        .isEqualTo(AnalysisRefusal.Code.UNKNOWN_POINT));
        assertThat(Fakes.key(analyses, id, "porelo/a13")).as("an unchanged one").isEqualTo(same);
        assertThat(Fakes.key(fakes.analyses(), id, "porelo/a13"))
                .as("also after a restart")
                .isEqualTo(same);
    }

    // Harm: the acceptance drops what the person had not decided, or writes a point they were
    // never shown.
    @Test
    void anAcceptanceTakesTheUndecidedPointsAlongAndNoneItDoesNotName() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.answer(id, Fakes.key(analyses, id, "porelo/a13"), new Answer.Reject("No."));
        final List<String> shown = Fakes.undecided(analyses, id);
        final int revision = analyses.view(id).revision();
        analyses.resultGiven(
                id,
                "Architect",
                Fakes.result(
                        1,
                        "DONE",
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo-frontend#12\",\"size\":\"M\",\"text\":\"t\"}]"));

        assertThat(refused(() -> analyses.accept(id, shown, List.of())))
                .as("a point came in between")
                .containsExactly("1 undecided point is not named by the acceptance.");
        assertThat(refused(() -> analyses.accept(id, List.of(), List.of())))
                .containsExactly("3 undecided points are not named by the acceptance.");
        assertThat(fakes.writes.done).as("nothing written").isEmpty();

        final List<String> now = Fakes.undecided(analyses, id);
        analyses.answer(id, Fakes.key(analyses, id, "porelo/a11"), new Answer.Discuss());
        analyses.accept(id, now, List.of());

        assertThat(fakes.writes.done)
                .as("each undecided point, the rejected one not")
                .containsExactlyInAnyOrder(
                        "analysis o/porelo-frontend#12 M 90", "analysis o/porelo#11 M 90");
        assertThat(analyses.view(id).points())
                .extracting(AnalysisView.PointView::standing)
                .containsExactly(
                        Standing.ACCEPTED, Standing.ACCEPTED, Standing.REJECTED, Standing.ACCEPTED);
        assertThat(analyses.view(id).revision()).as("no new revision").isEqualTo(revision);
        assertThat(analyses.kept(id)).as("the rejected one's issue").containsExactly("o/porelo#13");
        assertThat(fakes.analyses().kept(id)).as("after a restart").containsExactly("o/porelo#13");
    }

    // Harm: a yes counts for a point the person has decided otherwise since.
    @Test
    void aNamedPointThatIsUndecidedNoMoreRefusesTheAcceptance() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final List<String> shown = Fakes.undecided(analyses, id);
        analyses.answer(id, Fakes.key(analyses, id, "porelo/a13"), new Answer.Reject("No."));

        assertThat(refused(() -> analyses.accept(id, shown, List.of())))
                .containsExactly("1 point the acceptance names is no undecided one any more.");
        assertThat(fakes.writes.done).as("nothing written").isEmpty();
    }

    private static final String BLOCKERS =
            "\"proposals\":[{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\",\"issue\":\"o/porelo#13\",\"blocker\":\"o/porelo#11\",\"text\":\"t\"},"
                    + "{\"id\":\"b2\",\"kind\":\"BLOCKER_REMOVED\",\"issue\":\"o/porelo#11\",\"blocker\":\"o/porelo-frontend#12\",\"text\":\"t\"}]";

    // Harm: a proposal the board cannot take is found out only after half of the acceptance is
    // written.
    @Test
    void aProposalThatCannotBeAppliedLeavesTheBoardUntouchedAndIsNamed() {
        final Fakes.Order order = new Fakes.Order();
        order.blockers.put("o/porelo#11", List.of("o/porelo#13"));
        final String id =
                analyses.make(new Scope(List.of("o/p#1"), order), new Seen(Map.of()), true).id();
        analyses.start(id);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", BLOCKERS));
        fakes.writes.unfitPoint = "Architect/b1";

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id))).containsExactly("Architect/b1");

        assertThat(fakes.writes.done).as("nothing written").isEmpty();
        assertThat(analyses.view(id).points())
                .extracting(AnalysisView.PointView::standing)
                .as("no point accepted")
                .containsOnly(Standing.OPEN);
        final IssueWrites.Whole judged = fakes.writes.checked.getFirst();
        assertThat(judged.changes())
                .extracting(IssueWrites.Change::point)
                .as("the blocker taken out first")
                .containsExactly("Architect/b2", "Architect/b1");
        assertThat(judged.blockers()).as("beside the draft's").isEqualTo(order.blockers);
        assertThat(judged.issues()).as("with the plans").hasSize(3);

        analyses.answer(id, Fakes.key(analyses, id, "Architect/b1"), new Answer.Reject("Circle."));
        Fakes.acceptWhole(analyses, id);
        assertThat(fakes.writes.done)
                .as("written without it")
                .contains("blocker- o/porelo#11 o/porelo-frontend#12")
                .doesNotContain("blocker+ o/porelo#13 o/porelo#11");
    }

    // Harm: two accepted points overwrite each other, and the board holds what one of them did
    // not say.
    @Test
    void twoPointsThatSetDifferentValuesForOneIssueAreBothNamedAndNothingIsWritten() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "Architect",
                Fakes.result(
                        1,
                        "DONE",
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"},"
                                + "{\"id\":\"e1\",\"kind\":\"ESTIMATE\",\"issue\":\"o/porelo#13\",\"estimate\":90,\"text\":\"t\"}]"));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .as("the sizes, not the equal estimates")
                .containsExactly(
                        "o/porelo#11: its size is set to M by porelo and to L by Architect. Reject"
                                + " one of them, then accept the analysis again.");
        assertThat(fakes.writes.done).as("nothing written").isEmpty();
    }

    // Harm: two agents' different plans for one issue are accepted and one is lost unseen.
    @Test
    void twoDifferentPlansOfOneIssueAreBothNamed() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "Architect",
                Fakes.result(
                        1,
                        "DONE",
                        Fakes.analysisOf("x", "o/porelo#11").replace("Do it.", "Do other.")));

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .containsExactly(
                        "o/porelo#11: porelo and Architect give different analyses of it. Reject"
                                + " one of them, then accept the analysis again.");
    }

    // Harm: the page shows points as accepted that a failing write may leave undone.
    @Test
    void whileAnAcceptanceWritesTheAnalysisReadsAsItStoodBefore() throws Exception {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final AnalysisView before = analyses.view(id);
        fakes.writes.hold();
        final CompletableFuture<Void> accept =
                CompletableFuture.runAsync(() -> Fakes.acceptWhole(analyses, id));
        try {
            assertThat(fakes.writes.entered.await(10, TimeUnit.SECONDS)).as("it writes").isTrue();
            assertThat(analyses.view(id).standing()).isEqualTo(AnalysisStanding.RUNNING);
            assertThat(analyses.view(id).at(null, null)).isEqualTo(before.at(null, null));
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).succeedsWithin(Duration.ofSeconds(10));
        assertThat(analyses.view(id).points())
                .extracting(AnalysisView.PointView::standing)
                .as("accepted once it stands")
                .containsOnly(Standing.ACCEPTED);
    }

    // Harm: an acceptance that failed on its way files an issue again at the next try.
    @Test
    void anAcceptanceThatFailedMidwayAppliesNothingTwice() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", Fakes.newIssue("n1")));
        fakes.writes.failing = "analysis";
        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id))
                .isInstanceOf(AnalysisRefusal.class);
        fakes.writes.failing = null;

        final Analyses restarted = fakes.analyses();
        Fakes.acceptWhole(restarted, id);

        assertThat(fakes.writes.done)
                .filteredOn(line -> line.startsWith("file"))
                .as("filed once")
                .hasSize(1);
        assertThat(restarted.view(id).revision()).as("and formed no revision").isEqualTo(1);
    }

    // -- One save, and what is left of one that did not go through --

    /** Every agent's finished result, and a new issue proposed beside. */
    private String withANewIssue() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", Fakes.newIssue("n1")));
        return id;
    }

    /** What the last save wrote, by the issue or the point. */
    private List<String> lastSaved() {
        return fakes.writes.saves.getLast().stream()
                .map(
                        write ->
                                switch (write) {
                                    case IssueWrites.Write.Text text -> "text " + text.issue();
                                    case IssueWrites.Write.Sizes sizes -> "sizes " + sizes.issue();
                                    case IssueWrites.Write.Blockers each ->
                                            "blockers " + each.issue();
                                    case IssueWrites.Write.NewIssue made -> "new " + made.point();
                                })
                .toList();
    }

    // Harm: an acceptance of several issues waits for two saves of each, one after another.
    @Test
    void anAcceptanceWritesAllItsPointsAsOneSave() {
        final String id = withANewIssue();

        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.saves).as("one save").hasSize(1);
        assertThat(lastSaved())
                .as("the new issue, and the text and the sizes of each issue")
                .hasSize(7)
                .startsWith("new Architect/n1");
    }

    // Harm: one issue the tracker refuses undoes the others, moves issues or stops the agents, or
    // the next try writes everything again and makes the new issue twice.
    @Test
    void aRefusedIssueKeepsTheOthersAndTheNextTryWritesThatOneAlone() {
        final String id = withANewIssue();
        fakes.writes.to = "Ready";
        fakes.writes.refusing = "o/porelo#13";

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .as("the issue, its parts and why, then what stands")
                .containsExactly(
                        "o/porelo#13: its text is not saved: The tracker refused it.",
                        "o/porelo#13: its size and estimate are not saved: The tracker refused it.",
                        "Written already: o/porelo#101, o/porelo-frontend#12, o/porelo#11.");
        assertThat(analyses.view(id).points())
                .extracting(point -> Fakes.plain(point.key()), AnalysisView.PointView::standing)
                .containsExactlyInAnyOrder(
                        tuple("porelo/a11", Standing.ACCEPTED),
                        tuple("porelo/a13", Standing.OPEN),
                        tuple("Frontend/a12", Standing.ACCEPTED),
                        tuple("Architect/n1", Standing.ACCEPTED));
        assertThat(analyses.view(id).state()).isEqualTo(AnalysisView.State.RUNNING);
        assertThat(fakes.writes.moved).as("no issue moves").isEmpty();
        assertThat(fakes.agents.stopped).as("the agents run on").isEmpty();

        fakes.writes.refusing = null;
        final Analyses restarted = fakes.analyses();
        Fakes.acceptWhole(restarted, id);

        assertThat(lastSaved())
                .as("the missing issue alone")
                .containsExactly("text o/porelo#13", "sizes o/porelo#13");
        assertThat(restarted.accepted(id)).isTrue();
    }

    // Harm: after a stop in the middle of an acceptance the next one makes the new issue again, or
    // writes over what stands.
    @Test
    void anAcceptanceAStopCutOffIsFinishedByTheNextTryWithWhatIsMissing() {
        final String id = withANewIssue();
        final List<String> named = Fakes.undecided(analyses, id);
        fakes.writes.cutOff = true;
        assertThatThrownBy(() -> analyses.accept(id, named, List.of()))
                .hasMessage("the planner stopped");
        fakes.writes.cutOff = false;
        final String lost = fakes.writes.saves.getFirst().getLast().id();
        fakes.writes.found.remove(lost);

        final Analyses restarted = fakes.analyses();
        restarted.accept(id, named, List.of());

        assertThat(restarted.accepted(id)).as("accepted by the same yes").isTrue();
        assertThat(fakes.writes.saves).hasSize(2);
        assertThat(lastSaved()).as("only what was not there").hasSize(1);
        assertThat(fakes.writes.done)
                .filteredOn(line -> line.startsWith("file"))
                .as("filed once")
                .hasSize(1);
        assertThat(restarted.view(id).points())
                .filteredOn(point -> Fakes.plain(point.key()).equals("Architect/n1"))
                .extracting(AnalysisView.PointView::filed)
                .containsExactly("o/porelo#101");
    }

    // Harm: a new issue nobody can tell of is made a second time, or its point is rejected while
    // the tracker may hold it.
    @Test
    void whileNobodyCanTellWhatASaveDidTheAcceptanceStaysOpenAndSaysSo() {
        final String id = withANewIssue();
        fakes.writes.cutOff = true;
        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id)).isNotNull();
        fakes.writes.cutOff = false;
        fakes.writes.found.clear();
        fakes.writes.unseen = IssueWrites.Fate.UNKNOWN;

        assertThat(refused(() -> Fakes.acceptWhole(analyses, id)))
                .contains(
                        "New issue \"Split\" in o/p#1: nobody can tell yet whether the tracker saved"
                                + " it");
        assertThat(
                        code(
                                org.assertj.core.api.Assertions.catchThrowable(
                                        () ->
                                                analyses.answer(
                                                        id,
                                                        Fakes.key(analyses, id, "Architect/n1"),
                                                        new Answer.Reject("No.")))))
                .isEqualTo(AnalysisRefusal.Code.NOT_ACCEPTABLE);
        assertThat(fakes.writes.saves).as("nothing sent again").hasSize(1);
    }

    // Harm: a point a stop left without an answer stays open though the tracker holds it, until
    // the person accepts again.
    @Test
    void aPollTakesWhatACutOffAcceptAllWroteAndFormsItsRevision() {
        final String id = withANewIssue();
        fakes.writes.cutOff = true;
        assertThatThrownBy(() -> analyses.acceptAll(id)).hasMessage("the planner stopped");
        fakes.writes.cutOff = false;

        final Analyses restarted = fakes.analyses();
        restarted.poll(id);

        assertThat(restarted.view(id).changes())
                .extracting(AnalysisView.Change::line)
                .containsExactly("New issue o/porelo#101 \"Split\" in o/p#1, S, 30 min");
        assertThat(fakes.writes.saves).as("nothing sent again").hasSize(1);
    }

    // Harm: accept-all writes point after point and tells every agent of each, or writes a part of
    // points that cannot stand together.
    @Test
    void acceptAllJudgesItsPointsTogetherAndWritesThemAsOneSaveAndOneRevision() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":["
                                + "{\"id\":\"s1\",\"kind\":\"SIZE\",\"issue\":\"o/porelo#11\","
                                + "\"size\":\"L\",\"text\":\"t\"},"
                                + "{\"id\":\"e1\",\"kind\":\"ESTIMATE\",\"issue\":\"o/porelo#11\","
                                + "\"estimate\":240,\"text\":\"t\"},"
                                + "{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\","
                                + "\"issue\":\"o/porelo#13\",\"blocker\":\"o/porelo#11\","
                                + "\"text\":\"t\"}]"));
        fakes.writes.unfitPoint = "porelo/b1";
        assertThat(refused(() -> analyses.acceptAll(id))).containsExactly("porelo/b1");
        assertThat(fakes.writes.saves).as("nothing written").isEmpty();
        fakes.writes.unfitPoint = null;

        analyses.acceptAll(id);

        assertThat(fakes.writes.saves).as("one save").hasSize(1);
        assertThat(lastSaved()).containsExactly("sizes o/porelo#11", "blockers o/porelo#13");
        assertThat(analyses.view(id).revision()).as("one revision").isEqualTo(2);
        assertThat(fakes.agents.told).as("one notice to each agent").hasSize(3);
    }

    // Harm: accept-all takes a plan the board cannot take, and only the acceptance refuses it.
    @Test
    void acceptAllRefusesAPlanTheBoardCannotTakeAndWritesOnlyTheProposals() {
        final String id = withANewIssue();
        fakes.writes.unfit = "o/porelo#11";

        assertThat(refused(() -> analyses.acceptAll(id))).containsExactly("o/porelo#11");
        assertThat(fakes.writes.saves).as("nothing written").isEmpty();
        assertThat(analyses.view(id).points())
                .extracting(AnalysisView.PointView::standing)
                .as("no point accepted")
                .containsOnly(Standing.OPEN);

        fakes.writes.unfit = null;
        analyses.acceptAll(id);

        assertThat(lastSaved()).as("no plan").containsExactly("new Architect/n1");
    }

    // Harm: the planner stops after the changes stand and before their revision, so the agents
    // work on the old state and nobody ever tells them.
    @Test
    void aRevisionThatOnlyAnswersNameIsFormedAndToldOnceAtTheRestart() {
        final String id = fakes.started(analyses);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "RUNNING",
                        "\"proposals\":["
                                + "{\"id\":\"b1\",\"kind\":\"BLOCKER_ADDED\","
                                + "\"issue\":\"o/porelo#13\",\"blocker\":\"o/porelo#11\","
                                + "\"text\":\"t\"},"
                                + "{\"id\":\"e1\",\"kind\":\"ESTIMATE\",\"issue\":\"o/porelo#11\","
                                + "\"estimate\":240,\"text\":\"t\"}]"));
        fakes.journal.failingKind = Event.Revised.class;
        assertThatThrownBy(() -> analyses.acceptAll(id)).isNotNull();
        fakes.journal.failingKind = null;
        assertThat(fakes.agents.told).as("nobody told before the stop").isEmpty();

        final Analyses restarted = fakes.analyses();
        restarted.resume();

        assertThat(restarted.view(id).revision()).as("its revision formed").isEqualTo(2);
        assertThat(restarted.view(id).changes())
                .extracting(AnalysisView.Change::line)
                .as("the lines as the answers changed them")
                .containsExactly(
                        "o/porelo#13 waits on o/porelo#11", "o/porelo#11: estimate 120 -> 240 min");
        assertThat(fakes.agents.told).as("one notice to each agent").hasSize(3);

        restarted.resume();
        fakes.analyses().resume();

        assertThat(fakes.agents.told).as("not told again").hasSize(3);
        assertThat(fakes.analyses().view(id).revision()).isEqualTo(2);
    }

    // Harm: a slow tracker read keeps every analysis from being read, since a poll and an
    // acceptance asked at once what became of a save and the second asks again under the lock.
    @Test
    void whatIsAskedAnewAfterAnotherCallSettledAPartIsAskedWhileNothingIsHeld() {
        final String id = withANewIssue();
        fakes.writes.cutOff = true;
        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id)).isNotNull();
        fakes.writes.cutOff = false;
        fakes.writes.found.remove(fakes.writes.saves.getLast().getLast().id());
        fakes.writes.unseen = IssueWrites.Fate.UNKNOWN;
        final Analyses restarted = fakes.analyses();
        final List<Boolean> held = new java.util.ArrayList<>();
        fakes.writes.atSettled =
                () -> {
                    held.add(Thread.holdsLock(restarted));
                    if (held.size() == 1) {
                        // The acceptance comes back first, with a part still open.
                        assertThat(refused(() -> Fakes.acceptWhole(restarted, id))).isNotEmpty();
                    }
                };

        restarted.poll(id);

        assertThat(held)
                .as("the poll, the acceptance and the poll once more, none holding the analyses")
                .containsExactly(false, false, false);
    }

    // Harm: the page says that 0 points are saved while the text of every issue is written.
    @Test
    void theSaveStepCountsTheAcceptedAnalysesItWritesAndNoFinding() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(id, "Architect", Fakes.result(1, "DONE", Fakes.finding("f1", false)));
        analyses.view(id).points().stream()
                .filter(point -> !Fakes.plain(point.key()).equals("Architect/f1"))
                .forEach(point -> analyses.answer(id, point.key(), new Answer.Accept()));
        fakes.writes.to = "Ready";
        final List<AnalysisView.Step> seen = new java.util.ArrayList<>();
        fakes.writes.onMove =
                () ->
                        seen.addAll(
                                java.util.Objects.requireNonNull(analyses.view(id).accepting())
                                        .steps());

        Fakes.acceptWhole(analyses, id);

        assertThat(seen)
                .filteredOn(step -> step.name() == AnalysisView.StepName.SAVE)
                .containsExactly(new AnalysisView.Step(AnalysisView.StepName.SAVE, 3, 3, 0, null));
    }

    // Harm: the page says that the agents have ended while the task of one still runs and uses
    // tokens, or is never told that the last one was stopped.
    @Test
    void anAgentOfAnAcceptedAnalysisHasEndedOnlyOnceItsTaskWasStopped() {
        final String id = withANewIssue();
        endedOnlyOnceStopped(id, () -> Fakes.acceptWhole(analyses, id));
    }

    // Harm: the page of an analysis that was ended says so of an agent that still runs.
    @Test
    void anAgentOfAnEndedAnalysisHasEndedOnlyOnceItsTaskWasStopped() {
        final String id = withANewIssue();
        endedOnlyOnceStopped(id, () -> analyses.end(id));
    }

    private void endedOnlyOnceStopped(final String id, final Runnable closing) {
        final AnalysisView.AgentView first = analyses.view(id).agents().getFirst();
        fakes.agents.failing.add(java.util.Objects.requireNonNull(first.task()).name());
        closing.run();

        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::live)
                .as("the one whose stop failed as it was, the others ended")
                .containsExactly(first.live(), AnalysisView.Live.ENDED, AnalysisView.Live.ENDED);
        assertThat(fakes.analyses().view(id).agents().getFirst().live())
                .as("also after a restart")
                .isEqualTo(first.live());

        fakes.agents.failing.clear();
        fakes.changed.clear();
        analyses.poll(id);

        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::live)
                .as("all ended")
                .containsOnly(AnalysisView.Live.ENDED);
        assertThat(fakes.changed).as("the change told").containsExactly(id);
    }

    // Harm: the issues move or the agents stop before all is written and journaled, so a stop
    // between them loses the acceptance; or the page cannot say where it is.
    @Test
    void anAcceptanceSavesThenMovesThenStopsAndTellsEachStep() {
        final String id = withANewIssue();
        fakes.writes.to = "Ready";
        final List<Object> seen = new java.util.ArrayList<>();
        fakes.writes.onMove =
                () -> {
                    seen.add(analyses.view(id).accepting());
                    seen.add(fakes.journal.events(id).getLast().getClass());
                    seen.add(fakes.agents.stopped.size());
                };

        Fakes.acceptWhole(analyses, id);

        assertThat(seen)
                .as("at the move: its step, the acceptance journaled, no agent stopped")
                .containsExactly(
                        new AnalysisView.Accepting(
                                List.of(
                                        new AnalysisView.Step(AnalysisView.StepName.CHECK),
                                        new AnalysisView.Step(
                                                AnalysisView.StepName.SAVE, 4, 3, 1, null),
                                        new AnalysisView.Step(
                                                AnalysisView.StepName.MOVE, null, 3, null, "Ready"),
                                        new AnalysisView.Step(AnalysisView.StepName.STOP)),
                                AnalysisView.StepName.MOVE),
                        Event.Accepted.class,
                        0);
        assertThat(fakes.agents.stopped).hasSize(3);
        assertThat(analyses.view(id).accepting()).as("over").isNull();
        assertThat(analyses.view(id).movesTo()).isEqualTo("Ready");
        assertThat(fakes.analyses().view(id).movesTo())
                .as("also after a restart")
                .isEqualTo("Ready");
    }

    // Harm: a stop after the acceptance is journaled leaves its agents running for good.
    @Test
    void aPollStopsTheAgentsAStopLeftRunningAfterTheAcceptance() {
        final String id = withANewIssue();
        fakes.writes.onMove =
                () -> {
                    throw new IllegalStateException("the planner stopped");
                };
        assertThatThrownBy(() -> Fakes.acceptWhole(analyses, id)).isNotNull();
        assertThat(fakes.agents.stopped).isEmpty();

        final Analyses restarted = fakes.analyses();
        assertThat(restarted.accepted(id)).isTrue();
        restarted.poll(id);

        assertThat(fakes.agents.stopped).hasSize(3);
    }

    // Harm: a draft deleted while its analysis was being accepted leaves its agents running when
    // the planner stopped before the acceptance went through.
    @Test
    void anEndAskedDuringAnAcceptanceAStopCutOffIsMadeUpAfterTheRestart() throws Exception {
        final String id = acceptable();
        fakes.writes.cutOff = true;
        final CompletableFuture<Void> accept = acceptHeldAtItsWrite(id);
        final List<Event> atTheStop;
        try {
            assertThat(beside(() -> analyses.end(id))).isNull();
            atTheStop = fakes.journal.events(id);
        } finally {
            fakes.writes.free();
        }
        assertThat(accept).failsWithin(Duration.ofSeconds(10));
        fakes.journal.events.put(id, new java.util.ArrayList<>(atTheStop));
        fakes.agents.stopped.clear();

        final Analyses restarted = fakes.analyses();
        restarted.poll(id);

        assertThat(restarted.view(id).state()).isEqualTo(AnalysisView.State.ENDED);
        assertThat(fakes.agents.stopped).as("each agent").hasSize(3);
    }

    // Harm: two points accepted right after each other are written side by side, or the second is
    // refused though the person did nothing wrong.
    @Test
    void anAnswerThatComesWhileAPointIsWrittenWaitsForIt() throws Exception {
        final String id = withANewIssue();
        fakes.writes.hold();
        final String proposal = Fakes.key(analyses, id, "Architect/n1");
        final String analysis = Fakes.key(analyses, id, "porelo/a11");
        final CompletableFuture<Void> first =
                CompletableFuture.runAsync(
                        () -> analyses.answer(id, proposal, new Answer.Accept()));
        assertThat(fakes.writes.entered.await(10, TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<Void> second =
                CompletableFuture.runAsync(
                        () -> analyses.answer(id, analysis, new Answer.Accept()));
        try {
            assertThat(CompletableFuture.supplyAsync(() -> analyses.view(id).accepting()))
                    .as("read meanwhile, and no acceptance")
                    .succeedsWithin(Duration.ofSeconds(5))
                    .isNull();
            assertThat(second).isNotDone();
        } finally {
            fakes.writes.free();
        }
        assertThat(first).succeedsWithin(Duration.ofSeconds(10));
        assertThat(second).succeedsWithin(Duration.ofSeconds(10));
    }

    private static final String CORE = "o/porelo#11";

    /** The keys of what accepting now would write over. */
    private List<String> changed(final String id) {
        return analyses.differences(id).stream().map(IssueWrites.Difference::key).toList();
    }

    // Harm: the person's estimate is gone and nobody said so, or a yes counts for a value the
    // person was not shown.
    @Test
    void aChangedEstimateIsNamedWithBothValuesAndWrittenOverOnlyAfterTheYes() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final List<String> undecided = Fakes.undecided(analyses, id);
        assertThat(changed(id)).as("nothing changed").isEmpty();
        fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.ESTIMATE, "45"));
        final List<String> shown = changed(id);

        assertThatThrownBy(() -> analyses.accept(id, undecided, List.of()))
                .hasMessage(
                        "Not accepted, and nothing was saved: 1 issue was changed since the"
                                + " analysis began.")
                .satisfies(
                        thrown ->
                                assertThat(((AnalysisRefusal) thrown).reasons())
                                        .containsExactly(
                                                "o/porelo#11: estimate 45 min, the analysis writes"
                                                        + " 90 min"));
        fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.ESTIMATE, "46"));
        assertThatThrownBy(() -> analyses.accept(id, undecided, shown))
                .as("the yes to another value")
                .isInstanceOf(AnalysisRefusal.class);
        assertThat(fakes.writes.saves).as("nothing sent").isEmpty();

        analyses.accept(id, undecided, changed(id));

        assertThat(analyses.accepted(id)).isTrue();
        assertThat(fakes.writes.done).contains("analysis o/porelo#11 M 90");
        assertThat(changed(id)).as("none once accepted").isEmpty();
    }

    // Harm: a change that comes after the comparison and before the save is written over, or the
    // person reads that something was saved.
    @Test
    void aChangeInTheSavesOwnTurnRefusesItWithNothingSavedAndNoPointAccepted() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        final List<String> undecided = Fakes.undecided(analyses, id);
        fakes.writes.atTurn =
                () -> fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.PLAN, "Mine."));

        for (int time = 0; time < 2; time++) {
            assertThatThrownBy(() -> analyses.accept(id, undecided, List.of()))
                    .hasMessage(
                            "Not accepted, and nothing was saved: 1 issue was changed since the"
                                    + " analysis began.")
                    .satisfies(
                            thrown ->
                                    assertThat(((AnalysisRefusal) thrown).reasons())
                                            .containsExactly("o/porelo#11: its plan"));
        }

        assertThat(fakes.writes.done).isEmpty();
        assertThat(Fakes.undecided(analyses, id)).as("still to decide").isEqualTo(undecided);
        assertThat(fakes.analyses().view(id)).as("a restart reads it").isEqualTo(analyses.view(id));
        analyses.accept(id, undecided, changed(id));
        assertThat(analyses.accepted(id)).isTrue();
    }

    // Harm: the analysis reads as accepted, though the issue lacks what the person accepted.
    @Test
    void aValueSetBackToItsStartAfterAFirstTryIsWrittenAgain() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        fakes.writes.refusing = "o/porelo#13";
        assertThat(refused(() -> Fakes.acceptWhole(analyses, id))).isNotEmpty();
        fakes.writes.refusing = null;
        assertThat(fakes.writes.done).as("the first try").contains("analysis o/porelo#11 M 90");
        final Story.Issue began =
                analyses.view(id).stories().stream()
                        .flatMap(story -> story.issues().stream())
                        .filter(issue -> issue.id().equals(CORE))
                        .findFirst()
                        .orElseThrow();
        fakes.writes.now.put(
                CORE, Map.of(IssueWrites.Part.ESTIMATE, String.valueOf(began.estimate())));
        fakes.writes.saves.clear();

        Fakes.acceptWhole(analyses, id);

        assertThat(fakes.writes.saves.stream().flatMap(List::stream))
                .anyMatch(
                        write ->
                                write instanceof IssueWrites.Write.Sizes sizes
                                        && sizes.issue().equals(CORE));
    }

    // Harm: the person is asked about what the acceptance wrote itself, or a change made after it
    // stays although the person said yes to write over it.
    @Test
    void whatAnEarlierTryWroteIsNoChangeAndAChangeOfThatIsWrittenOverAfterTheYes() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        fakes.writes.failing = "size";
        assertThat(refused(() -> Fakes.acceptWhole(analyses, id))).isNotEmpty();
        fakes.writes.failing = null;
        fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.PLAN, "Do it."));
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(1, "DONE", Fakes.analysesOf("porelo").replace("Do it.", "Do that.")));

        assertThat(changed(id)).as("its own save").isEmpty();
        assertThat(fakes.analyses().differences(id)).as("also after a restart").isEmpty();

        fakes.allGive(analyses, id, 1);
        fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.PLAN, "Mine."));
        final List<String> undecided = Fakes.undecided(analyses, id);
        assertThatThrownBy(() -> analyses.accept(id, undecided, List.of()))
                .hasMessage(
                        "Not accepted: 1 issue was changed since the analysis began. What was saved"
                                + " before stands.");
        fakes.writes.saves.clear();
        analyses.accept(id, undecided, changed(id));

        assertThat(fakes.writes.saves.getFirst())
                .as("the text again, though the same was written before")
                .anyMatch(
                        write ->
                                write instanceof IssueWrites.Write.Text text
                                        && text.issue().equals(CORE));
    }

    // Harm: a proposal writes over the size a person set, since the issue's analysis is rejected.
    @Test
    void aSizeAProposalAloneWritesIsComparedToo() {
        final String id = fakes.started(analyses);
        fakes.allGive(analyses, id, 1);
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        Fakes.analysesOf("porelo"),
                        "\"proposals\":[{\"id\":\"s1\",\"kind\":\"SIZE\","
                                + "\"issue\":\"o/porelo#11\",\"size\":\"L\",\"text\":\"t\"}]"));
        analyses.answer(id, Fakes.key(analyses, id, "porelo/a11"), new Answer.Reject("Not this."));
        fakes.writes.now.put(CORE, Map.of(IssueWrites.Part.SIZE, "S"));
        final List<String> undecided = Fakes.undecided(analyses, id);

        assertThatThrownBy(() -> analyses.accept(id, undecided, List.of()))
                .satisfies(
                        thrown ->
                                assertThat(((AnalysisRefusal) thrown).reasons())
                                        .containsExactly(
                                                "o/porelo#11: size S, the analysis writes L"));

        analyses.accept(id, undecided, changed(id));
        assertThat(fakes.writes.done).contains("size o/porelo#11 L");
    }
}
