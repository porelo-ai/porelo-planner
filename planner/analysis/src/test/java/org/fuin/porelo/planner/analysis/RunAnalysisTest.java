package org.fuin.porelo.planner.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The analysis of a story's run: its proposal, the person's choices, its start and standing. */
@Timeout(60)
class RunAnalysisTest {

    private static final String STORY = "o/p#1";

    private static final List<String> TWO = List.of("o/porelo#11", "o/porelo-frontend#12");

    private final Fakes fakes = new Fakes();

    private final Analyses analyses = fakes.analyses();

    private static Choices.Choice choice(
            final String name,
            final String agent,
            final String model,
            final @Nullable String effort) {
        return new Choices.Choice(name, agent, model, effort);
    }

    /** A choice for each agent, none the proposal's own model. */
    private static Choices choices() {
        return new Choices(
                List.of(
                        choice("Architect", "codex", "small", "low"),
                        choice("porelo", "claude", "sonnet", null),
                        choice("Frontend", "claude", "haiku", "high")),
                5,
                1_000L);
    }

    private String made(final @Nullable Choices choices, final String comment) {
        final String id = analyses.checked(STORY, TWO, choices);
        return analyses.makeOfRun(id, STORY, TWO, choices, comment, true).id();
    }

    private void isRefused(
            final AnalysisRefusal.Code code,
            final org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        AnalysisRefusal.class,
                        refusal -> assertThat(refusal.code()).isEqualTo(code));
    }

    // Harm: the wizard shows other agents or bounds than those that run, or showing it leaves an
    // analysis nobody ordered.
    @Test
    void theProposalIsWhatTheAnalysisRunsWithAndMakesNothing() {
        final Proposed proposed = analyses.proposed(STORY, TWO);

        assertThat(proposed.agents())
                .extracting(Agent::name, Agent::repositories, Agent::model)
                .containsExactly(
                        tuple("Frontend", List.of("porelo-frontend"), "opus"),
                        tuple("porelo", List.of("porelo"), "opus"),
                        tuple("Architect", List.of("porelo", "porelo-frontend"), "large"));
        assertThat(analyses.ids()).as("nothing made").isEmpty();
        assertThat(fakes.journal.events).as("nothing journaled").isEmpty();

        final String id = made(null, "");
        analyses.start(id);

        assertThat(analyses.view(id).agents())
                .extracting(AnalysisView.AgentView::agent)
                .as("the agents proposed are the ones made")
                .isEqualTo(proposed.agents());
        assertThat(analyses.view(id).hours()).isEqualTo(proposed.hours());
        assertThat(analyses.view(id).bound()).isEqualTo(2 * proposed.tokensPerIssue());
    }

    // Harm: work and cost on a model the person did not choose, for longer than they allowed; and
    // Analyze again drops what they chose.
    @Test
    void whatThePersonChoseIsWhatRunsAlsoAfterAnalyzeAgainAndARestart() {
        final String id = made(choices(), "  Mind the old clients.  ");
        analyses.start(id);

        final Analyses restarted = fakes.analyses();
        restarted.again(id);

        assertThat(fakes.agents.starts).as("both starts").hasSize(6);
        for (final List<AgentTasks.Start> starts :
                List.of(fakes.agents.starts.subList(0, 3), fakes.agents.starts.subList(3, 6))) {
            assertThat(starts)
                    .extracting(AgentTasks.Start::agent)
                    .extracting(Agent::name, Agent::agent, Agent::model, Agent::effort)
                    .containsExactly(
                            tuple("Frontend", "claude", "haiku", "high"),
                            tuple("porelo", "claude", "sonnet", null),
                            tuple("Architect", "codex", "small", "low"));
            assertThat(starts)
                    .extracting(AgentTasks.Start::prompt)
                    .as("the comment in each first turn")
                    .allMatch(prompt -> prompt.endsWith("Mind the old clients."));
        }
        final AnalysisView view = restarted.view(id);
        assertThat(view.end()).isEqualTo(Fakes.START.plus(Duration.ofHours(5)));
        assertThat(view.bound()).as("two issues").isEqualTo(2_000L);
        assertThat(restarted.startHours(id)).as("what its release is asked for").isEqualTo(5);
    }

    // Harm: the person sets another agent program for all, and the analysis is refused or runs with
    // the work rules' own; or the program changes what the agent reads.
    @Test
    void aLaneAndAReviewerRunWithAnotherProgramTheProjectNames() {
        fakes.rules =
                new Rules(
                        fakes.rules.owners(),
                        fakes.rules.lane(),
                        fakes.rules.reviewers(),
                        null,
                        null,
                        List.of(
                                new Rules.Offer("claude", "opus"),
                                new Rules.Offer("codex", "large"),
                                new Rules.Offer("pi", "tiny")));
        final Proposed proposed = analyses.proposed(STORY, TWO);
        assertThat(proposed.offered(proposed.agents().getFirst()))
                .extracting(Rules.Offer::agent)
                .as("a lane's, its own first")
                .containsExactly("claude", "codex", "pi");
        assertThat(proposed.offered(proposed.agents().getLast()))
                .extracting(Rules.Offer::agent)
                .as("the reviewer's, its own first")
                .containsExactly("codex", "claude", "pi");

        final String id =
                made(
                        new Choices(
                                List.of(
                                        choice("Frontend", "pi", "tiny", null),
                                        choice("porelo", "codex", "typed", "high"),
                                        choice("Architect", "claude", "opus", "low")),
                                1,
                                1),
                        "");
        analyses.start(id);
        analyses.again(id);

        for (final int from : List.of(0, 3)) {
            assertThat(fakes.agents.starts.subList(from, from + 3))
                    .extracting(AgentTasks.Start::agent)
                    .extracting(
                            Agent::agent,
                            Agent::model,
                            Agent::effort,
                            Agent::role,
                            Agent::repositories)
                    .containsExactly(
                            tuple("pi", "tiny", null, "author", List.of("porelo-frontend")),
                            tuple("codex", "typed", "high", "author", List.of("porelo")),
                            tuple(
                                    "claude",
                                    "opus",
                                    "low",
                                    "reviewer",
                                    List.of("porelo", "porelo-frontend")));
        }
    }

    // Harm: a choice for an agent the analysis does not have is dropped silently, and the agent it
    // was meant for runs with other values.
    @Test
    void choicesThatDoNotFitTheProposalAreRefusedAndMakeNothing() {
        final List<Choices.Choice> all = choices().agents();
        isRefused(
                AnalysisRefusal.Code.AGENTS,
                () -> analyses.checked(STORY, TWO, new Choices(all.subList(0, 2), 1, 1)));
        isRefused(
                AnalysisRefusal.Code.AGENTS,
                () ->
                        analyses.checked(
                                STORY,
                                TWO,
                                new Choices(
                                        List.of(all.get(0), all.get(1), all.get(2), all.get(2)),
                                        1,
                                        1)));
        isRefused(
                AnalysisRefusal.Code.AGENTS,
                () ->
                        analyses.checked(
                                STORY,
                                TWO,
                                new Choices(
                                        List.of(
                                                all.get(0),
                                                all.get(1),
                                                all.get(2),
                                                choice("Nobody", "claude", "opus", null)),
                                        1,
                                        1)));
        isRefused(
                AnalysisRefusal.Code.NOT_OFFERED,
                () ->
                        analyses.checked(
                                STORY,
                                TWO,
                                new Choices(
                                        List.of(
                                                choice("Architect", "gemini", "opus", null),
                                                all.get(1),
                                                all.get(2)),
                                        1,
                                        1)));
        for (final Choices bounds :
                List.of(
                        new Choices(all, 0, 1),
                        new Choices(all, 169, 1),
                        new Choices(all, 1, 0),
                        new Choices(all, 1, Long.MAX_VALUE))) {
            isRefused(AnalysisRefusal.Code.BOUNDS, () -> analyses.checked(STORY, TWO, bounds));
        }

        assertThat(fakes.journal.events).as("nothing journaled").isEmpty();
    }

    // Harm: agents read, and cost, issues the person did not order; and accepting writes them.
    @Test
    void theAnalysisReadsTheIssuesOfItsRunAlone() {
        final String id = analyses.checked(STORY, List.of("o/porelo-frontend#12"), null);
        analyses.makeOfRun(id, STORY, List.of("o/porelo-frontend#12"), null, "", true);
        analyses.start(id);

        assertThat(analyses.proposed(STORY, List.of("o/porelo-frontend#12")).agents())
                .extracting(Agent::name)
                .as("no lane for the issue left out")
                .containsExactly("Frontend", "Architect");
        assertThat(analyses.view(id).stories().getFirst().issues())
                .extracting(Story.Issue::id)
                .containsExactly("o/porelo-frontend#12");
        assertThat(fakes.agents.starts)
                .extracting(start -> start.given().get("stories.md"))
                .allSatisfy(
                        text ->
                                assertThat(text)
                                        .contains("o/porelo-frontend#12")
                                        .doesNotContain("o/porelo#11", "o/porelo#13"));
    }

    // Harm: while one analysis's agents start, which takes a minute, no analysis can be read or
    // answered; and a second press starts every agent twice.
    @Test
    void aStartUnderWayHoldsNoReadAndNoOtherAnalysisAndExcludesASecond() throws Exception {
        final String other = fakes.started(analyses);
        final String id = made(null, "");
        fakes.agents.startsHeld = new CountDownLatch(1);
        final CompletableFuture<Map<String, Task>> start =
                CompletableFuture.supplyAsync(() -> analyses.start(id));
        assertThat(fakes.agents.starting.await(30, TimeUnit.SECONDS)).isTrue();

        final CompletableFuture<Void> beside =
                CompletableFuture.runAsync(
                        () -> {
                            assertThat(analyses.standing(id))
                                    .as("being started")
                                    .isEqualTo(AnalysisStanding.RUNNING);
                            analyses.resultGiven(
                                    other,
                                    "porelo",
                                    Fakes.result(1, "ASKING", Fakes.question("q1")));
                            isRefused(AnalysisRefusal.Code.STARTED, () -> analyses.start(id));
                        });
        beside.get(20, TimeUnit.SECONDS);
        fakes.agents.freeStarts();

        assertThat(start.get(30, TimeUnit.SECONDS)).as("the first start's tasks").hasSize(3);
        assertThat(fakes.agents.starts).as("three of the other, three of this").hasSize(6);
    }

    // Harm: Stop work during the start leaves the agents started after it running with nothing
    // that ever stops them.
    @Test
    void anEndDuringTheStartStopsWhatWasStartedAndStartsNoMore() throws Exception {
        final String id = made(null, "");
        fakes.agents.startsHeld = new CountDownLatch(1);
        final CompletableFuture<Map<String, Task>> start =
                CompletableFuture.supplyAsync(() -> analyses.start(id));
        assertThat(fakes.agents.starting.await(30, TimeUnit.SECONDS)).isTrue();

        analyses.end(id);
        assertThat(analyses.standing(id)).as("not over yet").isNotNull();
        final List<Event> atAStop = fakes.journal.events(id);
        fakes.agents.freeStarts();

        assertThatThrownBy(() -> start.get(30, TimeUnit.SECONDS))
                .hasCauseInstanceOf(AnalysisRefusal.class);
        assertThat(fakes.agents.starts).as("the one under way alone").hasSize(1);
        assertThat(fakes.agents.stopped).as("and it is stopped").hasSize(1);
        assertThat(analyses.standing(id)).as("ended").isNull();
        assertThat(analyses.accepted(id)).isFalse();

        fakes.journal.events.put(id, new java.util.ArrayList<>(atAStop));
        final Analyses restarted = fakes.analyses();
        restarted.poll(id);
        assertThat(restarted.standing(id)).as("ended also after a stop of the planner").isNull();
    }

    // Harm: the person is asked for something while the agents work, or never told that the
    // analysis waits for them.
    @Test
    void theStandingFollowsTheAnalysis() {
        final String id = made(null, "");
        assertThat(analyses.standing(id)).isEqualTo(AnalysisStanding.NOT_STARTED);
        analyses.start(id);
        assertThat(analyses.standing(id)).isEqualTo(AnalysisStanding.RUNNING);

        fakes.clock.now = Fakes.START.plus(Duration.ofMinutes(10));
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        1,
                        "DONE",
                        Fakes.analysisOf("a11", "o/porelo#11"),
                        Fakes.finding("f1", true)));
        assertThat(analyses.standing(id))
                .as("a finding blocks, but the others still work")
                .isEqualTo(AnalysisStanding.RUNNING);
        analyses.resultGiven(id, "Frontend", Fakes.result(1, "DONE", Fakes.analysesOf("Frontend")));
        analyses.resultGiven(
                id, "Architect", Fakes.result(1, "DONE", Fakes.analysesOf("Architect")));
        assertThat(analyses.standing(id))
                .as("nobody works and the finding waits for the person")
                .isEqualTo(AnalysisStanding.QUESTION);
        assertThat(analyses.open())
                .extracting(Open::id, Open::stories, Open::standing, Open::since, Open::ofRun)
                .containsExactly(
                        tuple(
                                id,
                                List.of(STORY),
                                AnalysisStanding.QUESTION,
                                Fakes.START.plus(Duration.ofMinutes(10)),
                                true));

        fakes.clock.now = Fakes.START.plus(Duration.ofHours(2));
        analyses.poll(id);
        assertThat(analyses.standing(id)).isEqualTo(AnalysisStanding.STOPPED);

        analyses.answer(id, Fakes.key(analyses, id, "porelo/f1"), new Answer.Reject("No."));
        assertThat(analyses.standing(id))
                .as("ready, though a bound stopped it")
                .isEqualTo(AnalysisStanding.READY);
        Fakes.acceptWhole(analyses, id);
        assertThat(analyses.standing(id)).as("accepted").isNull();
        assertThat(analyses.open()).isEmpty();
    }

    // Harm: a question waits for an answer nobody is asked for.
    @Test
    void anOpenQuestionAsksThePersonWhileOthersWork() {
        final String id = made(null, "");
        analyses.start(id);

        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));

        assertThat(analyses.standing(id)).isEqualTo(AnalysisStanding.QUESTION);
    }

    // Harm: an agent words an answered question anew, the acceptance waits for its answer, and
    // nothing tells the person that they are asked.
    @Test
    void anAnsweredQuestionThatReadsOtherwiseAsksThePersonAgain() {
        final String id = made(null, "");
        analyses.start(id);
        analyses.resultGiven(id, "porelo", Fakes.result(1, "ASKING", Fakes.question("q1")));
        analyses.answerQuestions(
                id,
                List.of(new QuestionAnswer(Fakes.key(analyses, id, "porelo/q1"), "a", null)),
                Fakes.ANY_DECISION);
        assertThat(analyses.standing(id)).as("answered").isEqualTo(AnalysisStanding.RUNNING);

        final int revision = analyses.view(id).revision();
        analyses.resultGiven(
                id,
                "porelo",
                Fakes.result(
                        revision, "ASKING", Fakes.question("q1").replace("Which?", "Which one?")));

        assertThat(analyses.standing(id)).isEqualTo(AnalysisStanding.QUESTION);
    }
}
