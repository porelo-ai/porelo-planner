package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Candidate;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Next;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a pass does with the offers a machine's Porelo cannot carry. */
class FunctionsNotOfferedTest {

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH));

    private final FakePoreloStarts starts = new FakePoreloStarts();
    private final FakeStartsHolds holds = new FakeStartsHolds();
    private final FakeOfferedFunctions functions = new FakeOfferedFunctions();
    private final List<Report> refused = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private final List<String> taken = new ArrayList<>();

    private final OfferStarts rule =
            new OfferStarts(
                    starts,
                    new FakeTaskLookup(),
                    refused::add,
                    "box",
                    new StockEnds(new FakeKeyStocks()),
                    holds,
                    // No wait at all, so what would ever ask the person asks at once.
                    new OfferStarts.KeyAsk(
                            Duration.ZERO,
                            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                            (project, offer, on) -> asked.add(offer)),
                    null,
                    new OfferTakes() {
                        @Override
                        public Take take(final String project, final String offer) {
                            taken.add(offer);
                            return new Take.Free();
                        }

                        @Override
                        public boolean sent(
                                final String project,
                                final String offer,
                                final @Nullable Instant releaseEnd) {
                            return true;
                        }

                        @Override
                        public boolean unsent(final String project, final String offer) {
                            return true;
                        }

                        @Override
                        public void owe(final String project, final String offer) {}
                    },
                    StartPlaces.NONE,
                    functions);

    private static Candidate candidate(
            final String key,
            final @Nullable String rerun,
            final @Nullable String plan,
            final List<WorkOrder.Given> given) {
        return new Candidate(
                new Offered(
                        key,
                        new WorkOrder.Task(
                                "repo",
                                List.of("repo#1"),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go",
                                List.of(),
                                "",
                                null,
                                null,
                                given,
                                java.util.Map.of())),
                rerun,
                "r1",
                false,
                null,
                plan);
    }

    private static Candidate plain(final String key) {
        return candidate(key, null, null, List.of());
    }

    private static StartResult lacking(final String... functions) {
        return new StartResult.Waiting(List.of(functions));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "TaskControl",
                "TaskReports",
                "TaskHistory",
                "TaskCertificates",
                "Projects",
                "Gate",
                "Machine"
            })
    void withoutAFunctionEveryRunNeedsNoOfferIsTakenAndItGoesOnOnceItIsOffered(
            final String function) {
        // Harm: an issue is taken on the board for a machine that cannot carry its work, and the
        // person is asked about a refusal that says nothing of the missing function.
        functions.lacks(function);

        assertThat(rule.pass("p", List.of(plain("k1"))))
                .as("the offer waits, so the pass comes back by itself")
                .isEqualTo(Next.AGAIN);

        assertThat(taken).as("nothing is taken on the board").isEmpty();
        assertThat(starts.script().calls()).as("no Start is sent").isEmpty();
        assertThat(rule.result("p", "k1"))
                .as("the offer says which function is missing")
                .isEqualTo(lacking(function));
        assertThat(refused).as("no refusal is told").isEmpty();
        assertThat(asked).as("nobody is asked").isEmpty();

        functions.lacks();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(plain("k1"))))
                .as("without a press it starts once the function is offered")
                .isEqualTo(Next.DONE);
        assertThat(taken).as("taken then").containsExactly("k1");
    }

    @Test
    void everyMissingFunctionIsNamedAtOnce() {
        // Harm: the person installs one part after the other, each time told of the next one.
        functions.lacks("Machine", "Gate");

        rule.pass("p", List.of(plain("k1")));

        assertThat(rule.result("p", "k1")).isEqualTo(lacking("Gate", "Machine"));
    }

    @Test
    void theChatAndTheFilesAreNeededOnlyByAStartThatNamesThem() {
        // Harm: a machine without chats or task files starts nothing at all, or a start that names
        // either is refused after its issue was taken.
        functions.lacks("Messaging", "TaskFiles");
        final List<WorkOrder.Given> files = List.of(new WorkOrder.Given("repo-1.md", "text"));

        rule.pass(
                "p",
                List.of(
                        candidate("chat", null, "a1", List.of()),
                        candidate("files", null, null, files),
                        candidate("both", null, "a1", files),
                        candidate("again", "task-0", "a1", files),
                        plain("neither")));

        assertThat(rule.result("p", "chat")).isEqualTo(lacking("Messaging"));
        assertThat(rule.result("p", "files")).isEqualTo(lacking("TaskFiles"));
        assertThat(rule.result("p", "both")).isEqualTo(lacking("Messaging", "TaskFiles"));
        assertThat(taken)
                .as("a task that stands names neither again, and the last never did")
                .containsExactly("again", "neither");
    }

    @Test
    void aPoreloThatDoesNotSayItsFunctionsKeepsNothingBack() {
        // Harm: one slow or failed answer stops every plan of the machine.
        functions.silent();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(plain("k1")))).isEqualTo(Next.DONE);
        assertThat(starts.script().calls()).as("started as before").hasSize(1);
    }

    @Test
    void theFunctionsAreAskedOnceAPassAndOnlyWhereSomethingWaitsAndPoreloAnswers() {
        // Harm: each offer, or each idle pass, costs another call to Porelo, and one that does not
        // answer is waited for twice in every pass.
        rule.pass("p", List.of());
        assertThat(functions.asks()).as("nothing waits").isZero();

        holds.script().then(new StartsHolds.Held.NotReadable());
        rule.pass("p", List.of(plain("k1"), plain("k2")));
        assertThat(functions.asks()).as("Porelo just did not answer its list").isZero();

        starts.script()
                .then(
                        new PoreloStarts.Outcome.Started("task-1"),
                        new PoreloStarts.Outcome.Started("task-2"));
        rule.pass("p", List.of(plain("k1"), plain("k2")));
        assertThat(functions.asks()).as("once for both offers").isEqualTo(1);

        rule.pass("p", List.of(plain("k1"), plain("k2")));
        assertThat(functions.asks()).as("both are started").isEqualTo(1);
    }

    private static PoreloStarts.Outcome invalid(final String parameter) {
        return new PoreloStarts.Outcome.Refused(
                new PoreloStarts.Refusal.Other(
                        "InvalidParameter",
                        List.of(new PoreloStarts.Parameter("parameter", parameter)),
                        "Porelo refused the start: InvalidParameter."));
    }

    @Test
    void aStartRefusedByAPoreloExchangedMeanwhileWaitsForTheFunctionItLost() {
        // Harm: a daemon exchanged between the answer and the Start loses the offer for good, and
        // its issues ask the person about an invalid parameter.
        final OfferStarts exchanged =
                new OfferStarts(
                        offer -> {
                            functions.lacks("Gate");
                            return invalid("readLanded");
                        },
                        new FakeTaskLookup(),
                        refused::add,
                        "box",
                        new StockEnds(new FakeKeyStocks()),
                        holds,
                        new OfferStarts.KeyAsk(
                                Duration.ofMinutes(3),
                                Clock.systemUTC(),
                                (project, offer, on) -> asked.add(offer)),
                        null,
                        OfferTakes.NONE,
                        StartPlaces.NONE,
                        functions);

        assertThat(exchanged.pass("p", List.of(plain("k1")))).isEqualTo(Next.AGAIN);

        assertThat(exchanged.result("p", "k1")).isEqualTo(lacking("Gate"));
        assertThat(refused).as("the offer is not lost").isEmpty();
    }

    @Test
    void aStartRefusedForAnInputWhileEveryFunctionIsOfferedStaysRefused() {
        // Harm: a malformed input is sent again every few seconds for ever, and nobody is told.
        starts.script().then(invalid("minutes"));

        assertThat(rule.pass("p", List.of(plain("k1")))).isEqualTo(Next.DONE);

        assertThat(rule.result("p", "k1")).isInstanceOf(StartResult.Refused.class);
        assertThat(refused).as("told once").hasSize(1);
    }

    /** Why an offer sent before the planner stopped is only looked for. */
    enum Sent {
        PLAN_RUNS,
        PLAN_ENDED,
        PLAN_AT_ITS_BOUND
    }

    @ParameterizedTest
    @EnumSource(Sent.class)
    void aStartSentBeforeTheStopIsLookedForThoughAFunctionIsMissing(final Sent sent) {
        // Harm: a task that runs is never found again while a function is missing, so its end and
        // its work are never followed.
        functions.lacks("Gate");
        final Candidate candidate = candidate("k1", null, "a1", List.of());
        final OfferStarts restarted =
                new OfferStarts(
                        starts,
                        (project, key) ->
                                new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING),
                        refused::add,
                        "box",
                        new StockEnds(new FakeKeyStocks()),
                        holds,
                        new OfferStarts.KeyAsk(
                                Duration.ofMinutes(3),
                                Clock.systemUTC(),
                                (project, offer, on) -> asked.add(offer)),
                        sent != Sent.PLAN_AT_ITS_BOUND
                                ? null
                                : (candidates, flying, read, missing) ->
                                        new PlacedOffers.Decision(
                                                candidates,
                                                List.of(),
                                                List.of(),
                                                PlanHolds.of(
                                                        new PlanHolds.Inputs(
                                                                read,
                                                                false,
                                                                PlanHolds.Usage.NONE,
                                                                true,
                                                                true,
                                                                missing)),
                                                null,
                                                false,
                                                Set.of("k1"),
                                                Map.of(),
                                                Set.of("k1")),
                        new OfferTakes() {
                            @Override
                            public Take take(final String project, final String offer) {
                                return new Take.Taken(true, false);
                            }

                            @Override
                            public boolean unanswered(final String project, final String offer) {
                                return true;
                            }

                            @Override
                            public boolean sent(
                                    final String project,
                                    final String offer,
                                    final @Nullable Instant releaseEnd) {
                                return true;
                            }

                            @Override
                            public boolean unsent(final String project, final String offer) {
                                return true;
                            }

                            @Override
                            public void owe(final String project, final String offer) {}
                        },
                        StartPlaces.NONE,
                        functions);

        assertThat(
                        restarted.pass(
                                "p",
                                List.of(candidate),
                                each -> true,
                                plan -> sent == Sent.PLAN_ENDED))
                .isIn(Next.DONE, Next.AGAIN);

        assertThat(restarted.result("p", "k1"))
                .as("its task is found")
                .isEqualTo(new StartResult.Started("task-1", "box"));
        assertThat(starts.script().calls()).as("and no Start is sent").isEmpty();
    }
}
